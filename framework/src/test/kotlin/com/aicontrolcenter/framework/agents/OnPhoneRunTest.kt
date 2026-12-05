package com.aicontrolcenter.framework.agents

import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.LlmClient
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.registry.ModelCapabilities
import com.aicontrolcenter.core.tools.ToolOutcome
import com.aicontrolcenter.framework.LambdaTool
import com.aicontrolcenter.framework.TestWorld
import com.aicontrolcenter.framework.llm.TokenEstimator
import com.aicontrolcenter.framework.tools.ClockTool
import com.aicontrolcenter.framework.tools.CutOffCalls
import com.aicontrolcenter.testkit.LocalBrainSamples
import com.aicontrolcenter.testkit.ScriptStep
import com.aicontrolcenter.testkit.ScriptedLlmClient
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * One run of an agent whose model is on this phone: no time limit but a repeat guard, a conversation kept
 * inside the model's window (rule 5), and a tool call the output limit cut short (rule 6).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OnPhoneRunTest {
    private val world = TestWorld()

    private fun call(id: String, function: String = "clock_now") = ScriptedLlmClient.call(id, function)

    private suspend fun onPhone(client: LlmClient, tools: Set<ToolId> = setOf(ClockTool.ID), window: Int? = null): AgentRunRequest {
        val model = world.serveOnPhone(client, LocalBrainSamples.worker)
        val agent = world.agent(model, tools)
        return AgentRunRequest(
            agent, model.id, listOf(ChatMessage.user("Read the files and tell me what they say.")), onPhone = true,
            contextWindow = window ?: model.capabilities.contextWindow, answerCap = model.capabilities.maxOutputTokens,
        )
    }

    // --- rule 4 as the owner decided it (no time limit on the phone) and the guards that stay ---

    @Test
    fun `a model on this phone has no time limit, whatever the owner's old on-phone minutes say`() = runTest {
        world.time.source = testTimeSource
        var minutes = 40L
        val slow = ScriptedLlmClient { _, _ ->
            delay(minutes * 60_000L)
            ScriptStep.Reply("Done after $minutes minutes.")
        }
        val request = onPhone(slow)
        assertEquals(RunEnd.COMPLETED, world.runner.run(request).end, "40 minutes is over the general 15")
        // Ten hours for one turn, with an on-phone minute setting still stored from before: nothing stops it.
        world.settings.update { it.copy(onPhoneTaskTimeoutMinutes = 20) }
        minutes = 600
        val long = world.runner.run(request)
        assertEquals(RunEnd.COMPLETED, long.end, long.notice)
        assertEquals("Done after 600 minutes.", long.text)
        // A caller's own limit (a routine's, say) still holds.
        val bounded = world.runner.run(request.copy(limits = RunLimits(timeoutMs = 30 * 60_000L)))
        assertEquals(RunEnd.TIMED_OUT, bounded.end)
    }

    @Test
    fun `on the phone the same call answered the same way three times in a row ends the run as stuck, with a plain notice`() = runTest {
        var calls = 0
        val looping = ScriptedLlmClient { _, _ -> ScriptStep.Calls(listOf(call("c${calls++}", "test_same"))) }
        world.register(LambdaTool("same") { ToolOutcome.success("Nothing new.") })
        val looped = world.runner.run(onPhone(looping, tools = setOf(ToolId("test.same"))))
        assertEquals(RunEnd.STUCK, looped.end)
        assertEquals(AgentRunner.Repeats.NOTICE, looped.notice)
        assertTrue("going round in circles" in looped.notice.orEmpty())
        assertEquals(3, looped.toolCalls)
    }

    @Test
    fun `two calls taking turns, read then tap Next with nothing changing, are a loop too, though each read has a new snapshot number`() = runTest {
        var snapshot = 40
        world.register(LambdaTool("look") { ToolOutcome.success("Screen of \"Shop\", snapshot ${snapshot++}. 1 Button \"Next\"") })
        world.register(LambdaTool("next") { ToolOutcome.success("Tapped \"Next\". Read the screen again to see what changed.") })
        var turn = 0
        val alternating = ScriptedLlmClient { _, _ -> ScriptStep.Calls(listOf(call("a${turn}", if (turn++ % 2 == 0) "test_look" else "test_next"))) }
        val looped = world.runner.run(onPhone(alternating, tools = setOf(ToolId("test.look"), ToolId("test.next"))))
        assertEquals(RunEnd.STUCK, looped.end, looped.notice)
        assertEquals(6, looped.toolCalls, "A, B, A, B, A, B: the cycle of two seen three times")
        assertTrue("same 2 tool calls 3 times in a row" in looped.notice.orEmpty(), looped.notice)
    }

    @Test
    fun `a wizard read page by page, tapping Next each time, moves on and is not a loop`() = runTest {
        var page = 1
        world.register(LambdaTool("look") { ToolOutcome.success("Screen of \"Setup\", snapshot ${page * 7}. Page $page of 12") })
        world.register(LambdaTool("next") { page++; ToolOutcome.success("Tapped \"Next\". Read the screen again to see what changed.") })
        var turn = 0
        val wizard = ScriptedLlmClient { _, _ ->
            if (turn >= 24) ScriptStep.Reply("All 12 pages done.") else ScriptStep.Calls(listOf(call("w${turn}", if (turn++ % 2 == 0) "test_look" else "test_next")))
        }
        val done = world.runner.run(onPhone(wizard, tools = setOf(ToolId("test.look"), ToolId("test.next"))))
        assertEquals(RunEnd.COMPLETED, done.end, done.notice)
        assertEquals(24, done.toolCalls)
    }

    @Test
    fun `the repeat guard finds cycles of up to five calls and leaves the snapshot number out of the key`() {
        val r = AgentRunner.Repeats
        assertEquals(1, r.cycle(listOf("x", "a", "a", "a")))
        assertEquals(2, r.cycle(listOf("a", "b", "a", "b", "a", "b")))
        assertEquals(3, r.cycle(listOf("a", "b", "c", "a", "b", "c", "a", "b", "c")))
        assertEquals(null, r.cycle(listOf("a", "b", "a", "b", "a", "c")))
        assertEquals(null, r.cycle(listOf("a", "b", "a", "b")))
        assertEquals(null, r.cycle((1..15).map { "call $it" }))
        assertEquals(
            r.key("screen_tap", "{\"snapshot\":41,\"element\":5}", "Screen of X, snapshot 41."),
            r.key("screen_tap", "{\"snapshot\":42,\"element\":5}", "Screen of X, snapshot 42."),
        )
        assertFalse(r.key("screen_tap", "{\"snapshot\":41,\"element\":5}", "ok") == r.key("screen_tap", "{\"snapshot\":41,\"element\":6}", "ok"))
    }

    @Test
    fun `the same call with a new answer each time is not a loop, and there is no count of model calls of the framework's`() = runTest {
        var tick = 0
        world.register(LambdaTool("ticker") { ToolOutcome.success("Tick ${tick++}") })
        var more = 0
        val polling = ScriptedLlmClient { _, _ -> if (more >= 60) ScriptStep.Reply("Done polling.") else ScriptStep.Calls(listOf(call("p${more++}", "test_ticker"))) }
        val polled = world.runner.run(onPhone(polling, tools = setOf(ToolId("test.ticker"))))
        // 61 model calls and 60 tool calls: far past the old 24 and 40, and nothing stopped it.
        assertEquals(RunEnd.COMPLETED, polled.end, polled.notice)
        assertEquals(60, polled.toolCalls)
        // A caller's own count still holds.
        more = 0
        val bounded = world.runner.run(onPhone(polling, tools = setOf(ToolId("test.ticker"))).copy(limits = RunLimits(maxModelCalls = 5)))
        assertEquals(RunEnd.MODEL_CALL_LIMIT, bounded.end, bounded.notice)
    }

    @Test
    fun `a model elsewhere is judged by the same repeat guard`() = runTest {
        world.register(LambdaTool("same") { ToolOutcome.success("Nothing new.") })
        var cloudCalls = 0
        val cloud = world.serve(ScriptedLlmClient { _, _ -> ScriptStep.Calls(listOf(call("k${cloudCalls++}", "test_same"))) }, ModelCapabilities(toolCalling = true))
        val elsewhere = world.runner.run(AgentRunRequest(world.agent(cloud, setOf(ToolId("test.same"))), cloud.id, listOf(ChatMessage.user("Hello"))))
        assertEquals(RunEnd.STUCK, elsewhere.end, elsewhere.notice)
        assertEquals(AgentRunner.Repeats.NOTICE, elsewhere.notice)
        assertEquals(3, elsewhere.toolCalls)
    }

    @Test
    fun `a model elsewhere has no time limit of the framework's either`() = runTest {
        world.time.source = testTimeSource
        world.settings.update { it.copy(taskTimeoutMinutes = 15) }
        val slow = ScriptedLlmClient { _, _ ->
            delay(5 * 60 * 60_000L)
            ScriptStep.Reply("Done.")
        }
        val model = world.serve(slow, ModelCapabilities(toolCalling = true))
        val elsewhere = world.runner.run(AgentRunRequest(world.agent(model), model.id, listOf(ChatMessage.user("Hello"))))
        assertEquals(RunEnd.COMPLETED, elsewhere.end, elsewhere.notice)
    }

    // --- rule 5: what does not fit the window is cut, not failed ---

    private fun bigFiles() {
        world.register(LambdaTool("old") { ToolOutcome.success("OLD-FILE " + "a".repeat(12_000)) })
        // Under what the tool executor itself lets a result be (about 16,000 characters).
        world.register(LambdaTool("new") { ToolOutcome.success("NEW-FILE " + "b".repeat(14_000)) })
    }

    @Test
    fun `a tool result too large for the window is cut with a note, in the model's copy only`() = runTest {
        bigFiles()
        val client = ScriptedLlmClient.script(ScriptStep.Calls(listOf(call("a", "test_new"))), ScriptStep.Reply("It says b, many times."))
        val request = onPhone(client, tools = setOf(ToolId("test.new")), window = 4_000)

        val result = world.runner.run(request)

        assertEquals(RunEnd.COMPLETED, result.end)
        val read = client.requests[1].messages.last { it.role == ChatRole.TOOL }.toolResult!!.content
        assertTrue(read.startsWith("NEW-FILE bbbb"), "the beginning is kept")
        assertTrue("more characters did not fit what this model can keep in mind at once" in read, read.takeLast(200))
        assertTrue(TokenEstimator.tokens(client.requests[1].messages, client.requests[1].tools) <= 4_000 - 1_000, "the request fits the window less the room for the answer")
        val stored = result.produced.first { it.role == ChatRole.TOOL }.toolResult!!.content
        assertEquals(14_009, stored.length, "what is stored and shown is the tool's whole text")
    }

    @Test
    fun `when the conversation outgrows the window its oldest tool results are left out first, and stay left out`() = runTest {
        bigFiles()
        val client = ScriptedLlmClient.script(
            // Three different reads (the repeat guard ends a run that makes the same call with the same answer three times).
            ScriptStep.Calls(listOf(ScriptedLlmClient.call("a", "test_old", buildJsonObject { put("count", 1) }))),
            ScriptStep.Calls(listOf(ScriptedLlmClient.call("b", "test_old", buildJsonObject { put("count", 2) }))),
            ScriptStep.Calls(listOf(ScriptedLlmClient.call("c", "test_old", buildJsonObject { put("count", 3) }))),
            ScriptStep.Reply("Read three times."),
        )
        // Room for two results of about 3,000 tokens, not for three.
        val request = onPhone(client, tools = setOf(ToolId("test.old")), window = 9_500)

        val result = world.runner.run(request)

        assertEquals(RunEnd.COMPLETED, result.end)
        fun results(index: Int) = client.requests[index].messages.filter { it.role == ChatRole.TOOL }.map { it.toolResult!!.content }
        assertTrue(results(2).all { it.startsWith("OLD-FILE") }, "two results fit")
        val last = results(3)
        assertEquals(
            "[Left out to make room: the result of test_old, 12009 characters. It was read earlier in this task; call the tool again if you still need it.]",
            last[0],
        )
        assertTrue(last[1].startsWith("OLD-FILE") && last[2].startsWith("OLD-FILE"), "the newer results are whole")
        assertTrue(last[2].length == 12_009, "the newest result is never the one left out")
        assertEquals(3, result.produced.count { it.role == ChatRole.TOOL && it.toolResult!!.content.length == 12_009 }, "nothing stored was shortened")
    }

    @Test
    fun `a model elsewhere is sent everything as before, whatever window it states`() = runTest {
        bigFiles()
        val client = ScriptedLlmClient.script(ScriptStep.Calls(listOf(call("a", "test_new"))), ScriptStep.Reply("Done."))
        val model = world.serve(client, ModelCapabilities(toolCalling = true, contextWindow = 4_000))
        val agent = world.agent(model, setOf(ToolId("test.new")))
        world.runner.run(AgentRunRequest(agent, model.id, listOf(ChatMessage.user("Read it.")), contextWindow = 4_000))
        assertEquals(14_009, client.requests[1].messages.last().toolResult!!.content.length, "a window stated for a model elsewhere is often a guess: nothing is cut on it")
    }

    @Test
    fun `window fitting is steady - the same messages give the same request again`() {
        val fit = WindowFit(windowTokens = 3_000, replyRoomTokens = 500)
        val old = ChatMessage.toolResult("a", "workspace_read", "x".repeat(8_000))
        val messages = listOf(
            ChatMessage.system("You are an agent."), ChatMessage.user("Read both."),
            ChatMessage.assistant("", listOf(ToolCallRequest("a", "workspace_read", JsonObject(emptyMap())))), old,
            ChatMessage.assistant("", listOf(ToolCallRequest("b", "workspace_read", JsonObject(emptyMap())))), ChatMessage.toolResult("b", "workspace_read", "y".repeat(8_000)),
        )
        val first = fit.fit(messages, emptyList())
        val second = fit.fit(messages, emptyList())
        assertEquals(first, second)
        assertTrue(first[3].toolResult!!.content.startsWith("[Left out to make room: the result of workspace_read, 8000 characters."))
        assertTrue(TokenEstimator.tokens(first, emptyList()) <= 2_500)
        assertEquals(1, fit.leftOutCount)
        assertTrue(first[1] === messages[1], "messages that are not shortened are passed on as they are")
    }

    @Test
    fun `a conversation that fits is not touched`() {
        val fit = WindowFit(windowTokens = 13_000, replyRoomTokens = 2_048)
        val messages = listOf(ChatMessage.system("s"), ChatMessage.user("u"), ChatMessage.toolResult("a", "t", "z".repeat(4_000)))
        assertEquals(messages, fit.fit(messages, emptyList()))
        assertEquals(0, fit.leftOutCount + fit.cutCount)
    }

    // --- rule 6: a tool call cut short by the output limit ---

    private fun cut(id: String) = ToolCallRequest(id, "clock_now", JsonObject(emptyMap()), ToolCallRequest.CUT_OFF)

    @Test
    fun `a tool call the output limit cut short is not run - the model is told how to make it fit and goes on`() = runTest {
        val client = ScriptedLlmClient.script(
            ScriptStep.Calls(listOf(cut("call_1")), text = "I will write the file to the workspace."),
            ScriptStep.Calls(listOf(call("call_2"))),
            ScriptStep.Reply("It is late."),
        )

        val result = world.runner.run(onPhone(client))

        assertEquals(RunEnd.COMPLETED, result.end)
        assertEquals("It is late.", result.text)
        val (told, ran) = result.produced.mapNotNull { it.toolResult }
        assertTrue(told.isError)
        assertEquals(CutOffCalls.answer("clock_now"), told.content)
        assertTrue("cut off at your output limit" in told.content && "less text" in told.content)
        assertFalse(ran.isError)
        assertEquals(told, client.requests[1].messages.last().toolResult, "the model reads what happened to its call")
    }

    @Test
    fun `two cut calls in a row end the run as cut off, and what was written before them is not passed off as the answer`() = runTest {
        val client = ScriptedLlmClient.script(
            ScriptStep.Calls(listOf(cut("call_1")), text = "I will write the file to the workspace."),
            ScriptStep.Calls(listOf(cut("call_2")), text = "Writing the file now."),
            ScriptStep.Reply("never asked"),
        )

        val result = world.runner.run(onPhone(client).copy(handInEarly = false))

        assertEquals(RunEnd.TRUNCATED, result.end)
        assertEquals("", result.text, "an announcement is not a result")
        assertEquals(CutOffCalls.NOTICE, result.notice)
        assertEquals(2, client.requests.size)
        assertEquals(2, result.produced.count { it.toolResult?.isError == true }, "both calls were answered, so the conversation can go on later")
    }

    @Test
    fun `two cut calls in a row - the run hands in what it has with a closing call without tools`() = runTest {
        val client = ScriptedLlmClient.script(
            ScriptStep.Calls(listOf(cut("call_1")), text = "I will write the file to the workspace."),
            ScriptStep.Calls(listOf(cut("call_2")), text = "Writing the file now."),
            ScriptStep.Reply("The files say: hello."),
        )

        val result = world.runner.run(onPhone(client))

        assertEquals(RunEnd.TRUNCATED, result.end)
        assertTrue(result.handedIn)
        assertEquals("The files say: hello.", result.text, "the closing answer, not the announcement")
        assertEquals(3, client.requests.size)
        assertEquals(emptyList(), client.requests.last().tools)
    }

    @Test
    fun `a cut call followed by a call that fits starts the count again`() = runTest {
        val client = ScriptedLlmClient.script(
            ScriptStep.Calls(listOf(cut("c1"))), ScriptStep.Calls(listOf(call("c2"))), ScriptStep.Calls(listOf(cut("c3"))), ScriptStep.Calls(listOf(call("c4"))), ScriptStep.Reply("Done."),
        )
        assertEquals(RunEnd.COMPLETED, world.runner.run(onPhone(client)).end)
    }
}
