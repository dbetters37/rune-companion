package com.aicontrolcenter.brain.host

import com.aicontrolcenter.brain.engine.EngineRequest
import com.aicontrolcenter.brain.engine.EngineState
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.PhoneHeat

/*
 * What the engine host ([BrainHostCore]) needs from Android, as small ports: starting and ending
 * engine processes, reading the phone's memory and heat, and asking an engine over its channel.
 * The host's rules (one answer at a time, which model gives way, when to fall back) are tested on
 * the JVM against fakes of these; the Android side of each is in this package too.
 */

/** One engine process the app holds. Every call is safe on any thread and never throws. */
internal interface EngineProcess {
    /** The process's id, or null when it could not be read. */
    val pid: Int?

    /** Starts the engine in it. False when the process did not take the request. */
    fun start(request: EngineRequest): Boolean

    /** What the engine says about itself, or null when its process does not answer (any more). */
    fun state(): EngineState?

    /** Asks the engine to stop; its process ends itself moments later. */
    fun requestStop()

    /** Ends the process now, whatever it is doing, and lets go of it. */
    fun kill()

    /** Lets go of the process; it ends itself. Safe to call twice. */
    fun release()
}

/** Starts engine processes. */
internal interface EngineLauncher {
    /**
     * Brings up the engine process of [slot] and suspends until it is there. Null when Android refused or did not
     * start it in time. [onEnded] is called once, on any thread, when the process is gone or Android dropped it.
     */
    suspend fun launch(slot: Int, onEnded: () -> Unit): EngineProcess?
}

/** Why Android says a process ended. */
internal enum class ExitKind {
    LOW_MEMORY, SIGNALED, CRASH_NATIVE, CRASH, EXIT_SELF, ANR, INITIALIZATION_FAILURE, USER_REQUESTED, USER_STOPPED,
    EXCESSIVE_RESOURCE_USAGE, DEPENDENCY_DIED, PERMISSION_CHANGE, PACKAGE_UPDATED, FREEZER, OTHER, UNKNOWN,
}

/** Android's record of a process's end. */
internal data class ExitRecord(
    val kind: ExitKind,
    /** The exit code, or the signal for [ExitKind.SIGNALED] and [ExitKind.CRASH_NATIVE]. */
    val status: Int = 0,
    /** Android's own words about it, when it has any. */
    val description: String? = null,
    /** False on a phone that reports a low-memory kill only as "killed by signal 9". */
    val lowMemoryReported: Boolean = true,
)

/** The phone's memory now, in bytes. */
internal data class MemoryReading(
    /** What Android says is available to apps. */
    val availableBytes: Long,
    val totalBytes: Long,
    /** Below this much available memory Android starts ending processes. */
    val thresholdBytes: Long = 0,
    /** Android says the phone is short of memory now. */
    val low: Boolean = false,
)

/** What the host reads from the phone. Every call is cheap and never throws. */
internal interface PhoneState {
    /** Whether this build and phone can run an engine at all (the libraries for its processor are there). */
    fun readiness(): BrainReadiness

    /** The size of the model file at [path], or null when there is no readable file. */
    fun fileSize(path: String): Long?

    fun memory(): MemoryReading?

    fun heat(): PhoneHeat

    /** The top speed of each processor core in kHz, null for a core that does not say; empty when unknown. */
    fun coreMaxFrequencies(): List<Long?>

    /** How many processor cores the phone has. */
    fun cores(): Int

    /** Android's record of why process [pid] ended, or null when it has none (yet). */
    fun exitRecord(pid: Int): ExitRecord?

    /** The socket file of [slot] in the app's private storage. */
    fun socketPath(slot: Int): String

    /** The log file of [slot]'s engine in the app's private storage. */
    fun logPath(slot: Int): String

    /** The last [lines] lines of [slot]'s engine log. */
    fun logTail(slot: Int, lines: Int): List<String>
}

/** What a health check of an engine found. */
internal enum class EngineHealth {
    /** Loaded and answering. */
    READY,

    /** Reached, still loading its model. */
    LOADING,

    /** Not reached: nothing listens there (yet), or the channel cannot be opened. */
    UNREACHABLE,

    /** Reached, but no answer came in time (a slow phone, an engine busy loading). Not a reason to change channels. */
    NO_REPLY,

    /**
     * This app itself refuses to send the request (its network rules forbid plain http to 127.0.0.1). Waiting or
     * another channel cannot help: the app's network security configuration must allow it.
     */
    REFUSED_HERE,
}

/** One reply of an engine to a chat request of the test. */
internal data class EngineReply(
    /** The HTTP status. */
    val status: Int,
    /** The answer's text; empty when there was none. */
    val text: String = "",
    /** The tool calls of the answer as (name, arguments). */
    val toolCalls: List<Pair<String, String>> = emptyList(),
    /** The engine's own count and time of what it read and wrote, when it gave them. */
    val promptTokens: Int? = null,
    val promptMillis: Double? = null,
    val writtenTokens: Int? = null,
    val writtenMillis: Double? = null,
    /** Why the answer ended ("stop", "length", "tool_calls"). */
    val finishReason: String? = null,
    /** The engine's error text for a status that is not 200. */
    val error: String? = null,
)

/** Asks an engine over its channel. */
internal interface EngineClient {
    /** Never throws. */
    suspend fun health(endpoint: BrainEndpoint): EngineHealth

    /** What went wrong at the last health check of [endpoint] that did not find it ready, for the report; null when unknown. */
    fun problem(endpoint: BrainEndpoint): String? = null

    /**
     * Sends one chat request of "Test this model" and reads the whole reply.
     * @throws java.io.IOException when the channel broke or the reply did not come in [timeoutMillis].
     */
    suspend fun chat(endpoint: BrainEndpoint, bodyJson: String, timeoutMillis: Long): EngineReply
}
