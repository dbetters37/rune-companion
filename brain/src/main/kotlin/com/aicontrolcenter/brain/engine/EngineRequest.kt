package com.aicontrolcenter.brain.engine

/*
 * What the app's main process tells an engine process and what it hears back, as plain data. Both
 * sides are the same app; the values cross the process line as a flat map of numbers and short
 * texts ([toMap], [engineRequestOf]) so that neither side needs the other's classes to be loaded.
 */

/** The channel an engine is told to answer on. */
sealed interface EngineChannel {
    /** A socket file inside the app's private storage: the main channel. */
    data class SocketFile(val path: String) : EngineChannel

    /**
     * The fallback: 127.0.0.1 and a free port the engine process picks itself, with [apiKey] that every request must
     * carry. The key exists in memory only; [toString] leaves it out.
     */
    class Loopback(val apiKey: String) : EngineChannel {
        init {
            require(apiKey.length >= MIN_KEY_LENGTH) { "The key of a loopback engine is too short." }
        }

        override fun equals(other: Any?): Boolean = other is Loopback && other.apiKey == apiKey

        override fun hashCode(): Int = apiKey.hashCode()

        override fun toString(): String = "Loopback(key withheld)"

        companion object {
            /** 256 random bits in base 64 are 43 characters. */
            const val MIN_KEY_LENGTH: Int = 43
        }
    }
}

/** Everything one engine start needs. */
data class EngineRequest(
    /** 0 or 1. */
    val slot: Int,
    /** The model's id; the engine answers to it as its model name. */
    val modelId: String,
    val modelPath: String,
    val contextWindow: Int,
    val answerCap: Int,
    val threads: Int,
    /** Null leaves the engine's default. */
    val thinkingBudget: Int?,
    val channel: EngineChannel,
    /** Load the baseline processor code only. */
    val safeMode: Boolean,
    /** The engine's own log file, in the app's private storage. */
    val logPath: String,
) {
    init {
        require(contextWindow > 0 && answerCap > 0 && threads > 0) { "Window, answer cap and threads must be positive." }
        require(thinkingBudget == null || thinkingBudget >= 0) { "The thinking budget cannot be negative." }
    }

    /** Flat form for the process line. */
    fun toMap(): Map<String, String> = buildMap {
        put(SLOT, slot.toString())
        put(MODEL_ID, modelId)
        put(MODEL_PATH, modelPath)
        put(WINDOW, contextWindow.toString())
        put(ANSWER_CAP, answerCap.toString())
        put(THREADS, threads.toString())
        thinkingBudget?.let { put(THINKING, it.toString()) }
        when (channel) {
            is EngineChannel.SocketFile -> put(SOCKET, channel.path)
            is EngineChannel.Loopback -> put(KEY, channel.apiKey)
        }
        put(SAFE_MODE, safeMode.toString())
        put(LOG_PATH, logPath)
    }

    companion object {
        private const val SLOT = "slot"
        private const val MODEL_ID = "modelId"
        private const val MODEL_PATH = "modelPath"
        private const val WINDOW = "window"
        private const val ANSWER_CAP = "answerCap"
        private const val THREADS = "threads"
        private const val THINKING = "thinking"
        private const val SOCKET = "socket"
        private const val KEY = "key"
        private const val SAFE_MODE = "safeMode"
        private const val LOG_PATH = "logPath"

        /** The request in [map], or null when it is not a whole one. */
        fun of(map: Map<String, String>): EngineRequest? = try {
            val socket = map[SOCKET]
            val key = map[KEY]
            val channel = when {
                socket != null -> EngineChannel.SocketFile(socket)
                key != null -> EngineChannel.Loopback(key)
                else -> null
            }
            if (channel == null) {
                null
            } else {
                EngineRequest(
                    slot = map.getValue(SLOT).toInt(),
                    modelId = map.getValue(MODEL_ID),
                    modelPath = map.getValue(MODEL_PATH),
                    contextWindow = map.getValue(WINDOW).toInt(),
                    answerCap = map.getValue(ANSWER_CAP).toInt(),
                    threads = map.getValue(THREADS).toInt(),
                    thinkingBudget = map[THINKING]?.toInt(),
                    channel = channel,
                    safeMode = map[SAFE_MODE].toBoolean(),
                    logPath = map.getValue(LOG_PATH),
                )
            }
        } catch (e: RuntimeException) {
            null
        }
    }
}

