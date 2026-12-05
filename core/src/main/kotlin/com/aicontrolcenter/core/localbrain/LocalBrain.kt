package com.aicontrolcenter.core.localbrain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.net.SocketFactory

/*
 * A model that runs on this phone ("On this phone"). The model file is loaded by an engine that
 * runs in its own app process, one process and one model per slot, and answers over a channel that
 * never leaves the phone. This file is the contract between the three sides that meet there:
 *
 *  - the engine host (module `:brain`) implements [LocalBrainHost] and [BrainSockets];
 *  - the provider of kind ON_DEVICE (`:providers`) takes a [BrainLease] for every model call and
 *    sends the request to its [BrainEndpoint];
 *  - the owner's screen (`:app`) shows [LocalBrainHost.slots] and runs [LocalBrainHost.probe].
 *
 * Nothing here is an Android type. Every `sentence` is plain English for an owner who is not
 * technical. Each port has an `Unavailable` value for builds and tests without the Android side.
 */

/** Texts every side says the same way. */
object LocalBrainTexts {
    /** What a build without the engine, the model store or the on-phone team says, wherever it is asked. */
    const val UNAVAILABLE: String = "On-phone models are not available in this build."

    /** The name of the on-phone screen and of its provider record. */
    const val TITLE: String = "On this phone"

    /** What a call says when the model's file is not on the phone (any more): the screen offers "Download again". */
    fun downloadAgain(title: String): String =
        "The model file of $title is not on this phone. Open Models › $TITLE and tap \"Download again\"."
}

/**
 * What an engine is started with: the model file, and how much it may keep in mind and write.
 * Nothing in it belongs to a screen. Build it with [InstalledLocalModel.toSpec], so that the
 * provider and "Test this model" ask for the same engine: an engine is reused only for an equal spec.
 */
data class BrainSpec(
    /** Which model this is: names its slot in [LocalBrainHost.slots] and is what [LocalBrainHost.stop] takes. */
    val modelId: LocalModelId,
    /** Absolute path of the model file in the app's private storage. */
    val modelPath: String,
    /** How much the engine keeps in mind at once, in tokens: its real window. The app is told less ([LocalModelSettings.toldWindow]). */
    val contextWindow: Int,
    /** The most tokens the engine writes in one answer, whatever a request asks for. */
    val answerCap: Int,
    /** Threads the engine computes with; null lets the host choose (the phone's fast cores, never more than are free). */
    val threads: Int? = null,
    /**
     * Tokens a model that thinks before it answers may spend thinking, when a request names no budget of its own;
     * 0 switches thinking off; null leaves the engine's default. A request's own budget goes with that request, not
     * here: a different value here is a different engine and loads the model again.
     */
    val thinkingBudget: Int? = null,
    /**
     * About how much of the phone's memory the model takes while loaded ([LocalModelSettings.residentBytes]); null lets
     * the host work it out from the file's size and the window. Decides whether another model may stay loaded beside it.
     */
    val residentBytes: Long? = null,
) {
    init {
        require(contextWindow > 0) { "The window must be positive." }
        require(answerCap > 0) { "The answer cap must be positive." }
        require(threads == null || threads > 0) { "Threads must be positive." }
        require(thinkingBudget == null || thinkingBudget >= 0) { "The thinking budget cannot be negative." }
        require(residentBytes == null || residentBytes > 0) { "A memory estimate is positive." }
    }
}

/**
 * Where a running engine answers: HTTP in the OpenAI Chat Completions shape, on a channel inside
 * this phone. Reach it with [BrainSockets.socketFactory] and [baseUrl].
 */
sealed interface BrainEndpoint {
    /**
     * The API root to give an HTTP client ("…/v1"; the engine's health page is `/health` beside it). For a socket file
     * the address in it is never dialled: the socket factory connects to the file whatever address it is given.
     */
    val baseUrl: String

    /** The bearer key every request must carry, or null when the channel needs none. */
    val apiKey: String?

    /** A Unix-domain socket file inside the app's private storage: no port, no key, no other app can open it. */
    data class UnixSocket(val path: String) : BrainEndpoint {
        override val baseUrl: String get() = "http://127.0.0.1/v1"
        override val apiKey: String? get() = null
    }

