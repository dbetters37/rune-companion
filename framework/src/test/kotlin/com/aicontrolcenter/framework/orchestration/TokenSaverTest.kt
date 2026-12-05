package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.LlmException
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.tasks.ObjectiveOptions
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.agents.AgentRunner
import com.aicontrolcenter.framework.memory.MemoryTools
import com.aicontrolcenter.framework.operator.PermissionRequestTool
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.planJson
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.task
import com.aicontrolcenter.testkit.ScriptStep
import com.aicontrolcenter.testkit.ScriptedLlmClient.Companion.call
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Test
import java.util.IdentityHashMap
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The token saver (5 December 2026): work that stops early is handed in, not thrown away; a task that did not finish is
 * gone on from, not redone; older long tool results are shortened for models elsewhere; one run keeps one conversation
 * key; and tools nobody uses on a step are not offered.
 */
class TokenSaverTest {

    private fun TeamFixture.onePlan(title: String = "Find three note apps") {
        script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("r", title, listOf("research"), assignee = "Researcher")))) }
    }

    @Test
    fun `a task stopped by the stuck guard hands in what it has, and the result is used, marked as partial`() = runTest {
        val team = TeamFixture(this).setUp()
        team.onePlan()
        // The same call with the same answer over and over: the stuck guard stops the run.
        team.script.work = { ScriptStep.Calls(listOf(call("c", "team_list_agents"))) }
        team.script.close = { s ->
            ScriptStep.Reply("Notally and Joplin so far; the third app is not checked.").also {
                // The same tool definitions as before (the cached start, and providers that want tools with tool calls), none allowed.
                assertTrue(s.request.tools.isNotEmpty())
                assertEquals(com.aicontrolcenter.core.llm.ToolChoice.NONE, s.request.toolChoice)
            }
        }
        val objective = team.start(options = ObjectiveOptions(reviewResults = false))
        team.settle()

        val work = team.work(objective.id).single()
        assertEquals(TaskStatus.COMPLETED, work.status, work.statusDetail)
        val result = assertNotNull(work.result)
        assertTrue(result.startsWith("Notally and Joplin so far; the third app is not checked."), result)
        assertTrue(StepRunner.HANDED_IN_NOTE in result && AgentRunner.Repeats.NOTICE in result, result)
        assertEquals(1, team.script.seenBy(OrchestrationProtocol.CLOSE).size, "one closing call")
        assertEquals(1, team.script.seenBy(OrchestrationProtocol.TASK).map { it.request.messages.first() }.distinct().size, "the task is not run again")
        val limit = team.limitMessages(objective.id).single().body
        assertTrue(StepRunner.USED_WHAT_IT_HAD in limit, limit)
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
    }

    @Test
    fun `a task whose run failed after it had worked goes on from that work on its next attempt instead of starting over`() = runTest {
        val team = TeamFixture(this).setUp()
        team.onePlan()
        var failedOnce = false
        team.script.work = { s ->
            when {
                !team.script.afterTools(s) && !failedOnce -> ScriptStep.Calls(listOf(call("look", "team_list_agents")))
                !failedOnce -> {
                    failedOnce = true
                    ScriptStep.Fail(LlmException.MalformedResponse("The reply could not be read."))
                }
                else -> ScriptStep.Reply("Three apps: Notally, Joplin, Standard Notes.")
            }
        }
        val objective = team.start(options = ObjectiveOptions(reviewResults = false))
        team.settle()

        val work = team.work(objective.id).single()
        assertEquals(TaskStatus.COMPLETED, work.status, work.statusDetail)
        assertEquals("Three apps: Notally, Joplin, Standard Notes.", work.result)
        val again = team.script.seenBy(OrchestrationProtocol.TASK).last()
        assertTrue(again.brief.startsWith(OrchestrationProtocol.TASK) && "Go on from where you stopped" in again.brief, again.brief)
        assertTrue("could not be read" in again.brief, "it says why the last run stopped: ${again.brief}")
        val messages = again.request.messages
        assertTrue(messages.any { it.role == ChatRole.TOOL && it.toolResult?.callId == "look" }, "the earlier tool result is carried")
        assertEquals(1, messages.count { it.role == ChatRole.USER && BriefWriter.H_TASK in it.text }, "the first brief once, not twice")
        assertEquals(1, team.script.seenBy(OrchestrationProtocol.TASK).count { !team.script.afterTools(it) && it.brief.contains(BriefWriter.H_TASK) })
    }

    @Test
    fun `older long results are shortened only past the room and outside the last rounds, the oldest first, and the cut copy is the same each time`() {
        val long = "x".repeat(9_000)
        val results = (1..4).map { toolResult("r$it", long) }
        val messages = listOf(ChatMessage.system("You are an agent."), ChatMessage.user("Do it.")) +
            results.flatMapIndexed { i, r -> listOf(assistantCall("r${i + 1}"), r) }
        val copies = IdentityHashMap<ChatMessage, ChatMessage>()
        val shortened = AgentRunner.OlderResults.shorten(messages, copies)

        // 36,000 characters of results: over the room, so the oldest result outside the last three rounds is cut, and only it.
        val older = shortened[3].toolResult!!.content
        assertEquals(AgentRunner.OlderResults.KEPT, older.substringBefore("\n[Shortened").length)
        assertTrue("8400 more characters" in older && "kept in the task's record" in older, older.takeLast(200))
        for (i in listOf(5, 7, 9)) assertSame(messages[i], shortened[i], "the last three rounds are whole")
        assertSame(shortened[3], AgentRunner.OlderResults.shorten(messages, copies)[3], "the same copy on every call keeps the prompt prefix stable")
        assertEquals(long, results[0].toolResult!!.content, "the record keeps the full text")

        // Under the room nothing is cut, however old.
        val small = (1..5).map { toolResult("s$it", "y".repeat(5_000)) }
        val few = listOf(ChatMessage.user("Do it.")) + small.flatMapIndexed { i, r -> listOf(assistantCall("s${i + 1}"), r) }
        val kept = AgentRunner.OlderResults.shorten(few, IdentityHashMap())
        assertTrue(kept.indices.all { kept[it] === few[it] }, "25,000 characters fit")
    }

    @Test
    fun `an answer that needs the earlier pages gets them whole, and the run keeps one conversation key`() = runTest {
        val team = TeamFixture(this).setUp()
        team.onePlan()
        team.world.register(com.aicontrolcenter.framework.LambdaTool("page", required = listOf("text")) { args ->
            com.aicontrolcenter.core.tools.ToolOutcome.success(pageText(args))
        })
        team.world.agents.upsert(team.researcher.copy(toolIds = team.researcher.toolIds + com.aicontrolcenter.core.ToolId("test.page")))
        team.script.work = { s ->
            when (val read = s.request.messages.count { it.role == ChatRole.TOOL }) {
                in 0..2 -> ScriptStep.Calls(listOf(call("p$read", "test_page", named("ABC"[read]))))
                else -> ScriptStep.Reply("A, B and C compared.")
            }
        }
        val objective = team.start(options = ObjectiveOptions(reviewResults = false))
        team.settle()

        val calls = team.script.seenBy(OrchestrationProtocol.TASK)
        assertEquals(4, calls.size)
        val answer = calls.last().request.messages.filter { it.role == ChatRole.TOOL }.map { it.toolResult!!.content }
        assertEquals(listOf("A", "B", "C").map { pageText(it) }, answer, "every page whole in the call that writes the answer")
        assertEquals(1, calls.map { it.request.conversationKey }.distinct().size, "one key for the whole run")
        assertTrue(calls.first().request.conversationKey!!.startsWith("run-"))
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
    }

    @Test
    fun `the closing call and the first call of a carried run read every result whole`() = runTest {
        val team = TeamFixture(this).setUp()
        team.onePlan()
        team.world.register(com.aicontrolcenter.framework.LambdaTool("page", required = listOf("text")) { args ->
            com.aicontrolcenter.core.tools.ToolOutcome.success(pageText(args, 12_000))
        })
        team.world.agents.upsert(team.researcher.copy(toolIds = team.researcher.toolIds + com.aicontrolcenter.core.ToolId("test.page")))
        // Four different pages (48,000 characters), then the same page again and again: the stuck guard ends the run.
        team.script.work = { s ->
            val read = s.request.messages.count { it.role == ChatRole.TOOL }
            ScriptStep.Calls(listOf(call("p$read", "test_page", named("ABCDDD"[minOf(read, 5)]))))
        }
        val objective = team.start(options = ObjectiveOptions(reviewResults = false))
        team.settle()

        val work = team.script.seenBy(OrchestrationProtocol.TASK)
        assertTrue(work.any { s -> s.request.messages.any { "[Shortened by the app" in it.toolResult?.content.orEmpty() } }, "the run's own calls cut the oldest")
        val closing = team.script.seenBy(OrchestrationProtocol.CLOSE).single()
        val pages = closing.request.messages.filter { it.role == ChatRole.TOOL }.map { it.toolResult!!.content }
        assertTrue(pages.none { "[Shortened by the app" in it }, "the closing call answers from whole results")
        assertEquals(pageText("A", 12_000), pages.first())
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)

        // A run that goes on from that work: its first call carries every result whole.
        val carried = TeamFixture(this).setUp()
        carried.onePlan()
        carried.world.register(com.aicontrolcenter.framework.LambdaTool("page", required = listOf("text")) { args ->
            com.aicontrolcenter.core.tools.ToolOutcome.success(pageText(args, 12_000))
        })
        carried.world.agents.upsert(carried.researcher.copy(toolIds = carried.researcher.toolIds + com.aicontrolcenter.core.ToolId("test.page")))
        var failed = false
        carried.script.work = { s ->
            val read = s.request.messages.count { it.role == ChatRole.TOOL }
            when {
                read < 4 && !failed -> ScriptStep.Calls(listOf(call("p$read", "test_page", named("ABCD"[read]))))
                !failed -> {
                    failed = true
                    ScriptStep.Fail(LlmException.MalformedResponse("The reply could not be read."))
                }
                else -> ScriptStep.Reply("A to D compared.")
            }
        }
        carried.start(options = ObjectiveOptions(reviewResults = false))
        carried.settle()
        val again = carried.script.seenBy(OrchestrationProtocol.TASK).last()
        assertTrue("Go on from where you stopped" in again.brief, again.brief)
        val carriedPages = again.request.messages.filter { it.role == ChatRole.TOOL }.map { it.toolResult!!.content }
        assertEquals(4, carriedPages.size)
        assertTrue(carriedPages.none { "[Shortened by the app" in it }, "the work it is told to use is whole")
    }

    @Test
    fun `reading again a page the app shortened is not going round in circles`() = runTest {
        val team = TeamFixture(this).setUp()
        team.onePlan()
        team.world.register(com.aicontrolcenter.framework.LambdaTool("page", required = listOf("text")) { args ->
            com.aicontrolcenter.core.tools.ToolOutcome.success(pageText(args, 12_000))
        })
        team.world.agents.upsert(team.researcher.copy(toolIds = team.researcher.toolIds + com.aicontrolcenter.core.ToolId("test.page")))
        // A to E, then A and B again three times: before, A B A B A B with the same answers ended the run as stuck.
        val order = "ABCDEABABAB"
        team.script.work = { s ->
            val read = s.request.messages.count { it.role == ChatRole.TOOL }
            if (read < order.length) ScriptStep.Calls(listOf(call("p$read", "test_page", named(order[read]))))
            else ScriptStep.Reply("A and B compared.")
        }
        val objective = team.start(options = ObjectiveOptions(reviewResults = false))
        team.settle()

        val work = team.work(objective.id).single()
        assertEquals("A and B compared.", work.result, work.statusDetail)
        assertTrue(team.script.seenBy(OrchestrationProtocol.CLOSE).isEmpty(), "not stopped")
    }

    @Test
    fun `a work step offers memory saving only when the owner wants knowledge saved, and the permission check only to agents with phone tools`() = runTest {
        val team = TeamFixture(this).setUp()
        team.onePlan()
        team.world.agents.upsert(team.researcher.copy(toolIds = team.researcher.toolIds + MemoryTools.SAVE_ID + PermissionRequestTool.ID))
        team.start(options = ObjectiveOptions(reviewResults = false))
        team.settle()
        val names = team.script.seenBy(OrchestrationProtocol.TASK).single().request.tools.map { it.name }
        assertFalse(names.any { it == "memory_save" }, names.toString())
        assertFalse(names.any { it == "permissions_request" }, "no phone tool to ask about: $names")

        val saving = TeamFixture(this).setUp()
        saving.onePlan()
        saving.world.agents.upsert(saving.researcher.copy(toolIds = saving.researcher.toolIds + MemoryTools.SAVE_ID))
        saving.start(options = ObjectiveOptions(reviewResults = false, saveKnowledge = true))
        saving.settle()
        assertTrue(saving.script.seenBy(OrchestrationProtocol.TASK).single().request.tools.any { it.name == "memory_save" })
    }

    private fun named(name: Char) = JsonObject(mapOf("text" to kotlinx.serialization.json.JsonPrimitive(name.toString())))

    private fun pageText(args: JsonObject, size: Int = 4_000): String =
        pageText((args["text"] as kotlinx.serialization.json.JsonPrimitive).content, size)

    private fun pageText(name: String, size: Int = 4_000): String = "Page $name. " + "fact of $name ".repeat(size / (9 + name.length))

    private fun assistantCall(id: String) = ChatMessage.assistant("", listOf(ToolCallRequest(id, "tool", JsonObject(emptyMap()))))

    private fun toolResult(id: String, content: String) = ChatMessage.toolResult(id, "tool", content)
}
