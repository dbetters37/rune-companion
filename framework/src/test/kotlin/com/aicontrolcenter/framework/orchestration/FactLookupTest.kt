package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.activity.ActivityType
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.operator.WebSearchHit
import com.aicontrolcenter.core.operator.WebSearchResult
import com.aicontrolcenter.core.operator.WebSearcher
import com.aicontrolcenter.core.tasks.ReviewDecision
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.operator.OperatorFixture
import com.aicontrolcenter.framework.operator.WebSearchTool
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.planJson
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.task
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.verdict
import com.aicontrolcenter.framework.tools.ToolCallEnd
import com.aicontrolcenter.testkit.LocalBrainSamples
import com.aicontrolcenter.testkit.ScriptStep
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The look-up before a fact check (5 December 2026): the checker names what to search for, the app cleans the words and
 * runs `web.search` as the reviewer through the executor and the broker, and what was found goes into the fact check as
 * data. Local-only mode blocks it; a statement nobody could confirm is a note, not a revision.
 */
class FactLookupTest {
    private val searched = CopyOnWriteArrayList<String>()
    private val searcher = WebSearcher { query, _ ->
        searched += query
        WebSearchResult.Found("Wikipedia", listOf(WebSearchHit("Eiffel Tower", "https://en.wikipedia.org/wiki/Eiffel_Tower", "The Eiffel Tower is 330 metres tall.")))
    }

