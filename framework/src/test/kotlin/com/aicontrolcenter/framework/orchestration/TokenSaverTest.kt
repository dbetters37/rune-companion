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
        team.script.close = { s -> ScriptStep.Reply("Notally and Joplin so far; the third app is not checked.").also { assertEquals(emptyList(), s.request.tools) } }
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
    fun `older long tool results are shortened for a model elsewhere, the newest stays whole, and the cut copy is the same each time`() {
        val long = "x".repeat(5_000)
        val first = toolResult("a", long)
        val second = toolResult("b", long)
        val messages = listOf(
            ChatMessage.system("You are an agent."), ChatMessage.user("Do it."),
            assistantCall("a"), first, assistantCall("b"), second,
        )
        val copies = IdentityHashMap<ChatMessage, ChatMessage>()
        val shortened = AgentRunner.OlderResults.shorten(messages, copies)

        val older = shortened[3].toolResult!!.content
        assertEquals(AgentRunner.OlderResults.KEPT, older.substringBefore("\n[Shortened").length)
        assertTrue("4400 more characters" in older && "kept in the task's record" in older, older.takeLast(200))
        assertSame(second, shortened[5], "the result the model has not answered yet is whole")
        assertSame(shortened[3], AgentRunner.OlderResults.shorten(messages, copies)[3], "the same copy on every call keeps the prompt prefix stable")
        assertEquals(long, first.toolResult!!.content, "the record keeps the full text")
        val short = toolResult("c", "short")
        val kept = AgentRunner.OlderResults.shorten(listOf(assistantCall("c"), short, ChatMessage.assistant("ok")), copies)
        assertSame(short, kept[1], "a short result is never cut")
    }

    @Test
    fun `a run elsewhere sends the older page whole once and then shortened, keeps one conversation key, and its record is whole`() = runTest {
        val team = TeamFixture(this).setUp()
        team.onePlan()
        val page = "word ".repeat(1_000)
        team.world.register(com.aicontrolcenter.framework.LambdaTool("big") { com.aicontrolcenter.core.tools.ToolOutcome.success(page) })
        team.world.agents.upsert(team.researcher.copy(toolIds = team.researcher.toolIds + com.aicontrolcenter.core.ToolId("test.big")))
        team.script.work = { s ->
            val results = s.request.messages.count { it.role == ChatRole.TOOL }
            when (results) {
                0 -> ScriptStep.Calls(listOf(call("p1", "test_big")))
                1 -> ScriptStep.Calls(listOf(call("p2", "team_list_agents")))
                else -> ScriptStep.Reply("Done.")
            }
        }
        val objective = team.start(options = ObjectiveOptions(reviewResults = false))
        team.settle()

        val calls = team.script.seenBy(OrchestrationProtocol.TASK)
        assertEquals(3, calls.size)
        assertEquals(page, calls[1].request.messages.last { it.role == ChatRole.TOOL }.toolResult!!.content, "whole while it is the newest")
        val later = calls[2].request.messages.first { it.toolResult?.callId == "p1" }.toolResult!!.content
        assertTrue(later.length < page.length && "[Shortened by the app" in later, later.takeLast(200))
        val keys = calls.map { it.request.conversationKey }.distinct()
        assertEquals(1, keys.size, "one key for the whole run")
        assertTrue(keys.single()!!.startsWith("run-"))
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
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

    private fun assistantCall(id: String) = ChatMessage.assistant("", listOf(ToolCallRequest(id, "tool", JsonObject(emptyMap()))))

    private fun toolResult(id: String, content: String) = ChatMessage.toolResult(id, "tool", content)
}
