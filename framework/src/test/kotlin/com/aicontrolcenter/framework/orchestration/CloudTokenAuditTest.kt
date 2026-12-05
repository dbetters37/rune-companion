package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.GrantId
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRequest
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.operator.GrantScope
import com.aicontrolcenter.core.operator.OperatorCapabilities
import com.aicontrolcenter.core.operator.PermissionGrant
import com.aicontrolcenter.core.registry.ModelCapabilities
import com.aicontrolcenter.core.tasks.ObjectiveOptions
import com.aicontrolcenter.core.tasks.TaskKind
import com.aicontrolcenter.framework.agents.registerOperatorTools
import com.aicontrolcenter.framework.llm.TokenEstimator
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.planJson
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.verdict
import com.aicontrolcenter.testkit.ScriptStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.io.File

/**
 * Token audit (owner, 5 December 2026: "using too many tokens still"). Not a check: a measurement.
 *
 * The real starter team, the real orchestrator, briefs, system prompts, tool menu, team tools and the
 * Operator's real web tool, on ONE cloud model (tools and JSON, 256k window, as Grok). A scripted model plays
 * the objective of the owner's screenshot: a cloud plan of 6 tasks, a Researcher that asks the Operator five
 * questions which the Operator answers by reading web pages (until the per-question limits stop it), the
 * Researcher's task stopped by its call limit and run again, reviews with one revision, and the final document.
 * Every request is split into system prompt, tool definitions, brief, earlier assistant turns and tool results
 * (estimated tokens, as the app's own estimator counts them) and written to the file `tok.out` names.
 */
class CloudTokenAuditTest {

    private val objectiveText = "Build a small spot for a gnome mage in wow forever"

    private fun t(key: String, title: String, who: String, deps: List<String>, review: Boolean, instructions: String) = buildJsonObject {
        put("key", key); put("title", title); put("instructions", instructions)
        put("completion_criteria", buildJsonArray { add("Covers: $title"); add("Specific to a gnome mage"); add("Uses only content available in the current game") })
        put("skills", buildJsonArray { add("research") })
        put("assignee", who)
        put("depends_on", buildJsonArray { deps.forEach { add(it) } })
        put("needs_review", review)
    }

    private val plan = planJson(
        listOf(
            t("t1", "Clarify what a gnome-mage spot can be in WoW", "Researcher", emptyList(), true,
                "Find out what kinds of lasting personal places a player can have in World of Warcraft today (player housing, garrisons, class halls, favourite spots), which of them a gnome mage can use, and what each one allows. Note the expansion and patch each depends on."),
            t("t2", "Find candidate locations", "Researcher", listOf("t1"), false,
                "List five to eight concrete in-game locations suited to a gnome mage's spot (Gnomeregan, Dalaran, Tinkertown and others), with zone, how to reach them, and why each fits."),
            t("t3", "Compare the candidate spots", "Analyst", listOf("t1", "t2"), true,
                "Compare the candidate locations against criteria: permanence, access for a mage (portals), theme fit for a gnome, quietness, and decoration options. Recommend one with reasons."),
            t("t4", "Design the layout and decoration", "Writer", listOf("t3"), false,
                "Design the spot at the recommended location: layout, decoration items and how to get them, a short story for the place."),
            t("t5", "Write the step-by-step guide", "Writer", listOf("t3", "t4"), true,
                "Write a step-by-step guide the owner can follow in game to set the spot up, with every item and where to get it."),
            t("t6", "Check that it lasts", "Researcher", listOf("t1"), false,
                "Check what could make the spot disappear (expansion changes, phasing, housing rules) and how to keep it."),
        ),
        interpretation = "The owner wants a practical design for a small, lasting home or base in World of Warcraft suited to a gnome mage: flavour, layout, and how to set it up.",
    )

    /** A web page as a site returns it: about 60 KB of HTML, about 30,000 characters of text. */
    private fun page(topic: String): String = buildString {
        append("<html><head><title>$topic</title></head><body><nav>")
        repeat(40) { append("<a href=\"/wiki/Link_$it\">Link $it</a> ") }
        append("</nav><main>")
        repeat(120) { append("<p>$topic paragraph $it: the gnome city of Gnomeregan, Tinker Town, Dalaran portals, player housing plots, decor vendors and reputation requirements are described here in some detail for players.</p>") }
        append("</main></body></html>")
    }

    private fun call(id: String, name: String, vararg args: Pair<String, String>) =
        ToolCallRequest(id, name, JsonObject(args.associate { it.first to JsonPrimitive(it.second) }))

