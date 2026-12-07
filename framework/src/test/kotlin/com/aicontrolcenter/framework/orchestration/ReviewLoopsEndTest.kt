package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.operator.WebSearchHit
import com.aicontrolcenter.core.operator.WebSearchResult
import com.aicontrolcenter.core.operator.WebSearcher
import com.aicontrolcenter.core.settings.FrameworkSettings
import com.aicontrolcenter.core.tasks.ReviewDecision
import com.aicontrolcenter.core.tasks.ReviewVerdict
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.core.tools.ActionAssessment
import com.aicontrolcenter.core.tools.Capabilities
import com.aicontrolcenter.core.tools.RiskLevel
import com.aicontrolcenter.core.tools.Tool
import com.aicontrolcenter.core.tools.ToolCategory
import com.aicontrolcenter.core.tools.ToolContext
import com.aicontrolcenter.core.tools.ToolOutcome
import com.aicontrolcenter.core.tools.ToolSpec
import com.aicontrolcenter.framework.operator.OperatorFixture
import com.aicontrolcenter.framework.operator.WebSearchTool
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.planJson
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.task
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.verdict
import com.aicontrolcenter.testkit.LocalBrainSamples
import com.aicontrolcenter.testkit.ScriptStep
import com.aicontrolcenter.testkit.ScriptedLlmClient.Companion.call
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Reviews that end and fact checks that stay private (task bench of 6 December 2026): the reviewer reads the workspace
 * files the task touched; a review loop ends when nothing moves (the same result, or the same concern in other words),
 * not after a count; the result is then used with the reviewer's concerns; a revision does not ask the owner; and no word
 * that came from the owner's workspace or notes is ever searched for on the web.
 */
class ReviewLoopsEndTest {
    private val searched = CopyOnWriteArrayList<String>()
    private val searcher = WebSearcher { query, _ ->
        searched += query
        WebSearchResult.Found("Wikipedia", listOf(WebSearchHit("Roof", "https://en.wikipedia.org/wiki/Roof", "A roof repair costs about 4,000 pounds on average.")))
    }

    /** Stands in for the question tool; only its id and name matter here. */
    private class AskOwnerStandIn : Tool {
        override val spec = ToolSpec(
            id = TeamTools.ASK_OWNER_ID, functionName = PrivateWork.ASK_OWNER_FUNCTION, title = "Ask the owner", description = "Stand-in.",
            parameters = buildJsonObject { put("type", "object") }, category = ToolCategory.COMMUNICATION,
            capability = Capabilities.BASIC_INFO, risk = RiskLevel.SAFE,
        )

        override suspend fun assess(arguments: JsonObject, context: ToolContext) = ActionAssessment(RiskLevel.SAFE, "Ask the owner")

        override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolOutcome = ToolOutcome.failure("not built")
    }

