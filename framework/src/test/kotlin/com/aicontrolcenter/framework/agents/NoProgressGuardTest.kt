package com.aicontrolcenter.framework.agents

import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.tools.ToolOutcome
import com.aicontrolcenter.framework.LambdaTool
import com.aicontrolcenter.framework.TestWorld
import com.aicontrolcenter.framework.orchestration.OrchestrationProtocol
import com.aicontrolcenter.testkit.ScriptStep
import com.aicontrolcenter.testkit.ScriptedLlmClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The no-progress guard (WP-B, design A6): the same error again and again, whatever is edited in between, or rounds that
 * repeat earlier ones with nothing new, end the run, which then hands in what it has. Work that brings something new is
 * never ended, however long it goes on: the guard is not a count.
 */
class NoProgressGuardTest {
    private val world = TestWorld()

    private fun call(id: String, name: String, vararg args: Pair<String, String>) =
        ToolCallRequest(id, name, JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v) }))

    private fun closing(request: com.aicontrolcenter.core.llm.ChatRequest) =
        request.messages.lastOrNull { it.role == ChatRole.USER }?.text?.startsWith(OrchestrationProtocol.CLOSE) == true

    // --- error signatures ---

    @Test
    fun `the same mistake on another line has the same signature, a different error does not`() {
        val a = NoProgress.signature("scripts_run_js", "The script failed at line 8: ReferenceError: \"require\" is not defined.")
        val b = NoProgress.signature("scripts_run_js", "The script failed at line 9: ReferenceError: \"require\" is not defined.")
        val c = NoProgress.signature("scripts_run_js", "The script failed at line 9: TypeError: x is not a function")
        assertEquals(a, b)
        assertNotEquals(a, c)
        assertNotEquals(a, NoProgress.signature("termux_run", "The script failed at line 8: ReferenceError: \"require\" is not defined."))
    }

    @Test
    fun `a traceback is known by its first line and its last error line, with paths, positions and times masked`() {
        fun run(line: Int, ms: Int, dir: String) = "Exit code 1 after $ms ms.\n--- output ---\n(none)\n--- errors ---\n" +
            "Traceback (most recent call last):\n  File \"/data/data/com.termux/files/home/$dir/main.py\", line $line, in <module>\n" +
            "    total += int(row)\nValueError: invalid literal for int() with base 10: '1O50'"
        assertEquals(NoProgress.signature("termux_run", run(12, 40, "a")), NoProgress.signature("termux_run", run(14, 51, "b")))
        assertEquals("ValueError: invalid literal for int() with base 10: '1O50'", NoProgress.errorLine(run(12, 40, "a")))
        val other = run(12, 40, "a").replace("ValueError: invalid literal for int() with base 10: '1O50'", "NameError: name 'rows' is not defined")
        assertNotEquals(NoProgress.signature("termux_run", run(12, 40, "a")), NoProgress.signature("termux_run", other))
    }

    @Test
    fun `a different failing assert or line of code is a different error, the same line failing again is not`() {
        // Review of 7 December 2026: with line numbers masked, fixing one assert and failing the next looked like no progress.
        fun py(line: Int, code: String) = "Exit code 1 after 80 ms.\n--- errors ---\nTraceback (most recent call last):\n" +
            "  File \"/home/t/test_sum.py\", line $line, in <module>\n    $code\nAssertionError"
        assertNotEquals(NoProgress.signature("termux_run", py(10, "assert total(1, 2) == 3")), NoProgress.signature("termux_run", py(11, "assert total(2, 2) == 4")))
        assertEquals(NoProgress.signature("termux_run", py(10, "assert total(1, 2) == 3")), NoProgress.signature("termux_run", py(12, "assert total(1, 2) == 3")))
        fun node(line: Int, code: String) = "Exit code 1 after 60 ms.\n--- errors ---\n/home/t/check.js:$line\n$code\n        ^\n\nAssertionError [ERR_ASSERTION]: false == true"
        assertNotEquals(NoProgress.signature("termux_run", node(4, "assert(sum([1]) === 1)")), NoProgress.signature("termux_run", node(5, "assert(sum([]) === 0)")))
        val js = { line: Int, code: String -> "The script failed at line $line (`$code`): Error: check failed" }
        assertNotEquals(NoProgress.signature("scripts_run_js", js(3, "check(a)")), NoProgress.signature("scripts_run_js", js(4, "check(b)")))
    }

    @Test
    fun `the app's own notes after an error are not part of it`() {
        val error = "Exit code 127 after 20 ms.\n--- errors ---\nbash: line 1: python: command not found"
        val noted = "$error\n--- note ---\nA program is missing in Termux. Install it once."
        assertEquals(NoProgress.signature("termux_run", error), NoProgress.signature("termux_run", noted))
        assertEquals("bash: line 1: python: command not found", NoProgress.errorLine(noted))
        val files = "$error\n--- files ---\nCopied back: out.txt (made at 10:42)"
        assertEquals(NoProgress.signature("termux_run", error), NoProgress.signature("termux_run", files))
    }

    @Test
    fun `fewer failing tests is a different error - counts in the text are not masked`() {
        val three = NoProgress.signature("termux_run", "Exit code 1 after 900 ms.\n--- output ---\n==== 3 failed, 2 passed in 0.31s ====")
        val two = NoProgress.signature("termux_run", "Exit code 1 after 950 ms.\n--- output ---\n==== 2 failed, 3 passed in 0.29s ====")
        assertNotEquals(three, two)
    }

    @Test
    fun `four of the same error within the last eight failures end it, three, or four spread wider, do not`() {
        val guard = NoProgress()
        val same = "The script failed at line 3: ReferenceError: \"require\" is not defined."
        repeat(3) { assertNull(guard.failed("scripts_run_js", same)) }
        repeat(5) { assertNull(guard.failed("workspace_read", "There is nothing at file$it.txt")) }
        // The first of the three is now outside the last eight failures: one more makes three within the window, not four.
        assertNull(guard.failed("scripts_run_js", same))
        val spread = NoProgress()
        for (i in 0 until 12) {
            val notice = spread.failed("scripts_run_js", if (i % 3 == 0) same else "The script failed at line $i: Error number $i happened")
            assertNull(notice, "at $i: the same error once every three failures is 3 of 8 at most")
        }
        val stuck = NoProgress()
        repeat(3) { stuck.failed("scripts_run_js", same.replace("line 3", "line ${it + 3}")) }
        val notice = assertNotNull(stuck.failed("scripts_run_js", same.replace("line 3", "line 40")))
        assertTrue(notice.startsWith("Stopped because it was making no progress: scripts_run_js failed with the same error 4 times"), notice)
        assertTrue(notice.endsWith(": \"The script failed at line 40: ReferenceError: \"require\" is not defined.\""), notice)
    }

    @Test
    fun `the same error from several calls of one round counts once, so it takes four rounds to end the run`() {
        val guard = NoProgress()
        val same = "There is no shared folder called \"notes\". The owner has not shared any folders."
        guard.startRound()
        repeat(4) { assertNull(guard.failed("folders_make_folder", same), "four parallel calls in one round are one mistake") }
        repeat(2) {
            guard.startRound()
            assertNull(guard.failed("folders_make_folder", same))
        }
        guard.startRound()
        assertNotNull(guard.failed("folders_make_folder", same), "the fourth round with the same error ends it")
    }

    // --- stale rounds ---

    @Test
    fun `a round is stale only when it repeats an earlier one and nothing new came since`() {
        val guard = NoProgress()
        // A wizard: tap Next (same answer each time), read (a new page each time): never stale.
        repeat(40) { page ->
            assertNull(guard.round("", listOf("tap|next|Tapped")))
            assertNull(guard.round("", listOf("read||Page $page")))
        }
        val looping = NoProgress()
        val notices = listOf("A", "B", "C", "A", "C", "B", "A", "C", "B").map { looping.round("Let me check.", listOf("read|$it|same text of $it")) }
        assertEquals(List(8) { null }, notices.take(8))
        assertEquals(NoProgress.STALE_NOTICE, notices.last())
    }

    @Test
    fun `a round that read again what the app had shortened counts as new`() {
        val guard = NoProgress()
        guard.round("", listOf("a"))
        repeat(20) { assertNull(guard.round("", listOf("a"), excused = true)) }
    }

    // --- in a run ---

    @Test
    fun `write, run, same error, edit, run, same error ends the run after the fourth time, and it hands in what it has`() = runBlocking<Unit> {
        world.register(LambdaTool("edit") { ToolOutcome.success("Replaced 1 occurrence in main.js.") })
        world.register(LambdaTool("run") { ToolOutcome.failure("The script failed at line ${(10..99).random()}: ReferenceError: \"require\" is not defined.") })
        var turn = 0
        val client = ScriptedLlmClient { request, _ ->
            when {
                closing(request) -> ScriptStep.Reply("main.js is written but does not run yet: require is not available here.")
                turn % 2 == 0 -> ScriptStep.Calls(listOf(call("e$turn", "test_edit", "text" to "fix line ${turn++}")))
                else -> ScriptStep.Calls(listOf(call("r${turn++}", "test_run")))
            }
        }
        val model = world.serve(client)
        val agent = world.agent(model, setOf(ToolId("test.edit"), ToolId("test.run")))

        val result = world.runner.run(AgentRunRequest(agent, model.id, listOf(ChatMessage.user("Make main.js run."))))

        assertEquals(RunEnd.STUCK, result.end, result.notice)
        assertEquals(8, result.toolCalls, "edit and run four times: the fourth run with the same error ends it")
        val notice = result.notice.orEmpty()
        assertTrue(notice.startsWith("Stopped because it was making no progress: test_run failed with the same error 4 times"), notice)
        assertTrue(result.handedIn, "one closing call hands in what it has")
        assertEquals("main.js is written but does not run yet: require is not available here.", result.text)
    }

    @Test
    fun `four parallel calls refused the same way in one turn do not end the run, the model sees the error and switches tools`() = runBlocking<Unit> {
        // Bench p9, run 7: 4 folders_make_folder calls in one turn, each refused with "no shared folder", ended the run at once.
        world.register(LambdaTool("folder") { ToolOutcome.failure("There is no shared folder called \"notes\". The owner has not shared any folders.") })
        world.register(LambdaTool("workspace") { ToolOutcome.success("Created the workspace folder.") })
        var turn = 0
        val client = ScriptedLlmClient { request, _ ->
            when (turn++) {
                0 -> ScriptStep.Calls((1..4).map { call("f$it", "test_folder", "text" to "category $it") })
                1 -> ScriptStep.Calls((1..4).map { call("w$it", "test_workspace", "text" to "category $it") })
                else -> ScriptStep.Reply("Made 4 category folders in the workspace.")
            }
        }
        val model = world.serve(client)
        val agent = world.agent(model, setOf(ToolId("test.folder"), ToolId("test.workspace")))

        val result = world.runner.run(AgentRunRequest(agent, model.id, listOf(ChatMessage.user("Sort my notes into folders."))))

        assertEquals(RunEnd.COMPLETED, result.end, result.notice)
        assertEquals(8, result.toolCalls)
        assertEquals("Made 4 category folders in the workspace.", result.text)
    }

    @Test
    fun `errors that change from run to run are progress, and the run goes on until the model answers`() = runBlocking<Unit> {
        var runs = 0
        world.register(LambdaTool("edit") { ToolOutcome.success("Replaced 1 occurrence in main.js.") })
        world.register(LambdaTool("run") {
            runs++
            if (runs < 12) ToolOutcome.failure("The script failed at line 3: Error: step $runs of the fix is still missing") else ToolOutcome.success("All 12 checks passed.")
        })
        var turn = 0
        val client = ScriptedLlmClient { request, _ ->
            when {
                request.messages.last().toolResult?.content == "All 12 checks passed." -> ScriptStep.Reply("main.js runs; all 12 checks pass.")
                turn % 2 == 0 -> ScriptStep.Calls(listOf(call("e$turn", "test_edit", "text" to "x${turn++}")))
                else -> ScriptStep.Calls(listOf(call("r${turn++}", "test_run")))
            }
        }
        val model = world.serve(client)
        val agent = world.agent(model, setOf(ToolId("test.edit"), ToolId("test.run")))

        val result = world.runner.run(AgentRunRequest(agent, model.id, listOf(ChatMessage.user("Make main.js run."))))

        assertEquals(RunEnd.COMPLETED, result.end, result.notice)
        assertEquals(24, result.toolCalls, "eleven different errors, then success: no count ends it")
    }

    @Test
    fun `rounds that keep going back over the same reads with nothing new end the run, though no call repeats in a row`() = runBlocking<Unit> {
        world.register(LambdaTool("read", required = listOf("text")) { args -> ToolOutcome.success("The text of ${args["text"]}, unchanged.") })
        val order = listOf("a", "b", "c", "a", "c", "b", "a", "c", "b", "a", "b", "c")
        var turn = 0
        val client = ScriptedLlmClient { request, _ ->
            if (closing(request)) ScriptStep.Reply("Files a, b and c say nothing about the date.")
            else ScriptStep.Calls(listOf(call("t$turn", "test_read", "text" to order[turn++ % order.size])), text = "Let me check the files again.")
        }
        val model = world.serve(client)
        val agent = world.agent(model, setOf(ToolId("test.read")))

        val result = world.runner.run(AgentRunRequest(agent, model.id, listOf(ChatMessage.user("Find the date in the files."))))

        assertEquals(RunEnd.STUCK, result.end, result.notice)
        assertEquals(NoProgress.STALE_NOTICE, result.notice)
        assertEquals(9, result.toolCalls)
        assertTrue(result.handedIn)
    }
}