    private fun prose(label: String, chars: Int): String = buildString {
        var i = 0
        while (length < chars) append("$label ${i++}: a concrete point about the gnome mage's spot, with the zone, the item and where to get it. ")
    }

    private var reviews = 0

    /** Pages read for each of the six questions (odd questions 2, even ones 4), as in the audit's script. */
    private val QUESTION_PAGES = listOf(2, 4, 2, 4, 2, 4)

    private var planned = plan
    private var researchTitle = "Clarify"

    @Test
    fun `token audit of a cloud objective shaped like the owner's screenshot`() = audit("build/token-audit.txt")

    /**
     * The same objective as a Director following the plan rules every Director gets now would plan it (the audit's
     * suggestion: research the places and options, then write the design and guide, one review). A scripted what-if:
     * the plan is written by the script, not by a model reading the new rules.
     */
    @Test
    fun `token audit of the same objective planned as two tasks`() {
        planned = planJson(
            listOf(
                t("t1", "Research the places and options for a gnome mage's spot", "Researcher", emptyList(), true,
                    "Find out what lasting personal places a gnome mage can have in World of Warcraft today, list concrete locations with how to reach them, and compare them; recommend one."),
                t("t2", "Design the spot and write the step-by-step guide", "Writer", listOf("t1"), false,
                    "Design the spot at the recommended location (layout, decoration, a short story) and write the step-by-step guide with every item and where to get it."),
            ),
            interpretation = "The owner wants a practical design for a small, lasting home or base in World of Warcraft suited to a gnome mage.",
        )
        researchTitle = "Research the places"
        audit("build/token-audit-two-tasks.txt")
    }

