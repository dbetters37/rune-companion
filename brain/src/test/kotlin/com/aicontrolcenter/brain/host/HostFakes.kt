package com.aicontrolcenter.brain.host

import com.aicontrolcenter.brain.engine.EngineChannel
import com.aicontrolcenter.brain.engine.EnginePhase
import com.aicontrolcenter.brain.engine.EngineRequest
import com.aicontrolcenter.brain.engine.EngineState
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainSpec
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.PhoneHeat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/*
 * Stand-ins for Android under the engine host's rules: engine processes a test starts, loads, ends
 * and kills by hand; a phone whose memory and exit records a test sets; an engine channel that
 * answers what the fake processes say.
 */

/** One fake engine process. A test drives it: [loadAfterMillis], [die], [exit]. */
internal class FakeProcess(val slot: Int, override val pid: Int, private val onEnded: () -> Unit, private val world: FakeEngines) : EngineProcess {
    var request: EngineRequest? = null
    @Volatile var phase: EnginePhase = EnginePhase.IDLE
    @Volatile var loaded = false
    @Volatile var alive = true
    @Volatile var exitCode: Int? = null
    @Volatile var bindFailed = false
    @Volatile var lastLine: String? = null
    @Volatile var stopRequests = 0
    @Volatile var kills = 0
    @Volatile var releases = 0
    @Volatile var port: Int? = null
    private var ended = false

    override fun start(request: EngineRequest): Boolean {
        if (!alive || !world.takesRequests) return false
        this.request = request
        phase = EnginePhase.RUNNING
        if (request.channel is EngineChannel.Loopback) port = 40_000 + slot
        world.onStart(this)
        return true
    }

    override fun state(): EngineState? = if (!alive) null else EngineState(
        phase = phase, exitCode = exitCode, loaded = loaded, port = port, bindFailed = bindFailed, threads = request?.threads,
        safeMode = request?.safeMode ?: false, residentBytes = if (loaded) world.residentBytes else 64L shl 20,
        privateBytes = 1L shl 30, filePagesBytes = 2L shl 30, swappedBytes = 0, systemInfo = "CPU : TEST = 1", processorCode = "test_1",
        lastLine = lastLine,
    )

    override fun requestStop() {
        stopRequests++
        if (world.obeysStop) die()
    }

    override fun kill() {
        kills++
        die()
        release()
    }

    override fun release() {
        releases++
        alive = false
        end()
    }

    /** The model is loaded: the health check answers "ready" from now on. */
    fun finishLoading() {
        loaded = true
    }

    /** The process is gone, as when the phone ends it. */
    fun die() {
        alive = false
        end()
    }

    /** The engine returned by itself with [code]; its process is still there to say so. */
    fun exit(code: Int, line: String? = null, bindFailed: Boolean = false) {
        phase = EnginePhase.EXITED
        exitCode = code
        lastLine = line
        this.bindFailed = bindFailed
    }

    private fun end() {
        val first = synchronized(this) { if (ended) false else true.also { ended = true } }
        if (first) onEnded()
    }
}

/** The fake launcher and the fake channel in one: the channel answers what the processes say. */
internal class FakeEngines : EngineLauncher, EngineClient {
    val processes = CopyOnWriteArrayList<FakeProcess>()

    /** Null: Android refuses to start a process. */
    @Volatile var launchRefused = false

    /** While set, a launch waits for it (Android is slow). */
    @Volatile var holdLaunch: CompletableDeferred<Unit>? = null
    @Volatile var takesRequests = true
    @Volatile var obeysStop = true

    /** What a start does by itself; default: the model is loaded at once. */
    @Volatile var onStart: (FakeProcess) -> Unit = { it.finishLoading() }

    /** The socket file cannot be reached although the engine runs. */
    @Volatile var socketReachable = true
    @Volatile var residentBytes: Long = 3L shl 30

    /** What a chat request is answered with; throws to break the channel. */
    @Volatile var reply: suspend (FakeProcess, String) -> EngineReply = { _, body ->
        if ("\"tools\"" in body) {
            EngineReply(status = 200, toolCalls = listOf(BrainProbeRunner.TOOL_NAME to "{}"), promptTokens = 180, promptMillis = 3_000.0, writtenTokens = 20, writtenMillis = 2_000.0, finishReason = "tool_calls")
        } else {
            EngineReply(status = 200, text = "It is about a lighthouse.", promptTokens = 240, promptMillis = 4_000.0, writtenTokens = 12, writtenMillis = 1_000.0, finishReason = "stop")
        }
    }
    val chats = CopyOnWriteArrayList<String>()
    private var nextPid = 1_000