    /**
     * The fallback where a socket file cannot be used: 127.0.0.1 and a free port. Any app on the phone can connect to
     * a loopback port, so every request carries [apiKey], a random key that exists only in memory. Never logged:
     * [toString] leaves it out.
     */
    class Loopback(val port: Int, override val apiKey: String) : BrainEndpoint {
        init {
            require(port in 1..65_535) { "Not a port: $port" }
            require(apiKey.isNotBlank()) { "A loopback engine without a key must not be used." }
        }

        override val baseUrl: String get() = "http://127.0.0.1:$port/v1"

        override fun equals(other: Any?): Boolean = other is Loopback && other.port == port && other.apiKey == apiKey

        override fun hashCode(): Int = 31 * port + apiKey.hashCode()

        override fun toString(): String = "Loopback(port=$port)"
    }
}

/** Which kind of channel an engine answers on, for the test report. */
enum class BrainChannel(val words: String) {
    SOCKET_FILE("a socket file inside the app"),
    LOOPBACK_WITH_KEY("a loopback port with a key"),
    ;

    companion object {
        fun of(endpoint: BrainEndpoint): BrainChannel = when (endpoint) {
            is BrainEndpoint.UnixSocket -> SOCKET_FILE
            is BrainEndpoint.Loopback -> LOOPBACK_WITH_KEY
        }
    }
}

/**
 * Opens the channel to an engine. Injected into the provider because `:providers` is a JVM module:
 * the socket file needs Android's local sockets, which only the engine host (`:brain`) has.
 */
fun interface BrainSockets {
    /**
     * The socket factory an HTTP client uses to reach [endpoint]: for a [BrainEndpoint.UnixSocket] one whose sockets
     * connect to that file whatever address they are asked to connect to; for a [BrainEndpoint.Loopback] the
     * platform's own.
     * @throws IllegalArgumentException for an endpoint this side cannot reach.
     */
    fun socketFactory(endpoint: BrainEndpoint): SocketFactory

    /** Reaches loopback ports only: the JVM (tests, a server on the build machine) and builds without the engine. */
    object LoopbackOnly : BrainSockets {
        override fun socketFactory(endpoint: BrainEndpoint): SocketFactory = when (endpoint) {
            is BrainEndpoint.Loopback -> SocketFactory.getDefault()
            is BrainEndpoint.UnixSocket -> throw IllegalArgumentException("A socket file can only be reached on the phone.")
        }
    }
}

/** What an engine in a slot is doing. */
enum class BrainPhase(val words: String) {
    /** Its process is starting and reading the model file; nothing can be asked yet. */
    LOADING("Loading"),

    /** Loaded and idle. */
    READY("Ready"),

    /** Loaded and held by a [BrainLease]: it is answering, or about to. */
    BUSY("Working"),

    /** Not running. [BrainSlotState.stopped] says why. */
    STOPPED("Stopped"),
}

/** Why an engine is not running, as the host worked it out (Android's exit reason for the engine's process, or the host's own doing). */
enum class BrainStop(
    /** For the owner. */
    val sentence: String,
) {
    /** The app asked: the owner's Stop, a swap to make room for the other model, an engine left idle, or the app closing. */
    ASKED("The model was stopped."),

    /** Android ended the engine's process because the phone was short of memory. */
    LOW_MEMORY("The phone stopped the model because it was short of memory."),

    /** The engine's process ended by itself after the model was loaded. */
    CRASHED("The model stopped unexpectedly."),

    /** The engine's process ended while it was loading the model: the file is damaged, too big for this phone, or needs something its processor lacks. */
    CRASHED_WHILE_LOADING("The model stopped while it was loading."),

    /** Android did not start the engine's process, or the engine refused the file or its settings. */
    START_REFUSED("The phone did not let the model start."),

    /** The engine's process started but never answered on its channel in time. */
    COULD_NOT_CONNECT("The model started but did not answer."),
}

/** Why and when an engine stopped. */
data class BrainStopped(
    val why: BrainStop,
    /** Epoch milliseconds. */
    val at: Long = 0,
    /** For the test report only: Android's description of the exit, a signal, the engine's last log line. Never a prompt or an answer. */
    val detail: String? = null,
)