    private fun audit(outFile: String) = runTest {
        val team = TeamFixture(this)
        val world = team.world
        val operatorTools = registerOperatorTools(world)
        world.agentManager.ensureDefaults()
        world.memorySeeder.ensureDefaults()
        world.settings.update { it.copy(operatorEnabled = true) }
        val model = world.serve(team.script.client, ModelCapabilities(toolCalling = true, jsonOutput = true, contextWindow = 256_000))
        for (agent in world.agents.getAll()) world.agentManager.assignModel(agent.id, model.id)
        val operator = world.agents.getAll().single { it.name == "Operator" }
        world.grants.insert(PermissionGrant(GrantId("grt_web"), operator.id, OperatorCapabilities.WEB_READ, scope = GrantScope.ALWAYS, grantedAt = 1))
        val urls = listOf(
            "https://html.duckduckgo.com/html/?q=gnome+mage+home+wow",
            "https://en.wikipedia.org/wiki/World_of_Warcraft",
            "https://warcraft.wiki.gg/wiki/Player_housing",
            "https://worldofwarcraft.blizzard.com/en-us/news/housing",
        )
        urls.forEach { operatorTools.web.page(it, page(it.substringAfter("//").substringBefore('/'))) }
        // The same pages, one address per question, for a Researcher that reads them itself (after the token saver).
        val ownReads = QUESTION_PAGES.flatMapIndexed { q, pages -> (0 until pages).map { urls[it] + (if ('?' in urls[it]) "&" else "?") + "question=$q" } }
        ownReads.forEach { operatorTools.web.page(it, page(it.substringAfter("//").substringBefore('/'))) }

        val script = team.script
        script.plan = { _, _ -> ScriptStep.Reply(planned) }
        script.work = { s ->
            val toolResults = s.request.messages.count { it.role == ChatRole.TOOL }
            val retry = BriefWriter.H_PREVIOUS_FAILURE in s.brief
            val readsItself = s.request.tools.any { it.name == "web_read_page" }
            when {
                // The same need for facts either way: six questions, answered from 2 or 4 pages each (18 pages in all).
                s.agent == "Researcher" && TeamScript.titleOf(s.brief).startsWith(researchTitle) && !retry && readsItself ->
                    if (toolResults < ownReads.size) ScriptStep.Calls(listOf(call("r$toolResults", "web_read_page", "url" to ownReads[toolResults])), text = "Reading.")
                    else ScriptStep.Reply(prose("Result of ${s.agent} for ${TeamScript.titleOf(s.brief)}", 4_000))
                s.agent == "Researcher" && TeamScript.titleOf(s.brief).startsWith(researchTitle) && !retry && toolResults < 6 ->
                    ScriptStep.Calls(
                        listOf(call("ask$toolResults", "team_ask_agent", "agent" to "Operator", "question" to "Please look up on the web: ${listOf("what player housing exists in WoW now", "whether gnomes get a housing district", "which mage portals reach Dalaran", "where Gnomeregan decor is sold", "what garrisons still allow", "anything else")[toolResults]}?")),
                        text = "I will ask the Operator to look this up.",
                    )
                retry -> ScriptStep.Reply(prose("Retry result", 3_500))
                else -> ScriptStep.Reply(prose("Result of ${s.agent} for ${TeamScript.titleOf(s.brief)}", if (s.agent == "Writer") 6_000 else 4_000))
            }
        }
        var asks = 0
        script.ask = { s ->
            val toolResults = s.request.messages.count { it.role == ChatRole.TOOL }
            if (toolResults == 0) asks++
            // Offered no tools (after the token saver), it answers from what it knows in one reply.
            // Odd questions: two pages, then an answer (3 calls). Even ones: four pages, then the 4-call limit stops it.
            val pages = if (asks % 2 == 1) 2 else 4
            if (s.request.tools.isEmpty()) ScriptStep.Reply(prose("Operator's answer", 1_500))
            else if (toolResults < pages) ScriptStep.Calls(listOf(call("w$toolResults", "web_read_page", "url" to urls[toolResults])), text = "Reading ${urls[toolResults]}.")
            else ScriptStep.Reply(prose("Operator's answer", 1_500))
        }
        script.review = { _ ->
            if (reviews++ == 0) ScriptStep.Reply(verdict("revise", "Two kinds of places are missing their patch numbers.", "Add the patch for player housing", "Say which places a mage can port to"))
            else ScriptStep.Reply(verdict("approved", "Meets the criteria."))
        }
        script.synthesis = { _ -> ScriptStep.Reply(prose("Final document", 7_000)) }
        // The look-up before each fact check (5 December 2026): two statements, searched on Wikipedia through the fake web.
        val lookups = listOf("World of Warcraft player housing", "Dalaran mage portal")
        for (q in lookups) {
            val titles = listOf(q, "$q (game)")
            operatorTools.web.page(
                "https://en.wikipedia.org/w/rest.php/v1/search/page?q=${com.aicontrolcenter.framework.operator.Wikipedia.encode(q)}&limit=${FactLookup.RESULTS_PER_SEARCH}",
                """{"pages":[${titles.joinToString(",") { """{"title":"$it","description":"An article"}""" }}]}""", contentType = "application/json",
            )
            operatorTools.web.page(
                "https://en.wikipedia.org/w/api.php?action=query&format=json&formatversion=2&prop=extracts&exintro=1&explaintext=1&exsentences=3" +
                    "&exlimit=2&redirects=1&titles=${com.aicontrolcenter.framework.operator.Wikipedia.encode(titles.joinToString("|"))}",
                """{"query":{"pages":[${titles.joinToString(",") { """{"title":"$it","extract":"${prose("Intro of $it", 500).replace("\n", " ").replace("\"", "'")}"}""" }}]}}""",
                contentType = "application/json",
            )
        }
        script.lookup = { _ ->
            ScriptStep.Reply("""{"checks": [{"fact": "Player housing arrived in a recent patch", "search": "${lookups[0]}"}, {"fact": "Mages can port to Dalaran", "search": "${lookups[1]}"}]}""")
        }

        val objective = team.start(objectiveText, ObjectiveOptions(reviewResults = true))
        team.settle()

        val rows = script.seen.mapIndexed { index, seen -> Row.of(index + 1, seen) }
        val out = StringBuilder()
        out.appendLine("# Cloud token audit: one request per line (estimated tokens, chars/4 as TokenEstimator)")
        out.appendLine("n\tagent\tkind\tturn\tsystem\ttools(n)\ttoolTok\tbrief\thistory\ttoolResults\ttotal\tnewSincePrev\ttoolsChanged")
        val previous = HashMap<String, Row>()
        for (r in rows) {
            val prev = previous[r.runKey]
            val fresh = if (prev == null) r.total else r.total - prev.total
            val changed = prev != null && prev.toolNames != r.toolNames
            r.newSincePrevious = fresh
            r.toolsChanged = changed
            previous[r.runKey] = r
            out.appendLine("${r.n}\t${r.agent}\t${r.kind}\t${r.turn}\t${r.system}\t${r.toolCount}\t${r.tools}\t${r.brief}\t${r.history}\t${r.toolResults}\t${r.total}\t$fresh\t$changed")
        }
        out.appendLine()
        out.appendLine("# By call kind")
        out.appendLine("kind\tcalls\tsystem\ttools\tbrief\thistory\ttoolResults\ttotal\tavg")
        for ((kind, list) in rows.groupBy { it.kind }) {
            out.appendLine("$kind\t${list.size}\t${list.sumOf { it.system }}\t${list.sumOf { it.tools }}\t${list.sumOf { it.brief }}\t${list.sumOf { it.history }}\t${list.sumOf { it.toolResults }}\t${list.sumOf { it.total }}\t${list.sumOf { it.total } / list.size}")
        }
        val all = rows.sumOf { it.total }
        out.appendLine("ALL\t${rows.size}\t${rows.sumOf { it.system }}\t${rows.sumOf { it.tools }}\t${rows.sumOf { it.brief }}\t${rows.sumOf { it.history }}\t${rows.sumOf { it.toolResults }}\t$all\t${all / rows.size}")
        // What a prefix cache could serve: everything a call repeats from the call before it in the same run, when the tools did not change.
        val cacheable = rows.sumOf { r -> if (r.turn == 0) 0 else if (r.toolsChanged) r.system else r.total - r.newSincePrevious }
        out.appendLine("Repeated prefix within runs (cacheable when the provider caches it): $cacheable of $all input tokens")
        // The answers the model wrote, estimated the same way (reasoning tokens not included).
        val outputs = script.seen.sumOf { s -> 0 } // replies are scripted; see the replies below
        out.appendLine("outputs-not-measured $outputs")

        // Tasks and their ends.
        out.appendLine()
        out.appendLine("# Tasks")
        for (task in team.tree(objective.id)) {
            out.appendLine("${task.kind}\t${task.title}\t${task.status}\tattempt=${task.attempt}\trevision=${task.revisionRound}\tcalls=${task.usage.modelCalls}\ttools=${task.usage.toolCalls}\t${task.statusDetail.orEmpty().take(120)}")
        }
        out.appendLine()
        out.appendLine("# Limit messages")
        team.limitMessages(objective.id).forEach { out.appendLine(it.body) }

        // The same briefs in their on-phone form, for the stored records of this run.
        out.appendLine()
        out.appendLine("# Brief forms compared (tokens)")
        val briefs = BriefWriter()
        val tree = team.tree(objective.id)
        val obj = tree.first { it.kind == TaskKind.OBJECTIVE }
        val works = tree.filter { it.kind == TaskKind.WORK }.sortedBy { it.order }
        val roster = world.agents.getAll().filter { it.name != "Director" }.map { RosterEntry(it.name, it.kind.name.lowercase(), it.description, it.skills.toList(), true) }
        out.appendLine("plan cloud\t${TokenEstimator.tokens(briefs.plan(obj, roster, "Director", 24, true))}")
        out.appendLine("plan onPhone\t${TokenEstimator.tokens(briefs.planOnPhone(obj, roster, "Director", 3, true))}")
        val reviewed = works.firstOrNull { it.title.startsWith("Compare") } ?: works.first()
        val inputs = works.filter { it.id in reviewed.dependsOn }.map { SourceResult(it, "Researcher") }
        val mates = works.filter { it.id != reviewed.id }.map { PlanMate(it.title, null) }
        val rb = ReviewBrief(obj, reviewed, "Analyst", 3, 6, emptyList(), inputs = inputs, otherTasks = mates)
        out.appendLine("review cloud\t${TokenEstimator.tokens(briefs.review(rb))}")
        out.appendLine("review onPhone\t${TokenEstimator.tokens(briefs.reviewOnPhone(rb))}")
        out.appendLine("review cloud, no inputs\t${TokenEstimator.tokens(briefs.review(rb.copy(inputs = emptyList())))}")

        // Tools and system prompt sections, at each agent's first request of each kind.
        out.appendLine()
        out.appendLine("# First request of each agent and kind: tools offered; system prompt by section (tokens)")
        for ((key, s) in script.seen.groupBy { it.agent + " " + Row.of(0, it).kind }.mapValues { it.value.first() }) {
            val system = s.request.messages.first { it.role == ChatRole.SYSTEM }.text
            val sections = system.split("\n## ").map { sec -> sec.lineSequence().first().take(30) + "=" + TokenEstimator.tokens(sec) }
            out.appendLine("$key\ttools=${s.request.tools.joinToString(",") { it.name + ":" + TokenEstimator.tokens(emptyList<ChatMessage>(), listOf(it)) }}")
            out.appendLine("$key\tsystem=${sections.joinToString(" | ")}")
        }

        // What-if: the recorded requests re-counted with a change applied (input tokens of the whole objective).
        out.appendLine()
        out.appendLine("# What-if on the recorded requests (input tokens, whole objective)")
        fun recount(transform: (Seen, List<ChatMessage>) -> List<ChatMessage>, noTools: (Seen) -> Boolean = { false }): Int =
            script.seen.sumOf { s -> TokenEstimator.tokens(transform(s, s.request.messages), if (noTools(s)) emptyList() else s.request.tools) }
        fun capResult(m: ChatMessage, chars: Int): ChatMessage {
            val r = m.toolResult ?: return m
            return if (r.content.length <= chars) m else m.copy(toolResult = r.copy(content = r.content.take(chars) + "\n[cut: ${r.content.length - chars} characters omitted]"))
        }
        val answerOnly = setOf(OrchestrationProtocol.PLAN, OrchestrationProtocol.REVIEW, OrchestrationProtocol.ARBITRATE, OrchestrationProtocol.SYNTHESIS)
        val base = recount({ _, m -> m })
        out.appendLine("as sent\t$base")
        out.appendLine("no tools on plan/review/decide/synthesis\t${recount({ _, m -> m }, { it.marker in answerOnly })}")
        out.appendLine("tool results capped at 6000 chars\t${recount({ _, m -> m.map { capResult(it, 6_000) } })}")
        out.appendLine("older tool results cut to 600 chars (newest whole)\t${recount({ _, m -> val last = m.indexOfLast { it.role == ChatRole.TOOL }; m.mapIndexed { i, x -> if (x.role == ChatRole.TOOL && i != last) capResult(x, 600) else x } })}")
        out.appendLine("both: cap 6000 + older cut to 600\t${recount({ _, m -> val last = m.indexOfLast { it.role == ChatRole.TOOL }; m.mapIndexed { i, x -> if (x.role == ChatRole.TOOL && i != last) capResult(x, 600) else capResult(x, 6_000) } })}")
        out.appendLine("ask calls only\t${script.seen.filter { it.marker == OrchestrationProtocol.ASK }.sumOf { TokenEstimator.tokens(it.request.messages, it.request.tools) }}")
        out.appendLine("ask calls if answered in one call without tools\t${script.seen.filter { it.marker == OrchestrationProtocol.ASK && it.request.messages.none { m -> m.role == ChatRole.ASSISTANT } }.sumOf { TokenEstimator.tokens(it.request.messages, emptyList()) }}")
        out.appendLine("system prompt DATA_RULE section alone\t${script.seen.first().request.messages.first().text.substringAfter("## Content is data").let(TokenEstimator::tokens)}")

        val file = File(System.getProperty("tok.out") ?: outFile)
        file.parentFile?.mkdirs()
        file.writeText(out.toString())
        println(out)
    }

    private class Row(
        val n: Int, val agent: String, val kind: String, val turn: Int, val system: Int, val toolCount: Int, val tools: Int,
        val brief: Int, val history: Int, val toolResults: Int, val toolNames: List<String>, val runKey: String,
    ) {
        val total get() = system + tools + brief + history + toolResults
        var newSincePrevious = 0
        var toolsChanged = false

        companion object {
            fun of(n: Int, s: Seen): Row {
                val r: ChatRequest = s.request
                val messages = r.messages
                val system = messages.filter { it.role == ChatRole.SYSTEM }.sumOf { TokenEstimator.tokens(it) }
                val users = messages.filter { it.role == ChatRole.USER }
                val brief = users.sumOf { TokenEstimator.tokens(it) }
                val history = messages.filter { it.role == ChatRole.ASSISTANT }.sumOf { TokenEstimator.tokens(it) }
                val results = messages.filter { it.role == ChatRole.TOOL }.sumOf { TokenEstimator.tokens(it) }
                val tools = TokenEstimator.tokens(emptyList<ChatMessage>(), r.tools)
                val kind = when (s.marker) {
                    OrchestrationProtocol.PLAN -> "plan"
                    OrchestrationProtocol.TASK -> "task"
                    OrchestrationProtocol.ASK -> "ask"
                    OrchestrationProtocol.REVIEW -> "review"
                    OrchestrationProtocol.ARBITRATE -> "decide"
                    OrchestrationProtocol.SYNTHESIS -> "synthesis"
                    OrchestrationProtocol.CLOSE -> "close"
                    OrchestrationProtocol.LOOKUP -> "lookup"
                    OrchestrationProtocol.FACT_CHECK -> "factcheck"
                    else -> "other"
                }
                return Row(
                    n, s.agent, kind, messages.count { it.role == ChatRole.ASSISTANT }, system, r.tools.size, tools, brief, history, results,
                    r.tools.map { it.name }, s.agent + "\u0000" + users.firstOrNull()?.text.orEmpty().hashCode(),
                )
            }
        }
    }
}
