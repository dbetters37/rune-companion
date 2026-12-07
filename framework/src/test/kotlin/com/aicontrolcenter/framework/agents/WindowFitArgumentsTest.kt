package com.aicontrolcenter.framework.agents

import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.ProviderData
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.registry.ProviderKind
import com.aicontrolcenter.core.tools.ToolOutcome
import com.aicontrolcenter.framework.LambdaTool
import com.aicontrolcenter.framework.TestWorld
import com.aicontrolcenter.framework.llm.TokenEstimator
import com.aicontrolcenter.testkit.LocalBrainSamples
import com.aicontrolcenter.testkit.ScriptStep
import com.aicontrolcenter.testkit.ScriptedLlmClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.util.IdentityHashMap
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The text a model wrote into its own older write and edit calls (WP-B, design A7): in the copy the model reads it becomes a
 * short stub, "[wrote notes.txt, 2,340 chars]", the newest call for each file stays whole, and the stored transcript keeps
 * everything. Command output that has to be cut keeps its start and its end.
 */
class WindowFitArgumentsTest {
    private fun write(id: String, path: String, content: String) =
        ToolCallRequest(id, "workspace_write", buildJsonObject { put("path", path); put("content", content); put("overwrite", true) })

    private fun turn(call: ToolCallRequest, result: String = "Saved.") =
        listOf(ChatMessage.assistant("", listOf(call)), ChatMessage.toolResult(call.id, call.name, result))

    private fun contentOf(message: ChatMessage, index: Int = 0): String = (message.toolCalls[index].arguments["content"] as JsonPrimitive).content

    private val v1 = "a".repeat(4_000)
    private val v2 = "b".repeat(4_000)
    private val other = "c".repeat(2_340)

    /** system, user, write notes v1, write plan, write notes v2, then a newest turn that reads. */
    private fun conversation(): List<ChatMessage> = listOf(ChatMessage.system("You are an agent."), ChatMessage.user("Write the notes.")) +
        turn(write("w1", "notes.txt", v1)) + turn(write("w2", "plan.md", other)) + turn(write("w3", "notes.txt", v2)) +
        turn(ToolCallRequest("r1", "workspace_list", JsonObject(emptyMap())), "notes.txt, plan.md")

    @Test
    fun `past half the room, a write that a later write to the same file replaced becomes a stub, the newest stays whole`() {
        val messages = conversation()
        val fit = WindowFit(windowTokens = 5_000, replyRoomTokens = 500)
        assertTrue(TokenEstimator.tokens(messages, emptyList()) in 2_251..4_500, "between half the room and the room")

        val first = fit.fit(messages, emptyList())

        assertEquals("[wrote notes.txt, 4,000 chars]", contentOf(first[2]))
        assertEquals("true", first[2].toolCalls[0].arguments["overwrite"].toString(), "the call stays a valid call with its other arguments")
        assertEquals("notes.txt", (first[2].toolCalls[0].arguments["path"] as JsonPrimitive).content)
        assertEquals(other, contentOf(first[4]), "the only write of plan.md is the newest for its file")
        assertEquals(v2, contentOf(first[6]), "the newest write of notes.txt")
        assertEquals(1, fit.stubbedCount)
        assertEquals(0, fit.leftOutCount + fit.cutCount)
        assertEquals(v1, contentOf(messages[2]), "the stored message is unchanged")
        assertSame(first[2], fit.fit(messages, emptyList())[2], "the same stub on every call keeps the prefix stable")
        for (i in listOf(0, 1, 3, 4, 5, 6, 7, 8, 9)) assertSame(messages[i], first[i])
    }

    @Test
    fun `under half the room nothing is changed, so the engine reads nothing again`() {
        val messages = conversation()
        val fit = WindowFit(windowTokens = 13_000, replyRoomTokens = 2_048)
        val fitted = fit.fit(messages, emptyList())
        assertTrue(fitted.indices.all { fitted[it] === messages[it] })
        assertEquals(0, fit.stubbedCount)
    }

    @Test
    fun `when it still does not fit, older writes become stubs too, oldest first, before the newest turn is touched`() {
        val messages = conversation()
        val fit = WindowFit(windowTokens = 1_700, replyRoomTokens = 300)
        val fitted = fit.fit(messages, emptyList())
        assertEquals("[wrote notes.txt, 4,000 chars]", contentOf(fitted[2]))
        assertEquals("[wrote plan.md, 2,340 chars]", contentOf(fitted[4]))
        assertEquals(v2, contentOf(fitted[6]), "it fits once the two older writes are stubs")
        assertTrue(TokenEstimator.tokens(fitted, emptyList()) <= 1_400, "${TokenEstimator.tokens(fitted, emptyList())}")
        assertSame(messages[8], fitted[8], "the newest turn is whole")
        assertSame(messages[9], fitted[9])
    }