/** One slot of the host: which model it holds and what its engine is doing. */
data class BrainSlotState(
    /** 0 or 1. */
    val slot: Int,
    val modelId: LocalModelId,
    val phase: BrainPhase,
    /** Set exactly while [phase] is [BrainPhase.STOPPED]. */
    val stopped: BrainStopped? = null,
    /** Memory of the engine's process (what Android counts against it), when the host could read it. */
    val processMemoryBytes: Long? = null,
    /** When [phase] began, epoch milliseconds. */
    val since: Long = 0,
    /**
     * True when this engine was started with the processor's baseline code only, because it had ended while loading
     * twice in a row. Slower; the screen says so.
     */
    val safeMode: Boolean = false,
) {
    init {
        require((phase == BrainPhase.STOPPED) == (stopped != null)) { "A slot names why it stopped exactly while it is stopped." }
    }

    val isLoaded: Boolean get() = phase == BrainPhase.READY || phase == BrainPhase.BUSY
}

/** Something the host decided by itself that the owner should read. */
enum class BrainNotice(val sentence: String) {
    /** An engine was stopped by the phone twice in a row: until the app restarts, only one model is kept loaded at a time. */
    ONE_MODEL_AT_A_TIME("The phone stopped a model twice in a row, so only one model is kept loaded at a time for now. Work takes longer."),

    /** The socket file could not be used on this phone: engines answer on a loopback port with a key instead. */
    LOOPBACK_CHANNEL("This phone could not use the private channel, so the models answer on a local port protected by a key."),
}

/** Whether this build and this phone can run an engine at all, known without starting one. */
sealed interface BrainReadiness {
    data object Ready : BrainReadiness

    /** [sentence] says why not, for the owner. */
    data class Unavailable(val sentence: String) : BrainReadiness
}

/** Why [LocalBrainHost.acquire] could not hand out a running engine. */
enum class BrainStartFailure(
    /** For the owner. */
    val sentence: String,
) {
    /** This build or this phone has no engine ([BrainReadiness.Unavailable]). Not worth trying again. */
    UNAVAILABLE(LocalBrainTexts.UNAVAILABLE),

    /** The model file is not where the spec says. Not worth trying again: the owner downloads it again. */
    FILE_MISSING("The model file is not on this phone."),

    /** Free memory is too short for this model even after the idle engine was stopped. May pass when memory is free again. */
    NOT_ENOUGH_MEMORY("The phone does not have enough free memory for this model right now."),

    /** Android did not start the engine's process, or the engine refused the file or its settings ([BrainStop.START_REFUSED]). */
    START_REFUSED(BrainStop.START_REFUSED.sentence),

    /** The engine's process ended while loading ([BrainStop.CRASHED_WHILE_LOADING]; also a low-memory kill during loading). */
    STOPPED_WHILE_LOADING(BrainStop.CRASHED_WHILE_LOADING.sentence),

    /** The engine started but did not answer in time ([BrainStop.COULD_NOT_CONNECT]). */
    COULD_NOT_CONNECT(BrainStop.COULD_NOT_CONNECT.sentence),

    /** The owner's Stop (or the app closing) came while this start was waiting or loading. */
    STOPPED_BY_OWNER("The model was stopped before it was ready."),
}

/**
 * [LocalBrainHost.acquire] failed. [failure] is the type a caller acts on; the provider maps it to
 * the app's `LlmException` classes ([BrainStartFailure.FILE_MISSING] to "model not found" with
 * [LocalBrainTexts.downloadAgain], [BrainStartFailure.NOT_ENOUGH_MEMORY] to one worth trying again, and so on).
 *
 * @param stopped what the host knows about the engine's end, when a process had started.
 */
