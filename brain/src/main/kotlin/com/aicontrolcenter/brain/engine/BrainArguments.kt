package com.aicontrolcenter.brain.engine

/**
 * The arguments the model server is started with, for one engine request. Every flag here was
 * chosen for a phone and for privacy; the names are the server's own at the pinned commit
 * (tools/brain/build-native.sh), so a change of that commit means reading its `--help` again.
 *
 *  - ONE model, ONE request at a time (`--parallel 1`): the server's default of four slots would
 *    split the window in four.
 *  - Small caches (`--cache-ram`, `--ctx-checkpoints`): the defaults (8 GB and 32 per slot) are for
 *    a desktop.
 *  - No web page, no slot monitor (`--no-webui`, `--no-slots`: that page lists what a request was
 *    run with), no network of its own (`--offline`), no browser page may call it
 *    (`--cors-origins localhost`). Metrics and changing settings over the channel are off unless
 *    asked for, and are not asked for.
 *  - Log level "info" and nothing above it: the levels above print prompts and answers. Warnings
 *    and errors can print pieces of them too, which is why the engine process filters every line
 *    before it is written ([EngineLogFilter]).
 *  - The channel: a socket file, or 127.0.0.1 with a port and a key. Never a listener on another
 *    address, never a loopback port without a key.
 *  - Earlier thinking is not sent to the model again (`--no-reasoning-preserve`): the server's default
 *    keeps every earlier answer's thinking in the conversation for templates that can hold it, which
 *    fills a small window with text the next step does not need.
 *  - The settings are used as given (`--fit off`): the server would otherwise measure the phone's
 *    memory at every load and could change settings that were left unset.
 *  - Left at the server's defaults on purpose: the model file is mapped, not copied (a phone cannot lock
 *    it in memory: no `--mlock`), and a very large table inside a model file (Qwen4's word-pattern
 *    table) stays on storage and is read in pieces when needed (`--lazy-mode auto`).
 */
object BrainArguments {
    /** How much memory the server may spend on remembered prompts, in MiB. */
    const val PROMPT_CACHE_MIB: Int = 256

    /** How many restore points of a conversation the server keeps. */
    const val CONTEXT_CHECKPOINTS: Int = 4

    /** Threads that take requests: one answer at a time, a health check beside it, one to spare. */
    const val HTTP_THREADS: Int = 3

    /** The server's "info" level. */
    const val LOG_LEVEL: Int = 3

    /**
     * @param port the loopback port for a [EngineChannel.Loopback] request (the engine process finds a free one);
     *   ignored for a socket file.
     */
    fun build(request: EngineRequest, port: Int? = null): List<String> = buildList {
        add("--model"); add(request.modelPath)
        add("--alias"); add(request.modelId)
        add("--ctx-size"); add(request.contextWindow.toString())
        add("--n-predict"); add(request.answerCap.toString())
        add("--parallel"); add("1")
        add("--threads"); add(request.threads.toString())
        add("--threads-http"); add(HTTP_THREADS.toString())
        add("--cache-ram"); add(PROMPT_CACHE_MIB.toString())
        add("--ctx-checkpoints"); add(CONTEXT_CHECKPOINTS.toString())
        request.thinkingBudget?.let {
            add("--reasoning-budget"); add(it.toString())
        }
        add("--no-reasoning-preserve")
        add("--fit"); add("off")
        add("--no-webui")
        add("--no-slots")
        add("--offline")
        add("--cors-origins"); add("localhost")
        add("--log-verbosity"); add(LOG_LEVEL.toString())
        add("--log-colors"); add("off")
        when (val channel = request.channel) {
            is EngineChannel.SocketFile -> {
                require(channel.path.endsWith(SOCKET_SUFFIX)) { "The server takes a socket file only by a name ending in $SOCKET_SUFFIX." }
                add("--host"); add(channel.path)
            }
            is EngineChannel.Loopback -> {
                require(port != null && port in 1..65_535) { "A loopback engine needs its port." }
                add("--host"); add(LOOPBACK_ADDRESS)
                add("--port"); add(port.toString())
                add("--api-key"); add(channel.apiKey)
            }
        }
    }

    /** [build] with the key replaced, for a log line. */
    fun forLog(arguments: List<String>): String {
        val shown = arguments.toMutableList()
        val key = shown.indexOf("--api-key")
        if (key >= 0 && key + 1 < shown.size) shown[key + 1] = "(withheld)"
        return shown.joinToString(" ")
    }

    const val SOCKET_SUFFIX: String = ".sock"
    const val LOOPBACK_ADDRESS: String = "127.0.0.1"

    /**
     * The longest socket path the system takes, in bytes (its address structure holds 108 including the end mark).
     * A longer path cannot be listened on: the engine then answers on the loopback channel.
     */
    const val MAX_SOCKET_PATH_BYTES: Int = 107
}