    @Test
    fun `a message the provider must get back unchanged keeps its calls whole`() {
        val ownRecord = ChatMessage(ChatRole.ASSISTANT, toolCalls = listOf(write("w1", "notes.txt", v1)), providerData = ProviderData(ProviderKind.OLLAMA, JsonObject(emptyMap())))
        assertNull(OlderWrites.stub(ownRecord, null))
        val echoed = ownRecord.copy(providerData = ProviderData(ProviderKind.OPENAI_COMPATIBLE, buildJsonObject { put("origin", "x"); put("tool_calls", "[]") }))
        assertNull(OlderWrites.stub(echoed, null))
        val reasoningOnly = ownRecord.copy(providerData = ProviderData(ProviderKind.OPENAI_COMPATIBLE, buildJsonObject { put("origin", "x"); put("reasoning_content", "hm") }))
        assertEquals("[wrote notes.txt, 4,000 chars]", contentOf(OlderWrites.stub(reasoningOnly, null)!!))
    }

    @Test
    fun `inline code sent earlier is replaced only by a later run of a revised version, short arguments stay`() {
        val program = (1..60).joinToString("\n") { "const v$it = compute($it); // step $it of the program" }
        val js = ToolCallRequest("j1", "scripts_run_js", buildJsonObject { put("code", program); put("workspace", "write") })
        val check = ToolCallRequest("j2", "scripts_run_js", buildJsonObject { put("code", "console.log(compute(2))") })
        val revised = ToolCallRequest("j3", "scripts_run_js", buildJsonObject { put("code", program.replace("step 7 ", "step seven ") + "\nconsole.log('done')") })
        val list = ToolCallRequest("r", "workspace_list", JsonObject(emptyMap()))
        // Review of 7 December 2026: a one-line check run after it does not make the program out of date; its code is the only copy.
        val checked = turn(js) + turn(check) + turn(list)
        assertEquals(emptyMap(), OlderWrites.superseded(checked, checked.indexOfLast { it.role == ChatRole.ASSISTANT }))
        assertNull(OlderWrites.stub(checked[0], null), "inline code is not stubbed to make room either")
        // A revised version run later does.
        val messages = turn(js) + turn(check) + turn(revised) + turn(list)
        val superseded = OlderWrites.superseded(messages, messages.indexOfLast { it.role == ChatRole.ASSISTANT })
        assertEquals(mapOf(0 to setOf("j1")), superseded)
        val stubbed = OlderWrites.stub(messages[0], superseded[0])!!
        assertEquals("[code run, ${"%,d".format(program.length)} chars]", (stubbed.toolCalls[0].arguments["code"] as JsonPrimitive).content)
        assertEquals("write", (stubbed.toolCalls[0].arguments["workspace"] as JsonPrimitive).content)
        assertNull(OlderWrites.stub(messages[2], setOf("j2")), "a short call stays as it is")
    }

    @Test
    fun `on the phone, a model that rewrites a file reads the older version as a stub while the transcript keeps it`() = runBlocking<Unit> {
        val world = TestWorld()
        world.register(LambdaTool("save") { ToolOutcome.success("Saved.") })
        val big = "line of the program\n".repeat(400)
        val client = ScriptedLlmClient { _, index ->
            when (index) {
                0 -> ScriptStep.Calls(listOf(ToolCallRequest("s1", "workspace_write", buildJsonObject { put("path", "main.js"); put("content", big) })))
                1 -> ScriptStep.Calls(listOf(ToolCallRequest("s2", "workspace_write", buildJsonObject { put("path", "main.js"); put("content", big + "// fixed\n") })))
                2 -> ScriptStep.Calls(listOf(ToolCallRequest("s3", "test_save", buildJsonObject { put("text", "y") })))
                else -> ScriptStep.Reply("Saved main.js.")
            }
        }
        val model = world.serveOnPhone(client, LocalBrainSamples.worker)
        val agent = world.agent(model, setOf(ToolId("test.save")))
        val request = AgentRunRequest(
            agent, model.id, listOf(ChatMessage.user("Write main.js.")), onPhone = true, contextWindow = 6_000, answerCap = 512,
        )

        val result = world.runner.run(request)

        // workspace_write is not this agent's tool: its calls are refused, but they stay in the transcript as the model wrote them.
        val third = client.requests[2].messages.first { it.toolCalls.any { c -> c.id == "s1" } }
        assertEquals("[wrote main.js, 8,000 chars]", contentOf(third))
        val newest = client.requests[2].messages.first { it.toolCalls.any { c -> c.id == "s2" } }
        assertEquals(big + "// fixed\n", contentOf(newest))
        assertEquals(big, contentOf(result.produced.first { it.toolCalls.any { c -> c.id == "s1" } }), "stored whole")
    }