    private fun TeamFixture.withSearch(result: String = "The Eiffel Tower is 330 metres tall and opened in 1889.") {
        world.register(WebSearchTool(OperatorFixture(searcher = searcher).dependencies))
        script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("r", "How tall is the Eiffel Tower?", listOf("research"), needsReview = true, assignee = "Researcher")))) }
        script.work = { ScriptStep.Reply(result) }
    }

    @Test
    fun `the checker names what to look up, the app searches as the reviewer with cleaned words, and the fact check reads the results as data`() = runTest {
        val team = TeamFixture(this).setUp()
        team.withSearch()
        team.script.lookup = {
            ScriptStep.Reply("""{"checks": [{"fact": "330 metres tall", "search": "Eiffel Tower height ann@example.com"}, {"fact": "opened in 1889", "search": "Eiffel Tower opening"}]}""")
        }
        team.script.factCheck = { ScriptStep.Reply("""{"decision": "approved", "summary": "Both hold.", "issues": [], "notes": ["opening day not confirmed"]}""") }
        val objective = team.start()
        team.settle()

        val work = team.work(objective.id).single()
        assertEquals(TaskStatus.COMPLETED, work.status, work.statusDetail)
        assertEquals(listOf("Eiffel Tower height", "Eiffel Tower opening"), searched, "the email address never leaves the phone")
        val lookup = team.script.seenBy(OrchestrationProtocol.LOOKUP).single()
        assertEquals("Reviewer", lookup.agent)
        assertEquals(emptyList(), lookup.request.tools)
        assertTrue(lookup.request.jsonOutput && BriefWriter.LOOKUP_RULE in lookup.brief)
        val check = team.script.seenBy(OrchestrationProtocol.FACT_CHECK).single().brief
        assertTrue(BriefWriter.H_LOOKED_UP in check && BriefWriter.LOOKED_UP_INTRO in check && BriefWriter.NOT_CONFIRMED_RULE in check, check)
        assertTrue("The Eiffel Tower is 330 metres tall." in check && "Searched Wikipedia for: Eiffel Tower height" in check, check)
        val results = check.substringAfter(BriefWriter.H_LOOKED_UP).substringBefore(BriefWriter.H_ANSWER)
        assertTrue(results.length < FactLookup.MAX_RESULT_CHARS + 1_000, "about 1,000 tokens at most")

        val calls = team.world.log.all.filter { it.type == ActivityType.TOOL_CALL && it.title == "Tool used: Search the web" }
        assertEquals(2, calls.size, "every search is in the log")
        assertTrue(calls.all { it.agentId == team.reviewer.id }, "as the reviewer")
        assertTrue(calls.any { "Eiffel Tower height" in it.detail }, "with its words: ${calls.map { it.detail }}")
        val review = work.reviews.single()
        assertEquals(ReviewDecision.APPROVED, review.decision)
        assertTrue("${FactCheck.NOT_CONFIRMED} opening day not confirmed" in review.summary, review.summary)
        assertTrue(team.world.log.all.any { it.title.startsWith("Looking facts up on the web") })
    }

    @Test
    fun `nothing to look up, the owner's switch off, or local-only mode, no search`() = runTest {
        val none = TeamFixture(this).setUp()
        none.withSearch()
        none.start()
        none.settle()
        assertEquals(1, none.script.seenBy(OrchestrationProtocol.LOOKUP).size)
        assertTrue(searched.isEmpty())
        assertFalse(BriefWriter.H_LOOKED_UP in none.script.seenBy(OrchestrationProtocol.FACT_CHECK).single().brief, "no empty section")

        val off = TeamFixture(this) { copy(factLookup = false) }.setUp()
        off.withSearch()
        off.script.lookup = { ScriptStep.Reply("""{"checks": [{"fact": "x", "search": "Eiffel Tower"}]}""") }
        off.start()
        off.settle()
        assertEquals(0, off.script.seenBy(OrchestrationProtocol.LOOKUP).size)
        assertEquals(1, off.script.seenBy(OrchestrationProtocol.FACT_CHECK).size, "the fact check itself still runs")
        assertTrue(searched.isEmpty())
    }

    @Test
    fun `local-only mode blocks the search in the broker, and on the phone no look-up call is made`() = runTest {
        val team = TeamFixture(this) { copy(localOnlyMode = true) }.setUp()
        team.withSearch()
        // The broker refuses the search itself, with the reason in the log, whoever makes it.
        val execution = team.world.runner.runFrameworkCall(
            team.reviewer, team.model.id, FactLookup.call(FactLookup.Check("x", "Eiffel Tower"), 1), null, null, null, setOf(FactLookup.SEARCH_TOOL),
        )
        assertEquals(ToolCallEnd.DENIED, execution.end, execution.outcome.content)
        assertTrue(searched.isEmpty())
        assertTrue(team.world.log.all.any { it.type == ActivityType.TOOL_CALL && it.title == "Tool call denied: Search the web" })

        // A whole objective on this phone in local-only mode: the look-up is not even asked for.
        val worker = team.world.serveOnPhone(team.script.client, LocalBrainSamples.worker)
        val checker = team.world.serveOnPhone(team.script.client, LocalBrainSamples.checker)
        for (agent in listOf(team.director, team.researcher, team.analyst, team.writer, team.reviewer)) {
            team.world.agents.upsert(agent.copy(modelId = if (agent.id == team.reviewer.id) checker.id else worker.id))
        }
        team.script.lookup = { ScriptStep.Reply("""{"checks": [{"fact": "x", "search": "Eiffel Tower"}]}""") }
        val objective = team.start()
        team.settle()
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
        assertEquals(0, team.script.seenBy(OrchestrationProtocol.LOOKUP).size)
        assertTrue(searched.isEmpty())
    }

    @Test
    fun `on the phone the checker names the look-ups in a JSON call without tools, and the search runs`() = runTest {
        val team = TeamFixture(this).setUp()
        team.withSearch()
        val worker = team.world.serveOnPhone(team.script.client, LocalBrainSamples.worker)
        val checker = team.world.serveOnPhone(team.script.client, LocalBrainSamples.checker)
        for (agent in listOf(team.director, team.researcher, team.analyst, team.writer, team.reviewer)) {
            team.world.agents.upsert(agent.copy(modelId = if (agent.id == team.reviewer.id) checker.id else worker.id))
        }
        team.script.lookup = { ScriptStep.Reply("""{"checks": [{"fact": "330 metres", "search": "Eiffel Tower height"}]}""") }
        val objective = team.start()
        team.settle()
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
        val lookup = team.script.seenBy(OrchestrationProtocol.LOOKUP).single().request
        assertEquals(LocalBrainSamples.checker.id.value, lookup.model)
        assertTrue(lookup.jsonOutput && lookup.tools.isEmpty())
        assertEquals(listOf("Eiffel Tower height"), searched)
        val reviewTask = team.tasks.getTree(objective.id).single { it.kind == com.aicontrolcenter.core.tasks.TaskKind.REVIEW }
        val record = team.world.conversations.getEntries(reviewTask.conversationId!!).map { it.message }
        assertTrue(record.any { it.role == ChatRole.TOOL && "330 metres tall" in (it.toolResult?.content ?: "") }, "the search is in the review's record")
    }

    @Test
    fun `the checks in an answer are read, cleaned and capped, and the results text keeps to its size`() {
        val checks = FactLookup.checks(
            """{"checks": [{"fact": "a", "search": "one"}, {"fact": "b", "search": "ONE"}, {"fact": "c", "search": "bob@example.com"},
               {"fact": "d", "search": "two"}, {"fact": "e", "search": "three"}, {"fact": "f", "search": "four"}]}""",
        )
        assertEquals(listOf("one", "two", "three"), checks.map { it.search })
        assertEquals(emptyList(), FactLookup.checks("no JSON"))
        val long = "x ".repeat(5_000)
        val text = FactLookup.text(checks.map { FactLookup.Found(it, true, "Wikipedia", listOf(Triple("T", "https://t.example", long)), null) })!!
        assertTrue(text.length <= FactLookup.MAX_RESULT_CHARS, "${text.length}")
        assertTrue("1. Statement: a" in text && "3. Statement: e" in text, "every statement gets its share")
        assertEquals(null, FactLookup.text(checks.map { FactLookup.Found(it, false, null, emptyList(), "refused") }))
    }
}
