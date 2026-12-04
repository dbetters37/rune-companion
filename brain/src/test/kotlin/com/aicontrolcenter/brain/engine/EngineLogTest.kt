package com.aicontrolcenter.brain.engine

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What of the server's log is written down, and the small file it is written to. */
class EngineLogTest {
    @get:Rule val folder = TemporaryFolder()

    /** A whole log of the host build at the pinned commit with the engine's arguments (the model's path shortened). */
    private val realLog = """
        0.00.001.346 I srv  llama_server: initializing ...
        0.00.004.891 I cmn  common_param: common_params_print_info: verbosity = 3 (adjust with the `-lv N` CLI arg)
        0.00.008.984 I srv  init_listene: The UI is disabled
        0.00.014.348 I srv    load_model: loading model '/data/models/stories260K.gguf'
        0.00.025.176 W load: bad special token: 'tokenizer.ggml.seperator_token_id' = 4294967295, using default id -1
        0.00.030.998 I cmn          init: llama threadpool init, n_threads = 2
        0.00.152.359 I srv    load_model: initializing, n_slots = 1, n_ctx_slot = 2048, kv_unified = 'false'
        0.00.163.268 I srv  server_run_i: model loaded
        0.00.163.333 I srv  server_on_li: listening on unix:///data/user/0/app/no_backup/brain/run/brain0.sock
        0.00.650.576 I slot       select: id  0 | task -1 | selected slot by LRU, n_tokens = 0, t_last = -1
        0.00.650.681 I slot launch_slot_: id  0 | task 0 | processing task, is_child = 0
        0.00.816.281 I slot print_timing: id  0 | task 0 | prompt eval time =     149.15 ms /    61 tokens (    2.45 ms per token,   408.97 tokens per second)
        0.00.816.317 I slot print_timing: id  0 | task 0 |        eval time =      16.35 ms /    30 tokens (    0.56 ms per token,  1774.03 tokens per second)
        0.00.816.324 I slot print_timing: id  0 | task 0 |       total time =     165.50 ms /    91 tokens
        0.00.816.329 I slot print_timing: id  0 | task 0 |    graphs reused =         29
        0.00.816.334 I slot print_timing: id  0 | task 0 |   graph reallocs =          0    /     0        (same size) / (changed size)
        0.00.816.354 I slot      release: id  0 | task 0 | stop processing: n_tokens = 90, truncated = 0
        0.00.817.270 I srv    operator(): operator(): cleaning up before exit...
    """.trimIndent().lines()

    @Test
    fun anOrdinaryLogPassesWholeExceptWhereItListens() {
        val filter = EngineLogFilter()
        val written = realLog.map(filter::filter)
        assertTrue(filter.strict)
        realLog.zip(written).forEach { (raw, kept) ->
            if ("listening on" in raw) {
                assertEquals("0.00.163.333 I srv  server_on_li: listening", kept, "where it listens is the app's business")
            } else {
                assertEquals(raw, kept, "a line of numbers and fixed words is kept")
            }
        }
    }

    @Test
    fun afterTheModelIsLoadedALineThatCarriesTextIsWithheld() {
        val filter = EngineLogFilter()
        realLog.take(8).forEach { filter.filter(it) }
        assertTrue(filter.strict)
        val secret = "ZEBRAPINEAPPLE"
        val dangerous = listOf(
            // common/chat.cpp: an answer it could not parse.
            "1.00.000.001 W cmn  common_chat_p: unparsed output: I think $secret is the answer",
            // server.cpp: an error that quotes the request.
            "1.00.000.002 E srv  operator(): got exception: {\"messages\":[{\"content\":\"$secret\"}]}",
            // server-context.cpp: the old and the new prompt when the cache did not fit.
            "1.00.000.003 W slot update_slots: id  0 | task 4 | old: ... $secret ... new: ...",
            // a line of a library without the usual head.
            "grammar: root ::= \"$secret\"",
            "$secret",
        )
        dangerous.forEach { line ->
            val kept = filter.filter(line)
            assertFalse(secret in kept, "withheld: $line -> $kept")
            assertTrue("text withheld" in kept, kept)
        }
        assertEquals("1.00.000.002 E srv  operator(): (text withheld, ${"got exception: {\"messages\":[{\"content\":\"$secret\"}]}".length} characters)", filter.filter(dangerous[1]))
    }

    @Test
    fun untilTheModelIsLoadedTheLinesThatExplainAFailedStartAreKept() {
        val filter = EngineLogFilter()
        val failed = "0.00.020.000 E llama_model_load: error loading model: tensor 'blk.0.attn_q.weight' data is not within the file bounds"
        assertEquals(failed, filter.filter(failed))
        assertFalse(filter.strict)
        // Control characters are blanked and a line is never longer than the limit.
        assertEquals("a b", filter.filter("a\u0007b"))
        assertEquals(EngineLogFilter.MAX_LINE, filter.filter("x".repeat(5_000)).length)
    }

    @Test
    fun everyLineListedAsSafeIsReallyKept() {
        val filter = EngineLogFilter()
        filter.filter("0.00.163.268 I srv  server_run_i: model loaded")
        EngineLogFilter.SAFE_AFTER_LOAD.forEach { message ->
            val line = "1.00.000.000 I srv  update_slots: " + message.replace("N", "12")
            assertEquals(line, filter.filter(line), message)
        }
    }

    @Test
    fun theWatchLearnsLoadingABindFailureAndTheLastTrouble() {
        val watch = EngineLogWatch()
        val filter = EngineLogFilter()
        fun see(line: String) = watch.observe(line, filter.filter(line))
        see(realLog[0])
        assertFalse(watch.loaded)
        see("0.00.020.000 E srv  init_listene: couldn't bind HTTP server socket, hostname: /x/brain0.sock, port: 8080")
        assertTrue(watch.bindFailed)
        assertEquals("0.00.020.000 E srv  init_listene: couldn't bind HTTP server socket, hostname: /x/brain0.sock, port: 8080", watch.lastTrouble)
        see("0.00.163.268 I srv  server_run_i: model loaded")
        assertTrue(watch.loaded)
        see("1.00.000.001 W cmn  common_chat_p: unparsed output: SECRET")
        assertFalse("SECRET" in watch.lastTrouble.orEmpty(), "the watch sees only what the filter let through")
    }

    @Test
    fun theLogFileTurnsOverAtItsSizeAndOnlyTheAppCanReadIt() {
        val path = File(folder.root, "logs/brain0.log")
        val log = RotatingLog(path, maxBytes = 100)
        repeat(12) { log.append("line %02d of the engine".format(it)) }
        assertTrue(path.length() <= 100, "${path.length()}")
        assertTrue(File(path.path + ".1").isFile)
        assertEquals((8..11).map { "line %02d of the engine".format(it) }, RotatingLog.tail(path.path, 4))
        val longer = RotatingLog.tail(path.path, 6)
        assertEquals("line 11 of the engine", longer.last())
        assertEquals(6, longer.size, "the tail reaches into the file before")
        val permissions = Files.getPosixFilePermissions(path.toPath())
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), permissions)
        assertEquals(emptyList(), RotatingLog.tail(File(folder.root, "none.log").path, 5))
        assertEquals(emptyList(), RotatingLog.tail(path.path, 0))
    }

    @Test
    fun aLogThatCannotBeWrittenDoesNotStopTheEngine() {
        val blocked = folder.newFile("not-a-folder")
        RotatingLog(File(blocked, "brain0.log")).append("nothing happens")
        assertNull(blocked.listFiles())
    }
}
