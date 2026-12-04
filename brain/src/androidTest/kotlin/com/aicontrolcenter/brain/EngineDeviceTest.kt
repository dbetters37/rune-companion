package com.aicontrolcenter.brain

import android.app.ActivityManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aicontrolcenter.brain.host.AndroidBrainSockets
import com.aicontrolcenter.brain.host.AndroidLocalBrainHost
import com.aicontrolcenter.brain.host.AndroidPhoneState
import com.aicontrolcenter.core.localbrain.BrainChannel
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainLease
import com.aicontrolcenter.core.localbrain.BrainNotice
import com.aicontrolcenter.core.localbrain.BrainPhase
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainSpec
import com.aicontrolcenter.core.localbrain.BrainStop
import com.aicontrolcenter.core.localbrain.LocalBrainHost
import com.aicontrolcenter.core.localbrain.LocalModelId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The engine for real: the model server library in the module's own engine processes (":brain0",
 * ":brain1"), with a tiny story model (assets/stories260K.gguf, 1.2 MB). Runs on the x86_64
 * emulator with the debug libraries; the phone's arm64 libraries cannot run here.
 *
 * What is proved: a start answers its health check; a streamed answer arrives through the socket
 * file; closing a call in the middle frees the engine at once; killing the engine's process in the
 * middle of an answer breaks the reply, the lease learns why, and the next call starts a new engine;
 * two models hold a slot each; the loopback channel with its key; the safe mode's baseline code;
 * "Test this model" on a real engine; no file of the engine is open to other apps, and no TCP port
 * listens while the socket file is used.
 */