    val live: List<FakeProcess> get() = processes.filter { it.alive }

    /** The newest process of [slot]. */
    fun of(slot: Int): FakeProcess = processes.last { it.slot == slot }

    override suspend fun launch(slot: Int, onEnded: () -> Unit): EngineProcess? {
        holdLaunch?.await()
        if (launchRefused) return null
        return FakeProcess(slot, nextPid++, onEnded, this).also { processes += it }
    }

    private fun processAt(endpoint: BrainEndpoint): FakeProcess? = live.firstOrNull { process ->
        when (val channel = process.request?.channel) {
            is EngineChannel.SocketFile -> endpoint is BrainEndpoint.UnixSocket && endpoint.path == channel.path && socketReachable
            is EngineChannel.Loopback -> endpoint is BrainEndpoint.Loopback && endpoint.port == process.port && endpoint.apiKey == channel.apiKey
            null -> false
        }
    }

    /** While set, every health check answers this (a slow channel, the app's own refusal of plain http). */
    @Volatile var healthNow: EngineHealth? = null

    override fun problem(endpoint: BrainEndpoint): String? = healthNow?.let { "fake: $it" }

    override suspend fun health(endpoint: BrainEndpoint): EngineHealth {
        healthNow?.let { return it }
        val process = processAt(endpoint) ?: return EngineHealth.UNREACHABLE
        return when {
            process.phase != EnginePhase.RUNNING -> EngineHealth.UNREACHABLE
            process.loaded -> EngineHealth.READY
            else -> EngineHealth.LOADING
        }
    }

    override suspend fun chat(endpoint: BrainEndpoint, bodyJson: String, timeoutMillis: Long): EngineReply {
        chats += bodyJson
        val process = processAt(endpoint) ?: throw IOException("connection refused")
        delay(1_000)
        if (!process.alive) throw IOException("unexpected end of stream")
        return reply(process, bodyJson)
    }
}

/** A phone a test sets up. */
internal class FakePhone : PhoneState {
    @Volatile var ready: BrainReadiness = BrainReadiness.Ready
    val files = HashMap<String, Long>()
    @Volatile var reading: MemoryReading? = MemoryReading(availableBytes = 12L shl 30, totalBytes = 16L shl 30, thresholdBytes = 512L shl 20)
    @Volatile var heatNow: PhoneHeat = PhoneHeat.NORMAL
    @Volatile var coreCount = 8
    @Volatile var frequencies: List<Long?> = listOf(4_320_000, 4_320_000, 3_530_000, 3_530_000, 3_530_000, 3_530_000, 3_530_000, 3_530_000)
    val exits = HashMap<Int, ExitRecord>()
    @Volatile var socketFolder = "/data/user/0/app/no_backup/brain/run"
    val logs = HashMap<Int, List<String>>()

    override fun readiness(): BrainReadiness = ready

    override fun fileSize(path: String): Long? = files[path]

    override fun memory(): MemoryReading? = reading

    override fun heat(): PhoneHeat = heatNow

    override fun coreMaxFrequencies(): List<Long?> = frequencies

    override fun cores(): Int = coreCount

    override fun exitRecord(pid: Int): ExitRecord? = exits[pid]

    override fun socketPath(slot: Int): String = "$socketFolder/brain$slot.sock"

    override fun logPath(slot: Int): String = "/data/user/0/app/no_backup/brain/logs/brain$slot.log"

    override fun logTail(slot: Int, lines: Int): List<String> = logs[slot].orEmpty().takeLast(lines)

    /** Puts a model file on the phone and returns its spec. */
    fun model(id: String, bytes: Long = 2L shl 30, window: Int = 16_384): BrainSpec {
        val path = "/data/user/0/app/no_backup/brain/models/$id.gguf"
        files[path] = bytes
        return BrainSpec(LocalModelId(id), path, contextWindow = window, answerCap = 2_048)
    }
}