/** What an engine process is doing. */
enum class EnginePhase {
    /** Nothing was started in this process yet. */
    IDLE,

    /** Getting ready: the log, the processor code. */
    STARTING,

    /** The engine runs: it is loading the model or has loaded it ([EngineState.loaded]). */
    RUNNING,

    /** The engine returned ([EngineState.exitCode]); the process is about to end. */
    EXITED,

    /** The engine could not be started at all ([EngineState.lastLine] says why). */
    FAILED,
}

/** What an engine process says about itself. Numbers and settings only. */
data class EngineState(
    val phase: EnginePhase = EnginePhase.IDLE,
    /** The engine's return code once [phase] is [EnginePhase.EXITED]. */
    val exitCode: Int? = null,
    /** The engine's log said the model is loaded. */
    val loaded: Boolean = false,
    /** The loopback port the engine listens on, for a loopback channel. */
    val port: Int? = null,
    /** The engine could not open its channel (a socket file that cannot be made here, a port that was taken). */
    val bindFailed: Boolean = false,
    /** What the loaded processor code uses of this processor. */
    val systemInfo: String? = null,
    /** Which processor code was loaded ("android_armv8.6_1"). */
    val processorCode: String? = null,
    val threads: Int? = null,
    val safeMode: Boolean = false,
    /** The process's memory as the system counts it: all of it, the part that is its own, the part that is pages of the model file, and what was swapped out. */
    val residentBytes: Long? = null,
    val privateBytes: Long? = null,
    val filePagesBytes: Long? = null,
    val swappedBytes: Long? = null,
    /** The engine's last log line that says something went wrong. Never a prompt or an answer ([EngineLogFilter]). */
    val lastLine: String? = null,
) {
    fun toMap(): Map<String, String> = buildMap {
        put(PHASE, phase.name)
        exitCode?.let { put(EXIT_CODE, it.toString()) }
        put(LOADED, loaded.toString())
        port?.let { put(PORT, it.toString()) }
        put(BIND_FAILED, bindFailed.toString())
        systemInfo?.let { put(SYSTEM_INFO, it) }
        processorCode?.let { put(PROCESSOR_CODE, it) }
        threads?.let { put(THREADS, it.toString()) }
        put(SAFE_MODE, safeMode.toString())
        residentBytes?.let { put(RESIDENT, it.toString()) }
        privateBytes?.let { put(PRIVATE, it.toString()) }
        filePagesBytes?.let { put(FILE_PAGES, it.toString()) }
        swappedBytes?.let { put(SWAPPED, it.toString()) }
        lastLine?.let { put(LAST_LINE, it) }
    }

    companion object {
        private const val PHASE = "phase"
        private const val EXIT_CODE = "exitCode"
        private const val LOADED = "loaded"
        private const val PORT = "port"
        private const val BIND_FAILED = "bindFailed"
        private const val SYSTEM_INFO = "systemInfo"
        private const val PROCESSOR_CODE = "processorCode"
        private const val THREADS = "threads"
        private const val SAFE_MODE = "safeMode"
        private const val RESIDENT = "resident"
        private const val PRIVATE = "private"
        private const val FILE_PAGES = "filePages"
        private const val SWAPPED = "swapped"
        private const val LAST_LINE = "lastLine"

        /** The state in [map]; a value that cannot be read is left out. */
        fun of(map: Map<String, String>): EngineState = EngineState(
            phase = EnginePhase.entries.firstOrNull { it.name == map[PHASE] } ?: EnginePhase.IDLE,
            exitCode = map[EXIT_CODE]?.toIntOrNull(),
            loaded = map[LOADED].toBoolean(),
            port = map[PORT]?.toIntOrNull()?.takeIf { it in 1..65_535 },
            bindFailed = map[BIND_FAILED].toBoolean(),
            systemInfo = map[SYSTEM_INFO],
            processorCode = map[PROCESSOR_CODE],
            threads = map[THREADS]?.toIntOrNull(),
            safeMode = map[SAFE_MODE].toBoolean(),
            residentBytes = map[RESIDENT]?.toLongOrNull(),
            privateBytes = map[PRIVATE]?.toLongOrNull(),
            filePagesBytes = map[FILE_PAGES]?.toLongOrNull(),
            swappedBytes = map[SWAPPED]?.toLongOrNull(),
            lastLine = map[LAST_LINE],
        )
    }
}