@RunWith(AndroidJUnit4::class)
class EngineDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val brainFolder = File(context.noBackupFilesDir, "brain")
    private lateinit var model: File
    private val hosts = mutableListOf<LocalBrainHost>()

    @Before
    fun setUp() {
        awaitNoEngineProcess()
        brainFolder.deleteRecursively()
        val models = File(brainFolder, "models").apply { mkdirs() }
        model = File(models, "stories260K.gguf")
        InstrumentationRegistry.getInstrumentation().context.assets.open("stories260K.gguf").use { input ->
            model.outputStream().use { input.copyTo(it) }
        }
    }

    @After
    fun tearDown() {
        runBlocking { hosts.forEach { it.stopAll() } }
        awaitNoEngineProcess()
    }

    private fun spec(id: String = "tiny-a", window: Int = 2_048) =
        BrainSpec(LocalModelId(id), model.path, contextWindow = window, answerCap = 1_024, threads = 2, thinkingBudget = null)

    private fun newHost(phone: AndroidPhoneState? = null): LocalBrainHost {
        val sockets = AndroidBrainSockets()
        val host = if (phone == null) AndroidLocalBrainHost.create(context, sockets) else AndroidLocalBrainHost.create(context, sockets, phone)
        hosts += host
        return host
    }

    private fun client(endpoint: BrainEndpoint): OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .retryOnConnectionFailure(false)
        .socketFactory(AndroidBrainSockets().socketFactory(endpoint))
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    private fun chatRequest(endpoint: BrainEndpoint, body: String, withKey: Boolean = true): Request =
        Request.Builder().url(endpoint.baseUrl + "/chat/completions")
            .post(body.toRequestBody("application/json".toMediaType()))
            .apply { if (withKey) endpoint.apiKey?.let { header("Authorization", "Bearer $it") } }
            .build()

    private fun chatBody(prompt: String, maxTokens: Int, stream: Boolean, endless: Boolean = false): String =
        """{"model":"tiny","stream":$stream,"max_tokens":$maxTokens,"ignore_eos":$endless,""" +
            """"messages":[{"role":"user","content":"$prompt"}]}"""

    /** Reads a streamed answer's lines until [stopAfter] data lines or its end; returns the data lines. */
    private fun readStream(response: Response, stopAfter: Int = Int.MAX_VALUE): List<String> {
        val lines = mutableListOf<String>()
        val source = response.body.source()
        while (lines.size < stopAfter) {
            val line = source.readUtf8Line() ?: break
            if (line.startsWith("data:")) lines += line.removePrefix("data:").trim()
        }
        return lines
    }

    @Test
    fun aModelStartsAndStreamsItsAnswerThroughTheSocketFile() {
        runBlocking {
            val host = newHost()
            assertEquals(BrainReadiness.Ready, host.readiness())
            val lease = host.acquire(spec())
            try {
                val endpoint = lease.endpoint
                assertTrue(endpoint is BrainEndpoint.UnixSocket, "the main channel is the socket file: $endpoint")
                assertTrue(endpoint.path.startsWith(File(brainFolder, "run").path), endpoint.path)
                assertEquals(BrainPhase.BUSY, host.slots.value.single().phase)

                val http = client(endpoint)
                val health = http.newCall(Request.Builder().url(endpoint.baseUrl.removeSuffix("/v1") + "/health").build()).execute()
                assertEquals(200, health.use { it.code })

                val lines = http.newCall(chatRequest(endpoint, chatBody("Once upon a time ZEBRAPINEAPPLE", 48, stream = true))).execute()
                    .use { response ->
                        assertEquals(200, response.code)
                        readStream(response)
                    }
                assertEquals("[DONE]", lines.last(), "a whole streamed answer ends with [DONE]")
                assertTrue(lines.size > 3, "the answer came in pieces: ${lines.size}")

                // Nothing an engine is asked reaches its log.
                val log = File(brainFolder, "logs/brain0.log").readText()
                assertTrue("model loaded" in log, log.takeLast(2_000))
                assertFalse("ZEBRAPINEAPPLE" in log, "the prompt must not be in the log")
                assertFalse("--api-key" in log.substringAfter("server arguments:").substringBefore('\n'), "no key on a socket file")
            } finally {
                lease.close()
            }
            assertEquals(BrainPhase.READY, host.slots.value.single().phase)
            assertNoFileOpenToOthers()
            assertEquals(emptyList(), listeningPortsOfThisApp(), "no TCP port listens while the socket file is used")
        }
    }

    @Test
    fun closingACallInTheMiddleFreesTheEngineAtOnce() {
        runBlocking {
            val host = newHost()
            val lease = host.acquire(spec())
            try {
                val http = client(lease.endpoint)
                val call = http.newCall(chatRequest(lease.endpoint, chatBody("Once upon a time", 1_000, stream = true, endless = true)))
                val response = call.execute()
                val first = readStream(response, stopAfter = 5)
                assertEquals(5, first.size)
                response.close()
                call.cancel()

                // The next call is answered whole, and the engine's log shows the first one ended early.
                val next = http.newCall(chatRequest(lease.endpoint, chatBody("The cat", 8, stream = false))).execute()
                assertEquals(200, next.use { it.code })
                // The log is written from the engine's output as it comes, not in step with the reply: wait for the line.
                fun stopsInLog() = Regex("""stop processing: n_tokens = (\d+)""").findAll(File(brainFolder, "logs/brain0.log").readText())
                    .map { it.groupValues[1].toInt() }.toList()
                var stops = stopsInLog()
                val until = System.nanoTime() + 10_000_000_000L
                while (stops.size < 2 && System.nanoTime() < until) {
                    Thread.sleep(100)
                    stops = stopsInLog()
                }
                assertTrue(stops.size >= 2, "both calls ended: $stops")
                assertTrue(stops[stops.size - 2] < 900, "the cancelled answer stopped early instead of writing 1,000 tokens: $stops")
            } finally {
                lease.close()
            }
        }
    }

    @Test
    fun anEngineKilledInTheMiddleOfAnAnswerBreaksTheReplyAndTheNextCallWorks() {
        runBlocking {
            val host = newHost()
            val lease = host.acquire(spec())
            var pid = -1
            try {
                val http = client(lease.endpoint)
                val response = http.newCall(chatRequest(lease.endpoint, chatBody("Once upon a time", 1_000, stream = true, endless = true))).execute()
                response.use {
                    assertEquals(3, readStream(it, stopAfter = 3).size)
                    pid = enginePid(0) ?: fail("no engine process for slot 0")
                    Process.killProcess(pid)
                    val rest = try {
                        readStream(it)
                    } catch (e: IOException) {
                        listOf("broken: ${e.javaClass.simpleName}")
                    }
                    assertNotEquals("[DONE]", rest.lastOrNull(), "a killed engine's answer must not look whole: $rest")
                }
                val stopped = withTimeout(15_000) { lease.stopped.first { it != null } }!!
                assertNotEquals(BrainStop.ASKED, stopped.why, "the host did not ask for this end: $stopped")
                assertEquals(BrainPhase.STOPPED, host.slots.value.single().phase)
            } finally {
                lease.close()
            }

            val again = host.acquire(spec())
            try {
                assertNotEquals(pid, enginePid(0), "a new engine process")
                val reply = client(again.endpoint).newCall(chatRequest(again.endpoint, chatBody("The dog", 8, stream = false))).execute()
                assertEquals(200, reply.use { it.code })
            } finally {
                again.close()
            }
        }
    }

    @Test
    fun twoModelsHoldASlotEach() {
        runBlocking {
            val host = newHost()
            host.acquire(spec("tiny-a")).use { assertEquals(0, slotOf(host, "tiny-a")) }
            host.acquire(spec("tiny-b")).use { assertEquals(1, slotOf(host, "tiny-b")) }
            val states = host.slots.value
            assertEquals(2, states.size)
            assertTrue(states.all { it.phase == BrainPhase.READY }, "$states")
            assertNotNull(enginePid(0))
            assertNotNull(enginePid(1))
            // A model already loaded is lent again without a new start.
            val before = enginePid(0)
            host.acquire(spec("tiny-a")).use { assertEquals(before, enginePid(0)) }

            host.stop(LocalModelId("tiny-b"))
            val b = host.slots.value.single { it.modelId.value == "tiny-b" }
            assertEquals(BrainPhase.STOPPED, b.phase)
            assertEquals(BrainStop.ASKED, b.stopped?.why)
            awaitGone(1)
        }
    }

    @Test
    fun whereTheSocketFileCannotBeUsedTheEngineAnswersOnLoopbackWithAKey() {
        runBlocking {
            // A folder whose socket path is longer than the system takes.
            val deep = File(brainFolder, "run/" + "x".repeat(60) + "/" + "y".repeat(40)).apply { mkdirs() }
            val host = newHost(AndroidPhoneState(context, socketFolder = deep))
            val lease = host.acquire(spec())
            try {
                val endpoint = lease.endpoint
                assertTrue(endpoint is BrainEndpoint.Loopback, "$endpoint")
                assertTrue(BrainNotice.LOOPBACK_CHANNEL in host.notices.value)
                val http = client(endpoint)
                val refused = http.newCall(chatRequest(endpoint, chatBody("Hello", 4, stream = false), withKey = false)).execute()
                assertEquals(401, refused.use { it.code }, "without the key the engine refuses")
                val answered = http.newCall(chatRequest(endpoint, chatBody("Hello", 4, stream = false))).execute()
                assertEquals(200, answered.use { it.code })
                val ports = listeningPortsOfThisApp()
                assertEquals(listOf("127.0.0.1:${endpoint.port}"), ports, "one listener, on loopback only")
                assertFalse(endpoint.apiKey in File(brainFolder, "logs/brain0.log").readText(), "the key is never logged")
            } finally {
                lease.close()
            }
        }
    }

    @Test
    fun aModelInSafeModeRunsTheBaselineProcessorCode() {
        runBlocking {
            val stamp = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
            File(brainFolder, "state").mkdirs()
            File(brainFolder, "state/safe-mode").writeText("$stamp\ntiny-safe")
            val host = newHost()
            val result = host.probe(spec("tiny-safe"))
            assertTrue(result.loaded, result.report())
            assertTrue(result.safeMode, result.report())
            assertTrue(host.slots.value.single().safeMode)
            assertEquals("code: x64", result.processorFeatures?.substringBefore(" |"), result.report())
        }
    }

    @Test
    fun theModelTestReportsARealEngine() {
        runBlocking {
            val host = newHost()
            val result = host.probe(spec())
            val report = result.report(modelTitle = "Tiny story model")
            assertTrue(result.loaded, report)
            assertTrue(result.answered, report)
            assertEquals(BrainChannel.SOCKET_FILE, result.channel, report)
            assertEquals(2, result.threads, report)
            assertNotNull(result.processMemoryBytes, report)
            assertNotNull(result.freeMemoryBytes, report)
            assertNotNull(result.reading, report)
            assertNotNull(result.writing, report)
            assertTrue(result.processorFeatures?.startsWith("code: ") == true, report)
            assertFalse(result.safeMode, report)
            assertTrue(result.engineLog.isNotEmpty(), report)
            // Neither the test's question nor its answer is in what is reported.
            assertFalse(result.engineLog.any { "lighthouse" in it || "clock_now" in it }, report)
            // The tiny model is a story writer: whether it makes a tool call is reported, not required.
            assertTrue(result.verdict.isNotBlank())
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply { putString("report", report) })
        }
    }

    // --- helpers ---

    private fun slotOf(host: LocalBrainHost, id: String): Int = host.slots.value.single { it.modelId.value == id }.slot

    private fun enginePid(slot: Int): Int? {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return manager.runningAppProcesses.orEmpty().firstOrNull { it.processName.endsWith(":brain$slot") }?.pid
    }

    private fun awaitGone(slot: Int) {
        val until = System.currentTimeMillis() + 15_000
        while (enginePid(slot) != null && System.currentTimeMillis() < until) Thread.sleep(100)
        assertEquals(null, enginePid(slot), "the engine process of slot $slot ended")
    }

    private fun awaitNoEngineProcess() {
        awaitGone(0)
        awaitGone(1)
    }

    /** Every file and folder the engine wrote, readable, writable and enterable by this app alone. */
    private fun assertNoFileOpenToOthers() {
        val open = brainFolder.walkTopDown().filter { it != File(brainFolder, "models") && it.parentFile?.name != "models" }
            .filter { Os.stat(it.path).st_mode and "077".toInt(8) != 0 }
            .map { "${it.relativeTo(brainFolder)} ${Integer.toOctalString(Os.stat(it.path).st_mode and "777".toInt(8))}" }
            .toList()
        assertEquals(emptyList(), open, "files of the engine open to other apps")
        assertTrue(File(brainFolder, "run/brain0.sock").exists(), "the socket file is where it was looked for")
    }

    /** The TCP ports this app's processes listen on, as "address:port", read by the shell from the system's tables. */
    private fun listeningPortsOfThisApp(): List<String> {
        val uid = Process.myUid()
        return listOf("/proc/net/tcp", "/proc/net/tcp6").flatMap { table ->
            shell("cat $table").lines().drop(1).mapNotNull { line ->
                val columns = line.trim().split(Regex("\\s+"))
                if (columns.size < 8 || columns[3] != "0A" || columns[7].toIntOrNull() != uid) return@mapNotNull null
                address(columns[1])
            }
        }
    }

    private fun address(hex: String): String {
        val (ip, port) = hex.split(':')
        val shown = if (ip.length == 8) {
            ip.chunked(2).reversed().joinToString(".") { it.toInt(16).toString() }
        } else {
            "ipv6:$ip"
        }
        return "$shown:${port.toInt(16)}"
    }

    private fun shell(command: String): String {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
    }
}

private inline fun <T> BrainLease.use(block: (BrainLease) -> T): T = try {
    block(this)
} finally {
    close()
}