    // --- head and tail ---

    private val traceback = "Exit code 1 after 30 ms.\n--- output ---\n" + "step done\n".repeat(2_000) +
        "--- errors ---\nTraceback (most recent call last):\n  File \"main.py\", line 7, in <module>\nZeroDivisionError: division by zero"

    @Test
    fun `a command result cut to fit keeps its last line, the real error, other results keep their start`() {
        val cut = WindowFit.cutHeadTail(traceback, 300)
        assertTrue(cut.startsWith("Exit code 1 after 30 ms."), cut.take(80))
        assertTrue(cut.endsWith("ZeroDivisionError: division by zero"), cut.takeLast(80))
        assertTrue(TokenEstimator.tokens(cut) <= 300)

        val fit = WindowFit(windowTokens = 2_000, replyRoomTokens = 300)
        val call = ToolCallRequest("t1", "termux_run", buildJsonObject { put("command", "python main.py") })
        val read = ToolCallRequest("t2", "workspace_read", buildJsonObject { put("path", "big.txt") })
        val messages = listOf(ChatMessage.user("Run it."), ChatMessage.assistant("", listOf(call, read)),
            ChatMessage.toolResult("t1", "termux_run", traceback), ChatMessage.toolResult("t2", "workspace_read", "start of the file " + "z".repeat(20_000)))
        val fitted = fit.fit(messages, emptyList())
        assertTrue(fitted[2].toolResult!!.content.endsWith("ZeroDivisionError: division by zero"))
        assertTrue(fitted[3].toolResult!!.content.startsWith("start of the file"))
        assertTrue(fitted[3].toolResult!!.content.endsWith(WindowFit.cutNote(0).substringAfter(" more characters")))
        assertEquals(2, fit.cutCount)
    }

    @Test
    fun `older command output shortened for a model elsewhere keeps its start and its end`() {
        val rounds = (1..5).flatMap { i ->
            val call = ToolCallRequest("c$i", "scripts_run_shell", buildJsonObject { put("command", "make $i") })
            listOf(ChatMessage.assistant("", listOf(call)), ChatMessage.toolResult("c$i", "scripts_run_shell", traceback))
        }
        val messages = listOf(ChatMessage.user("Build it.")) + rounds
        val shortened = AgentRunner.OlderResults.shorten(messages, IdentityHashMap())
        val oldest = shortened[2].toolResult!!.content
        assertTrue(oldest.startsWith("Exit code 1 after 30 ms."), oldest.take(60))
        assertTrue("ZeroDivisionError: division by zero\n[Shortened by the app" in oldest, oldest.takeLast(300))
        assertTrue(oldest.length < 1_000)
    }

    @Test
    fun `off the phone, out-of-date written files are stubbed first once results and writes pass the room`() {
        val bigFile = "q".repeat(40_000)
        val rounds = (1..4).flatMap { i -> turn(write("w$i", "report.md", bigFile + i), "Saved report.md.") }
        val messages = listOf(ChatMessage.user("Write the report.")) + rounds
        val copies = IdentityHashMap<ChatMessage, ChatMessage>()
        val shortened = AgentRunner.OlderResults.shorten(messages, copies)
        assertEquals("[wrote report.md, 40,001 chars]", contentOf(shortened[1]), "older than the last three rounds and replaced since")
        for (i in listOf(3, 5, 7)) assertSame(messages[i], shortened[i], "the last three rounds are whole")
        assertSame(shortened[1], AgentRunner.OlderResults.shorten(messages, copies)[1])
        // Small files under the room are never touched.
        val small = listOf(ChatMessage.user("Write.")) + (1..5).flatMap { i -> turn(write("s$i", "a.md", "w".repeat(1_000))) }
        val kept = AgentRunner.OlderResults.shorten(small, IdentityHashMap())
        assertTrue(kept.indices.all { kept[it] === small[it] })
    }
}