    /** One reviewed research task; the reviewer answers with [verdicts] in turn (the last one repeating). */
    private suspend fun TestScope.reviewed(vararg verdicts: String, settings: FrameworkSettings.() -> FrameworkSettings = { this }): TeamFixture {
        val team = TeamFixture(this, settings).setUp()
        team.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("t", "Find apps", listOf("research"), needsReview = true)))) }
        var round = 0
        team.script.review = { ScriptStep.Reply(verdicts[minOf(round++, verdicts.lastIndex)]) }
        return team
    }

    private fun args(vararg pairs: Pair<String, String>) = buildJsonObject { pairs.forEach { (k, v) -> put(k, v) } }

    // ---- loops end when nothing moves ----

    @Test
    fun `a revision that changes nothing is not reviewed again - the result is used with the reviewer's concerns`() = runTest {
        val team = reviewed(verdict("revise", "Thin", "Add the price of each app"))
        var run = 0
        team.script.work = { ScriptStep.Reply(if (run++ == 0) "Notion, Obsidian and Joplin are good note apps." else "Notion, Obsidian and Joplin are good note apps, as I said.") }
        val objective = team.start()
        team.settle()

        val work = team.work(objective.id).single()
        assertEquals(TaskStatus.COMPLETED, work.status)
        assertEquals("${ReviewSteps.STILL_CONCERNS}: Add the price of each app", work.statusDetail)
        assertEquals(2, team.script.seenBy(OrchestrationProtocol.TASK).size, "the author revised once")
        assertEquals(1, team.script.seenBy(OrchestrationProtocol.REVIEW).size, "the unchanged result was not sent to the reviewer again")
        assertTrue(team.script.seenBy(OrchestrationProtocol.ARBITRATE).isEmpty())
        val second = team.reviews(objective.id).single { it.statusDetail.orEmpty().startsWith("Not reviewed again") }
        assertEquals(TaskStatus.COMPLETED, second.status)
        assertTrue("nothing changed" in second.statusDetail!!, second.statusDetail)
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
        assertTrue(team.world.log.all.any { it.title.startsWith("Used with the reviewer's concerns") })
    }

    @Test
    fun `a reviewer that asks again for evidence in other words ends the loop without the Director`() = runTest {
        // Bench run 3: two rounds that share 41 % of their words, both asking for material instead of naming a fault.
        val team = reviewed(
            verdict("revise", "Cannot verify", "The source notes were not provided, so the summary cannot be verified."),
            verdict("revise", "Still unverifiable", "Please provide the contents of the original notes so the summary can be checked."),
        )
        var draft = 0
        team.script.work = { ScriptStep.Reply("Draft ${++draft}: the notes say to call the plumber on Monday.") }
        val objective = team.start()
        team.settle()

        val work = team.work(objective.id).single()
        assertEquals(TaskStatus.COMPLETED, work.status)
        assertTrue(work.statusDetail!!.startsWith("${ReviewSteps.STILL_CONCERNS}: Please provide the contents"), work.statusDetail)
        assertEquals(2, team.script.seenBy(OrchestrationProtocol.REVIEW).size)
        assertTrue(team.script.seenBy(OrchestrationProtocol.ARBITRATE).isEmpty())
        val synthesis = team.script.seenBy(OrchestrationProtocol.SYNTHESIS).single().brief
        assertTrue("(its reviewer still had concerns)" in synthesis && BriefWriter.CHECKERS_NOTE in synthesis, synthesis)
    }

    @Test
    fun `a new concern is progress - the author revises again`() = runTest {
        val team = reviewed(verdict("revise", "Close", "Add prices"), verdict("revise", "Closer", "Cite a source for each price"), verdict("approved", "Good"))
        var draft = 0
        team.script.work = { ScriptStep.Reply("Draft ${++draft}") }
        val objective = team.start()
        team.settle()
        val work = team.work(objective.id).single()
        assertEquals(TaskStatus.COMPLETED, work.status)
        assertEquals("Draft 3", work.result)
        assertTrue(work.statusDetail!!.startsWith("Approved by"), work.statusDetail)
    }

    // ---- a revision does not ask the owner ----

    @Test
    fun `a run that answers a review is not offered the question to the owner`() = runTest {
        val team = reviewed(verdict("revise", "Close", "Add prices"), verdict("approved", "Good"))
        team.world.toolRegistry.register(AskOwnerStandIn())
        var draft = 0
        team.script.work = { ScriptStep.Reply("Draft ${++draft}") }
        val objective = team.start()
        team.settle()
        assertEquals(TaskStatus.COMPLETED, team.work(objective.id).single().status)
        val runs = team.script.seenBy(OrchestrationProtocol.TASK)
        assertEquals(2, runs.size)
        assertTrue(PrivateWork.ASK_OWNER_FUNCTION in runs[0].request.tools.map { it.name }, "the first run may ask")
        assertFalse(PrivateWork.ASK_OWNER_FUNCTION in runs[1].request.tools.map { it.name }, "the revision may not")
    }

    // ---- evidence: the reviewer reads the files ----

    /** A team whose Researcher can read and write the workspace of [fx]; Phone operator on. */
    private suspend fun TestScope.withWorkspace(fx: OperatorFixture, objectiveTask: kotlinx.serialization.json.JsonObject): TeamFixture {
        val team = TeamFixture(this, workspace = fx.workspace) { copy(operatorEnabled = true) }.setUp()
        listOf("workspace.read", "workspace.write").forEach { team.world.register(fx.tool(it)) }
        team.researcher = team.researcher.copy(toolIds = team.researcher.toolIds + ToolId("workspace.read") + ToolId("workspace.write"))
        team.world.agents.upsert(team.researcher)
        team.world.register(WebSearchTool(fx.dependencies))
        team.reviewer = team.reviewer.copy(toolIds = team.reviewer.toolIds + FactLookup.SEARCH_TOOL)
        team.world.agents.upsert(team.reviewer)
        team.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(objectiveTask))) }
        return team
    }

    @Test
    fun `the reviewer gets the files the task read and wrote, and work that read the workspace is never looked up`() = runTest {
        val fx = OperatorFixture(searcher = searcher, io = kotlin.coroutines.EmptyCoroutineContext)
        fx.put("notes-dump.txt", "Call Dana Okafor about the Brixworth roof on Tuesday.\nBuy tiles.\n")
        val team = withWorkspace(fx, task("t", "Make a to-do list", listOf("research"), needsReview = true, assignee = "Researcher", instructions = "Turn notes-dump.txt into todo.txt"))
        team.script.work = { s ->
            when (s.request.messages.count { it.role == ChatRole.TOOL }) {
                0 -> ScriptStep.Calls(listOf(call("r1", "workspace_read", args("path" to "notes-dump.txt"))))
                1 -> ScriptStep.Calls(listOf(call("w1", "workspace_write", args("path" to "todo.txt", "content" to "- Call Dana Okafor (Tuesday)\n- Buy tiles\n"))))
                else -> ScriptStep.Reply("Wrote todo.txt with two to-dos; a roof repair costs about £4,000.")
            }
        }
        team.script.lookup = { ScriptStep.Reply("""{"checks": [{"fact": "roof", "search": "Dana Okafor Brixworth roof"}]}""") }
        val objective = team.start("Turn my notes into a to-do list")
        team.settle()

        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
        assertEquals("- Call Dana Okafor (Tuesday)\n- Buy tiles\n", fx.file("todo.txt").readText())
        val review = team.script.seenBy(OrchestrationProtocol.REVIEW).single().brief
        assertTrue(BriefWriter.H_EVIDENCE in review && BriefWriter.EVIDENCE_RULE in review, review)
        assertTrue("${ReviewEvidence.H_ACTIONS} wrote todo.txt" in review, review)
        assertTrue("--- todo.txt" in review && "Call Dana Okafor (Tuesday)" in review, review)
        assertTrue("--- notes-dump.txt" in review && "Buy tiles." in review, "the file it read too: $review")
        // The fact check sees the same files; nothing is looked up, because the work read the owner's workspace.
        val check = team.script.seenBy(OrchestrationProtocol.FACT_CHECK).single().brief
        assertTrue(BriefWriter.H_EVIDENCE in check && "Call Dana Okafor (Tuesday)" in check, check)
        assertEquals(0, team.script.seenBy(OrchestrationProtocol.LOOKUP).size)
        assertTrue(searched.isEmpty(), "nothing left the phone: $searched")
    }

    @Test
    fun `words that came from a workspace file are never searched for, even when the checker names them`() = runTest {
        val fx = OperatorFixture(searcher = searcher, io = kotlin.coroutines.EmptyCoroutineContext)
        val team = withWorkspace(fx, task("t", "Plan the roof repair", listOf("research"), needsReview = true, assignee = "Researcher"))
        team.script.work = { s ->
            if (!team.script.afterTools(s)) ScriptStep.Calls(listOf(call("w1", "workspace_write", args("path" to "todo.txt", "content" to "Ring Dana Okafor about the Brixworth roof.\n"))))
            else ScriptStep.Reply("Wrote todo.txt. A roof repair costs about £4,000 on average.")
        }
        team.script.lookup = {
            ScriptStep.Reply("""{"checks": [{"fact": "who", "search": "Dana Okafor Brixworth"}, {"fact": "cost", "search": "average roof repair cost"}]}""")
        }
        val objective = team.start("Plan the roof repair and find out what a roof repair costs on average")
        team.settle()

        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
        assertEquals(1, team.script.seenBy(OrchestrationProtocol.LOOKUP).size, "the work only wrote a file: the look-up runs")
        assertEquals(listOf("average roof repair cost"), searched.toList(), "only the objective's words")
        assertTrue(searched.none { "dana" in it.lowercase() || "okafor" in it.lowercase() || "brixworth" in it.lowercase() })
        assertTrue(team.world.log.all.any { it.title.startsWith("Fact look-up: 1 of 2 not searched") })
    }

    @Test
    fun `on the phone the checker gets the owner's words and a smaller excerpt of the files, and private words stay on the phone`() = runTest {
        val fx = OperatorFixture(searcher = searcher, io = kotlin.coroutines.EmptyCoroutineContext)
        val team = withWorkspace(fx, task("t", "Plan the roof repair", listOf("research"), needsReview = true, assignee = "Researcher"))
        val checker = team.world.serveOnPhone(team.script.client, LocalBrainSamples.checker)
        team.reviewer = team.reviewer.copy(modelId = checker.id)
        team.world.agents.upsert(team.reviewer)
        val long = (1..200).joinToString("\n") { "Line $it: Ring Dana Okafor about the Brixworth roof." }
        team.script.work = { s ->
            if (!team.script.afterTools(s)) ScriptStep.Calls(listOf(call("w1", "workspace_write", args("path" to "todo.txt", "content" to long))))
            else ScriptStep.Reply("Wrote todo.txt. A roof repair costs about £4,000 on average.")
        }
        team.script.lookup = { ScriptStep.Reply("""{"checks": [{"fact": "who", "search": "Okafor roof Brixworth"}]}""") }
        val objective = team.start("Plan the roof repair and find out what a roof repair costs on average")
        team.settle()

        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
        val review = team.script.seenBy(OrchestrationProtocol.REVIEW).single().brief
        assertTrue(BriefWriter.H_OWNER_WORDS in review && "costs on average" in review, review)
        assertTrue(BriefWriter.H_EVIDENCE in review && "Line 1: Ring" in review && "Line 200: Ring" in review, "head and tail: $review")
        assertTrue("characters cut from the middle" in review, review)
        val evidence = review.substringAfter(BriefWriter.H_EVIDENCE)
        assertTrue(evidence.length < ReviewEvidence.ON_PHONE_CHARS + 800, "about 400 tokens: ${evidence.length}")
        val check = team.script.seenBy(OrchestrationProtocol.FACT_CHECK).single().brief
        assertTrue(BriefWriter.H_OWNER_WORDS in check && BriefWriter.H_EVIDENCE in check, check)
        assertTrue(searched.isEmpty(), "a private word drops the whole search: $searched")
    }

    // ---- the rules, one by one ----

    private fun v(decision: ReviewDecision, vararg issues: String) = ReviewVerdict(AgentId("agt_r"), decision, "s", issues.toList(), 1)

    @Test
    fun `the same concern in other words is one concern, a new one is not`() {
        val run3a = "The source notes were not provided, so the summary cannot be verified."
        val run3b = "Please provide the contents of the original notes so the summary can be checked."
        assertTrue(SameConcern.same(run3a, run3b))
        assertTrue(SameConcern.same("Add the prices of each app", "add the price of every app, please"))
        assertTrue(SameConcern.same("report.txt still says 5 apps", "The count in report.txt (5) is wrong"))
        assertFalse(SameConcern.same("Add prices", "Cite every source"))
        assertFalse(SameConcern.same("Add the price of Notion", "Explain why Joplin is free"))
        assertTrue(SameConcern.repeats(listOf(v(ReviewDecision.REVISE, run3a)), v(ReviewDecision.REVISE, run3b), emptyList()))
        assertFalse(SameConcern.repeats(listOf(v(ReviewDecision.REVISE, "Add prices")), v(ReviewDecision.REVISE, "Add prices", "Cite every source"), emptyList()), "one new issue is progress")
        val criteria = listOf("Lists every invoice with its total", "Uses British spelling")
        assertTrue(SameConcern.same("Some invoices lack their totals", "Not every invoice is listed with its total", criteria))
    }

    @Test
    fun `issues that each say something is missing, or name the same file, are not one concern when they ask for different things`() {
        // Review of 7 December 2026: both pairs were read as one concern, so the second, new problem was never sent back.
        assertFalse(SameConcern.same("The usage example is missing.", "Error handling for empty input files is missing."))
        assertFalse(SameConcern.same("count.js does not handle empty input", "count.js prints the wrong total for the sample input"))
        assertTrue(SameConcern.same("count.js does not handle empty input", "Empty input still breaks count.js"))
        assertFalse(SameConcern.repeats(listOf(v(ReviewDecision.REVISE, "The usage example is missing.")), v(ReviewDecision.REVISE, "Error handling for empty input files is missing."), emptyList()))
    }

    @Test
    fun `a short addition that answers the reviewer's issue is progress`() {
        val before = ReviewedState("The venue is in the centre and opens at 9.", "f1", false)
        val now = before.copy(result = before.result + " Parking is available nearby.")
        assertFalse(ReviewProgress.unchanged(before, now, listOf("Mention whether parking is available.")), "it answers the issue")
        assertTrue(ReviewProgress.unchanged(before, before.copy(result = before.result + " As I said, it opens early."), listOf("Mention whether parking is available.")))
    }

    @Test
    fun `the reviewer reads only files the task changed or says it saved, and a fifth changed file still counts as a change`() = kotlinx.coroutines.runBlocking {
        val fx = OperatorFixture()
        fx.put("diary.txt", "private diary\n")
        fx.put("notes.txt", "notes the task read\n")
        (1..5).forEach { fx.put("out/f$it.txt", "v1 $it\n") }
        fun c(id: String, name: String, vararg a: Pair<String, String>) = ToolCallRequest(id, name, args(*a))
        val messages = listOf(
            ChatMessage.assistant("", listOf(c("1", "workspace_read", "path" to "notes.txt")) + (1..5).map { c("w$it", "workspace_write", "path" to "out/f$it.txt") }),
            ChatMessage.toolResult("1", "workspace_read", "text"),
        ) + (1..5).map { ChatMessage.toolResult("w$it", "workspace_write", "ok") }
        val reviewed = com.aicontrolcenter.core.tasks.TaskRecord(
            id = com.aicontrolcenter.core.TaskId("tsk_e"), rootId = com.aicontrolcenter.core.TaskId("obj"), parentId = null,
            kind = com.aicontrolcenter.core.tasks.TaskKind.WORK, title = "Write", instructions = "Use notes.txt and diary.txt",
            completionCriteria = emptyList(), requestedBy = com.aicontrolcenter.core.tasks.TaskRequester.Owner, status = TaskStatus.RUNNING,
            result = "Wrote five files; I left diary.txt untouched.", createdAt = 1, updatedAt = 1,
        )
        val plain = ReviewEvidence.gather(fx.workspace, reviewed, messages, ReviewEvidence.OFF_PHONE_CHARS)
        assertFalse("private diary" in plain.privateText || "notes the task read" in plain.privateText, plain.privateText)
        assertTrue("v1 1" in plain.privateText, plain.privateText)
        val sameModel = ReviewEvidence.gather(fx.workspace, reviewed, messages, ReviewEvidence.OFF_PHONE_CHARS, withRead = true)
        assertFalse("private diary" in sameModel.privateText, "a file only named is never read")
        fx.put("out/f5.txt", "v2 5\n")
        assertTrue(ReviewEvidence.gather(fx.workspace, reviewed, messages, ReviewEvidence.OFF_PHONE_CHARS).fingerprint != plain.fingerprint, "the fifth file is in the fingerprint")
    }

    @Test
    fun `nothing moved means the same files and no new numbers, names or many new words`() {
        val before = ReviewedState("Notion, Obsidian and Joplin are good note apps.", "f1", false)
        assertTrue(ReviewProgress.unchanged(before, before.copy(result = "Notion, Obsidian and Joplin are good note apps.  ")))
        assertTrue(ReviewProgress.unchanged(before, before.copy(result = "Notion, Obsidian and Joplin are good note apps, as I said.")))
        assertFalse(ReviewProgress.unchanged(before, before.copy(files = "f2")), "a file changed")
        assertFalse(ReviewProgress.unchanged(before, before.copy(result = "Notion costs 8 a month, Obsidian and Joplin are free.")), "a new number")
        assertFalse(ReviewProgress.unchanged(before, before.copy(result = "See apps.md: Notion, Obsidian and Joplin are good note apps.")), "a new file")
        assertFalse(ReviewProgress.unchanged(before, before.copy(result = "Notion syncs across devices, Obsidian keeps local markdown, Joplin encrypts everything.")))
        val claim = ReviewedState("Notion, Obsidian and Joplin are good note apps. Joplin is paid.", "f1", false)
        assertFalse(ReviewProgress.unchanged(claim, claim.copy(result = "Notion, Obsidian and Joplin are good note apps.")), "a wrong claim taken out")
        val long = ReviewedState("Notion, Obsidian and Joplin are good note apps. " + "Each syncs notes across phones and computers. ".repeat(20), "f1", false)
        assertFalse(ReviewProgress.unchanged(long, long.copy(result = long.result + " Prices: Joplin is free; Obsidian has a paid sync plan.")), "an added sentence in a long result")
    }

    @Test
    fun `what the task touched and changed is read from its successful workspace calls`() {
        fun c(id: String, name: String, vararg a: Pair<String, String>) = ToolCallRequest(id, name, args(*a))
        val messages = listOf(
            ChatMessage.assistant("", listOf(c("1", "workspace_read", "path" to "notes.txt"), c("2", "workspace_write", "path" to "out/report.md"))),
            ChatMessage.toolResult("1", "workspace_read", "text"),
            ChatMessage.toolResult("2", "workspace_write", "ok"),
            ChatMessage.assistant("", listOf(c("3", "workspace_write", "path" to "failed.txt"), c("4", "workspace_move", "from" to "a/x.txt", "to" to "b/x.txt"))),
            ChatMessage.toolResult("3", "workspace_write", "no", isError = true),
            ChatMessage.toolResult("4", "workspace_move", "ok"),
            ChatMessage.assistant("", listOf(c("5", "web_search", "query" to "notes.txt"))),
        )
        val touched = ReviewEvidence.touched(messages)
        assertEquals(listOf("notes.txt", "out/report.md", "b/x.txt", "a"), touched.map { it.path })
        assertEquals(listOf(false, true, true, false), touched.map { it.changed })
        assertEquals("wrote out/report.md; moved a/x.txt to b/x.txt", ReviewEvidence.actions(messages))
        assertNull(ReviewEvidence.actions(messages.take(1).map { it.copy(toolCalls = it.toolCalls.take(1)) }))
    }

    @Test
    fun `a long file is shown by its head and tail within the budget`() {
        val text = (1..300).joinToString("\n") { "Row $it of the sales sheet" }
        val shown = ReviewEvidence.excerpt(text, 600)
        assertTrue(shown.length <= 700, "${shown.length}")
        assertTrue(shown.startsWith("Row 1 of") && shown.endsWith("Row 300 of the sales sheet"), shown)
        assertTrue("characters cut from the middle" in shown, shown)
        assertEquals("short", ReviewEvidence.excerpt("short\n", 600))
        assertEquals(listOf(10, 245, 245), ReviewEvidence.share(listOf(10, 1000, 1000), 500))
    }

    @Test
    fun `a search with a private word is dropped, a search of public words is kept`() {
        val checks = listOf(FactLookup.Check("a", "Dana Okafor Brixworth"), FactLookup.Check("b", "average roof repair cost"), FactLookup.Check("c", "Eiffel Tower height"))
        val publicText = "Plan the roof repair and find the average cost"
        val privateText = "todo.txt\nRing Dana Okafor about the Brixworth roof."
        assertEquals(listOf("average roof repair cost", "Eiffel Tower height"), FactLookup.publicOnly(checks, publicText, privateText).map { it.search })
        // A word the objective itself names is public, even when a file has it too.
        assertEquals(3, FactLookup.publicOnly(checks, "$publicText for Dana Okafor in Brixworth", privateText).size)
        assertEquals(checks, FactLookup.publicOnly(checks, publicText, ""))
        // The owner's notes are private too: their words go into the private text the same way.
        assertTrue(FactLookup.publicOnly(listOf(FactLookup.Check("d", "Holt clinic opening hours")), publicText, "Note: my doctor is Dr Holt").isEmpty())
    }

    @Test
    fun `an answer that it cannot check is read as such, never as a revision`() {
        assertEquals("Not enough material.", VerdictParser.cantCheck("""{"decision": "cant_check", "summary": "Not enough material.", "issues": []}"""))
        assertEquals("x", VerdictParser.cantCheck("""{"decision": "Can't check", "summary": "x"}"""))
        assertTrue(VerdictParser.cantCheck("""{"decision": "unverifiable"}""") != null)
        assertNull(VerdictParser.cantCheck("""{"decision": "revise", "summary": "x"}"""))
        assertNull(VerdictParser.cantCheck("no JSON"))
        assertTrue(FactCheck.read("""{"decision": "cant_check", "summary": "x"}""", "7 × 8 = 54", "") is FactCheck.Reading.CantCheck)
        assertTrue(PrivateWork.reads(ToolCallRequest("q", PrivateWork.ASK_OWNER_FUNCTION, args()), com.aicontrolcenter.framework.TestWorld().toolRegistry), "the owner's answer is private")
    }
}
