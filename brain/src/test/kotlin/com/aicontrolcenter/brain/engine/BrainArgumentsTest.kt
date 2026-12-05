package com.aicontrolcenter.brain.engine

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The server's arguments and what crosses the process line, as the engine process builds and reads them. */
class BrainArgumentsTest {
    private val key = "k".repeat(43)

    private fun request(channel: EngineChannel = EngineChannel.SocketFile("/data/user/0/app/no_backup/brain/run/brain0.sock"), thinking: Int? = 512) =
        EngineRequest(
            slot = 0, modelId = "qwen-4b", modelPath = "/data/models/qwen.gguf", contextWindow = 16_384, answerCap = 4_096,
            threads = 6, thinkingBudget = thinking, channel = channel, safeMode = false, logPath = "/data/logs/brain0.log",
        )

    private fun List<String>.valueOf(flag: String): String? = indexOf(flag).takeIf { it >= 0 }?.let { getOrNull(it + 1) }

    @Test
    fun theServerIsToldOneModelOneRequestAndTheSpecsNumbers() {
        val arguments = BrainArguments.build(request())
        assertEquals("/data/models/qwen.gguf", arguments.valueOf("--model"))
        assertEquals("qwen-4b", arguments.valueOf("--alias"))
        assertEquals("16384", arguments.valueOf("--ctx-size"))
        assertEquals("4096", arguments.valueOf("--n-predict"))
        assertEquals("1", arguments.valueOf("--parallel"))
        assertEquals("6", arguments.valueOf("--threads"))
        assertEquals("256", arguments.valueOf("--cache-ram"))
        assertEquals("4", arguments.valueOf("--ctx-checkpoints"))
        assertEquals("512", arguments.valueOf("--reasoning-budget"))
        assertNull(BrainArguments.build(request(thinking = null)).valueOf("--reasoning-budget"), "no budget: the engine's default")
        assertEquals("0", BrainArguments.build(request(thinking = 0)).valueOf("--reasoning-budget"))
    }

    @Test
    fun earlierThinkingIsNotSentAgainAndTheSettingsAreUsedAsGiven() {
        val arguments = BrainArguments.build(request())
        // The server keeps earlier thinking in the conversation by default for templates that can hold it.
        assertTrue("--no-reasoning-preserve" in arguments)
        assertFalse("--reasoning-preserve" in arguments)
        assertEquals("off", arguments.valueOf("--fit"))
        // The model file is mapped and a large table inside it stays on storage: the server's defaults.
        listOf("--mlock", "--no-mmap", "--lazy-mode", "--load-mode").forEach { assertFalse(it in arguments, "$it stays at the default") }
    }

    @Test
    fun nothingThatShowsRequestsOrAnswersIsSwitchedOn() {
        val arguments = BrainArguments.build(request())
        // Measured on the host build at the pinned commit: with these, /slots and /metrics answer 501, "/" 404,
        // POST /props 501, and no prompt or answer reaches the log.
        listOf("--no-webui", "--no-slots", "--offline").forEach { assertTrue(it in arguments, it) }
        assertEquals("localhost", arguments.valueOf("--cors-origins"))
        assertEquals("3", arguments.valueOf("--log-verbosity"), "the info level: the levels above print prompts")
        assertEquals("off", arguments.valueOf("--log-colors"))
        listOf("--metrics", "--props", "--slots", "--verbose", "-v", "--log-file", "--webui", "--ui", "--verbose-prompt").forEach {
            assertFalse(it in arguments, "$it must stay off")
        }
    }

    @Test
    fun aSocketFileIsTheOnlyListenerAndNeedsNoKey() {
        val arguments = BrainArguments.build(request())
        assertEquals("/data/user/0/app/no_backup/brain/run/brain0.sock", arguments.valueOf("--host"))
        assertFalse("--port" in arguments)
        assertFalse("--api-key" in arguments)
        assertFailsWith<IllegalArgumentException> { BrainArguments.build(request(EngineChannel.SocketFile("/data/run/brain0"))) }
    }

    @Test
    fun theLoopbackFallbackListensOn127001WithItsKeyWhichNoLogShows() {
        val arguments = BrainArguments.build(request(EngineChannel.Loopback(key)), port = 41_234)
        assertEquals("127.0.0.1", arguments.valueOf("--host"))
        assertEquals("41234", arguments.valueOf("--port"))
        assertEquals(key, arguments.valueOf("--api-key"))
        val logged = BrainArguments.forLog(arguments)
        assertFalse(key in logged)
        assertTrue("--api-key (withheld)" in logged)
        assertFailsWith<IllegalArgumentException> { BrainArguments.build(request(EngineChannel.Loopback(key)), port = null) }
        assertFailsWith<IllegalArgumentException>("a key shorter than 256 bits") { EngineChannel.Loopback("short") }
        assertFalse(key in EngineChannel.Loopback(key).toString())
    }

    @Test
    fun aRequestCrossesTheProcessLineWhole() {
        val socket = request()
        assertEquals(socket, EngineRequest.of(socket.toMap()))
        val loopback = request(EngineChannel.Loopback(key), thinking = null).copy(slot = 1, safeMode = true)
        assertEquals(loopback, EngineRequest.of(loopback.toMap()))
        assertNull(EngineRequest.of(socket.toMap() - "modelPath"), "an incomplete request is no request")
        assertNull(EngineRequest.of(socket.toMap() - "socket"), "a request without a channel is no request")
        assertNull(EngineRequest.of(socket.toMap() + ("window" to "lots")))
        assertNull(EngineRequest.of(socket.toMap() + ("window" to "0")), "a window that is not positive is refused")
    }

    @Test
    fun anEnginesStateCrossesTheProcessLineAndUnreadableValuesAreLeftOut() {
        val state = EngineState(
            phase = EnginePhase.RUNNING, exitCode = null, loaded = true, port = 40_001, bindFailed = false,
            systemInfo = "CPU : NEON = 1 | DOTPROD = 1", processorCode = "android_armv8.6_1", threads = 6, safeMode = false,
            residentBytes = 5L shl 30, privateBytes = 3L shl 30, filePagesBytes = 2L shl 30, swappedBytes = 0, lastLine = "W something",
        )
        assertEquals(state, EngineState.of(state.toMap()))
        assertEquals(EngineState(), EngineState.of(emptyMap()))
        val odd = EngineState.of(mapOf("phase" to "DANCING", "port" to "70000", "resident" to "much", "exitCode" to "x"))
        assertEquals(EnginePhase.IDLE, odd.phase)
        assertNull(odd.port)
        assertNull(odd.residentBytes)
        assertNull(odd.exitCode)
    }

    @Test
    fun aProcessesMemoryIsReadFromItsStatusFile() {
        val status = """
            Name:	brain0
            VmPeak:	 9000000 kB
            VmRSS:	 5931234 kB
            RssAnon:	 3300000 kB
            RssFile:	 2631234 kB
            RssShmem:	       0 kB
            VmSwap:	      12 kB
        """.trimIndent().lines()
        val memory = ProcessMemory.parse(status)!!
        assertEquals(5_931_234L * 1024, memory.residentBytes)
        assertEquals(3_300_000L * 1024, memory.privateBytes)
        assertEquals(2_631_234L * 1024, memory.filePagesBytes)
        assertEquals(12L * 1024, memory.swappedBytes)
        assertNull(ProcessMemory.parse(listOf("Name: x")), "without the resident size there is nothing to say")
        assertNull(ProcessMemory.parse(listOf("VmRSS: 10 kB")).let { it?.privateBytes })
    }
}