class BrainStartException(
    val failure: BrainStartFailure,
    val stopped: BrainStopped? = null,
    message: String = failure.sentence,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * A running engine, held for one model call. While a lease is open the engine is [BrainPhase.BUSY]
 * and no other lease is handed out ([LocalBrainHost.acquire]), so close it as soon as the reply has
 * arrived or failed, in a `finally` (or with `use`).
 */
interface BrainLease : AutoCloseable {
    val spec: BrainSpec

    /** Where the engine answers. Valid until [close] or until [stopped] is set. */
    val endpoint: BrainEndpoint

    /**
     * Null while the engine runs; why it stopped once it has. When a reply breaks off, wait here a moment for the
     * reason (the phone's memory, a fault, the owner's Stop): the host learns it just after the connection drops.
     */
    val stopped: StateFlow<BrainStopped?>

    /** Gives the engine back. Does not stop it. Safe to call twice; never throws. */
    override fun close()
}

/**
 * Starts, lends and stops the engines of the on-phone models. One per process.
 *
 * Rules every implementation keeps (the fake in `:testkit` keeps them too):
 *  - ONE GENERATION AT A TIME on the phone, across both slots: at most one [BrainLease] is open; [acquire] and [probe]
 *    wait their turn, in the order they asked. A caller that is cancelled while waiting leaves the queue.
 *  - Memory: before a second model is loaded the host checks free memory and stops the idle engine first when it is
 *    short. An engine nobody used for a while is stopped by the host on its own. So no caller relies on an engine
 *    staying loaded: it asks with [acquire] each time, which is quick when the engine is still there.
 *  - A fault in an engine never ends the app: the engine is another process. Its end shows in [slots] and in the
 *    open lease's [BrainLease.stopped].
 *  - Nothing an engine is asked or answers is written to a log.
 */
interface LocalBrainHost {
    /** The slots that hold or held a model since the app started, by slot number. Empty until a model was first asked for. */
    val slots: StateFlow<List<BrainSlotState>>

    /** What the host decided by itself and the screen should say ([BrainNotice]). */
    val notices: StateFlow<Set<BrainNotice>>

    /** Whether an engine can run here at all. Starts nothing and reads no model file. */
    suspend fun readiness(): BrainReadiness

    /**
     * Hands out the engine for [spec], running and answering: reuses the one that runs with an equal spec, starts one
     * otherwise (an engine of the same model with another spec is restarted), and suspends until it has answered its
     * health check and it is this caller's turn. Time spent here is waiting, not work.
     * @throws BrainStartException with the typed reason; cancellation propagates as usual.
     */
    suspend fun acquire(spec: BrainSpec): BrainLease

    /**
     * The owner's Stop of [modelId]: ends its engine if one runs ([BrainStop.ASKED]; a lease open on it sees it in
     * [BrainLease.stopped]), and starts none for it again ([acquire] fails with [BrainStartFailure.STOPPED_BY_OWNER])
     * until the owner tests it again ([probe]) or [allowAgain]. So work that needs it waits instead of loading it again
     * at once.
     */
    suspend fun stop(modelId: LocalModelId)

    /** Lets [modelId] start again after [stop] (for example once its file is deleted: nothing can start on it then). */
    suspend fun allowAgain(modelId: LocalModelId) {}

    /** Stops every engine, and fails every waiting [acquire] with [BrainStartFailure.STOPPED_BY_OWNER]. */
    suspend fun stopAll()

    /**
     * "Test this model": loads [spec], asks one short question, asks for one tool call, and reports what happened
     * with the numbers the screen and "Copy report" show. Waits its turn like [acquire]. Never throws for a model
     * that does not work: that is a result ([BrainProbeResult.failure]). Cancellation propagates.
     */
    suspend fun probe(spec: BrainSpec): BrainProbeResult

    /** No engine in this build: nothing runs, every start fails with [BrainStartFailure.UNAVAILABLE]. */
    object Unavailable : LocalBrainHost {
        override val slots: StateFlow<List<BrainSlotState>> = MutableStateFlow(emptyList<BrainSlotState>()).asStateFlow()
        override val notices: StateFlow<Set<BrainNotice>> = MutableStateFlow(emptySet<BrainNotice>()).asStateFlow()

        override suspend fun readiness(): BrainReadiness = BrainReadiness.Unavailable(LocalBrainTexts.UNAVAILABLE)

        override suspend fun acquire(spec: BrainSpec): BrainLease = throw BrainStartException(BrainStartFailure.UNAVAILABLE)

        override suspend fun stop(modelId: LocalModelId) {}

        override suspend fun stopAll() {}

        override suspend fun probe(spec: BrainSpec): BrainProbeResult = BrainProbeResult.notStarted(spec, BrainStartFailure.UNAVAILABLE)
    }
}
