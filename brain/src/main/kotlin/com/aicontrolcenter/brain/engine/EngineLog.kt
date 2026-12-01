package com.aicontrolcenter.brain.engine

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Decides what of the model server's own log may be written down.
 *
 * Nothing an engine is asked or answers may reach a file. The server is run at its "info" level,
 * where the ordinary lines of a request are counts and timings. But some of its warnings and
 * errors print text of the request or of the answer (an answer it could not parse, the old and the
 * new prompt when its cache did not fit, an error message that quotes the request). Log levels
 * cannot switch those off, so every line passes here first:
 *
 *  - UNTIL THE MODEL IS LOADED the server cannot have been asked anything (it answers "loading" to
 *    every request before it reads it), so its lines are kept as they are: the model file's own
 *    description, the processor features, what failed. That is what a failed start is understood
 *    from.
 *  - FROM THEN ON a line is kept only when it is, number for number, one of the lines listed in
 *    [SAFE_AFTER_LOAD]: lines the server builds from numbers alone (read in its source at the pinned
 *    commit). Any other line is replaced by its place of origin and its length.
 *
 * Not thread safe: one log, one reader.
 */
class EngineLogFilter {
    /** True once the server said the model is loaded: from here on only listed lines pass. */
    var strict: Boolean = false
        private set

    /** The line as it may be written, never longer than [MAX_LINE]. */
    fun filter(line: String): String {
        val clean = line.trimEnd().replace(CONTROL, " ")
        if (!strict) {
            if (LOADED_MARK in clean || SLOT_LINE.containsMatchIn(clean)) strict = true else return clean.take(MAX_LINE)
        }
        val parsed = parse(clean) ?: return "(text withheld, ${clean.length} characters)"
        if (LISTENING.containsMatchIn(parsed.message)) return "${parsed.head}listening"
        return if (normalise(parsed.message) in SAFE) clean.take(MAX_LINE) else "${parsed.head}(text withheld, ${parsed.message.length} characters)"
    }

    private class Parsed(val head: String, val message: String)

    private fun parse(line: String): Parsed? {
        SLOT_LINE.find(line)?.let { return Parsed(line.substring(0, it.groups[1]!!.range.first), it.groupValues[1]) }
        SERVER_LINE.find(line)?.let { return Parsed(line.substring(0, it.groups[1]!!.range.first), it.groupValues[1]) }
        return null
    }

    companion object {
        const val MAX_LINE: Int = 400

        private const val LOADED_MARK = "model loaded"
        private val CONTROL = Regex("[\\u0000-\\u0008\\u000B-\\u001F\\u007F]")

        /** "0.06.503.762 I slot      release: id  0 | task 0 | <message>" */
        private val SLOT_LINE = Regex("""^(?:[\d.]+ )?[A-Z] slot +[\w()]+: id +\d+ \| task -?\d+ \| (.*)$""")

        /** "0.06.269.644 W srv          stop: <message>" */
        private val SERVER_LINE = Regex("""^(?:[\d.]+ )?[A-Z] (?:srv|que|res|cmn) +[\w()]+: (.*)$""")

        private val LISTENING = Regex("""^listening on \S+$""")
        private val NUMBER = Regex("""-?\d+(?:\.\d+)?""")
        private val SPACES = Regex("""\s+""")

        private fun normalise(message: String): String = message.trim().replace(NUMBER, "N").replace(SPACES, " ")

        /**
         * Every line the server can write after the model is loaded that is made of fixed words and numbers only,
         * with N for a number. From tools/server/{server-context,server-slot-sched,server-queue,server,server-http}.cpp
         * at the pinned commit: the INFO, WARNING and ERROR calls whose format takes no text argument.
         */
        val SAFE_AFTER_LOAD: List<String> = listOf(
            "model loaded",
            "processing task, is_child = N",
            "stop processing: n_tokens = N, truncated = N",
            "selected slot by id (N)",
            "selected slot by LCP similarity, f_sim_best = N (> N thold), f_keep = N",
            "selected slot by LRU, n_tokens = N, t_last = N",
            "n_gen = N, tg = N t/s, tg_3s = N t/s",
            "prompt processing, n_tokens = N, progress = N, t = N s / N tokens per second",
            "prompt eval time = N ms / N tokens ( N ms per token, N tokens per second)",
            "eval time = N ms / N tokens ( N ms per token, N tokens per second)",
            "total time = N ms / N tokens",
            "graphs reused = N",
            "graph reallocs = N / N (same size) / (changed size)",
            "cancel task, id_task = N",
            "slot is not processing",
            "empty prompt - releasing slot",
            "no tokens to decode",
            "failed to save complete prompt state",
            "failed to load prompt from cache",
            "retrying prompt restore after clearing idle slots",
            "purging slot N with N tokens",
            "slot context shift, n_keep = N, n_left = N, n_discard = N",
            "cache reuse is not supported - ignoring n_cache_reuse = N",
            "n_past = N, slot.prompt.tokens.size() = N, seq_id = N, pos_min = N",
            "need to evaluate at least N token for each active slot (n_past = N, task.n_tokens() = N)",
            "n_past was set to N",
            "erasing old context checkpoint (pos_min = N, pos_max = N, n_tokens = N, size = N MiB)",
            "failed to load context checkpoint restored from a slot file",
            "failed to find free space in the KV cache, retrying with smaller batch size, off = N, n_batch = N, ret = N",
            "failed to launch slot with task, id_task = N",
            "failed to launch slot with child task, id_task = N",
            "failed to launch slot with parent task, id_task = N",
            "- prompt state size N MiB exceeds cache size limit N MiB, skipping",
            "- making room for prompt cache entry, removing oldest entry (size = N MiB)",
            "- cache size limit reduced to N MiB",
            "- cache size limit reached, removing oldest entry (size = N MiB)",
            "- cache token limit (N, est: N) reached, removing oldest entry (size = N MiB)",
            "failed to restore state with size N",
            "unauthorized: Invalid API Key",
            "operator(): cleaning up before exit...",
            "server_run_instance: cleaning up before exit...",
            "n_pre_decode = N",
            "avg t_pre_decode = N ms",
            "avg t_decode = N ms",
            "avg t_post_decode = N ms",
            "avg t_sampl = N ms",
        )

        private val SAFE: Set<String> = SAFE_AFTER_LOAD.map(::normalise).toSet()
    }
}

/**
 * What the engine process learns from its server's log while it passes: that the model is loaded,
 * that the channel could not be opened, and the last line that says something went wrong (as
 * [EngineLogFilter] let it through, so never a prompt or an answer).
 */
class EngineLogWatch {
    @Volatile var loaded: Boolean = false
        private set

    @Volatile var bindFailed: Boolean = false
        private set

    @Volatile var lastTrouble: String? = null
        private set

    /** [raw] is the server's line, [written] what the filter made of it. */
    fun observe(raw: String, written: String) {
        if (!loaded && raw.contains("model loaded")) loaded = true
        if (raw.contains("couldn't bind HTTP server socket") || raw.contains("couldn't start HTTP listener")) bindFailed = true
        if (TROUBLE.containsMatchIn(written)) lastTrouble = written.take(MAX_TROUBLE)
    }

    private companion object {
        const val MAX_TROUBLE = 300

        /** A warning or an error line of the server, or of the model loader ("… error: …", "failed to …"). */
        val TROUBLE = Regex("""^(?:[\d.]+ )?[EW] |error|failed|cannot|unable""", RegexOption.IGNORE_CASE)
    }
}

/**
 * A small log file that never grows past [maxBytes]: when it would, the file becomes "<name>.1"
 * (replacing the one before) and a new one begins. Both are private to the app. Writing never
 * throws: a log that cannot be written is not a reason to stop an engine.
 */
class RotatingLog(private val file: File, private val maxBytes: Long = DEFAULT_MAX_BYTES) {
    private val previous = File(file.path + ".1")
    private var size: Long = if (file.isFile) file.length() else 0

    @Synchronized
    fun append(line: String) {
        val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
        try {
            if (size + bytes.size > maxBytes && size > 0) rotate()
            val fresh = !file.exists()
            file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw").use {
                it.seek(it.length())
                it.write(bytes)
            }
            if (fresh) ownerOnly(file)
            size += bytes.size
        } catch (e: IOException) {
            // Kept in memory by nobody: a full disk must not stop the engine.
        } catch (e: SecurityException) {
            // The same.
        }
    }

    private fun rotate() {
        previous.delete()
        if (!file.renameTo(previous)) file.delete()
        size = 0
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 256L * 1024

        /** Readable and writable by the app alone. */
        fun ownerOnly(file: File) {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
            if (file.isDirectory) file.setExecutable(true, true)
        }

        /** The last [lines] lines of the log at [path] (and of the file before it, when the newest is short). */
        fun tail(path: String, lines: Int): List<String> {
            if (lines <= 0) return emptyList()
            val newest = readLines(File(path))
            if (newest.size >= lines) return newest.takeLast(lines)
            return (readLines(File("$path.1")) + newest).takeLast(lines)
        }

        private fun readLines(file: File): List<String> = try {
            if (file.isFile) file.readLines(Charsets.UTF_8) else emptyList()
        } catch (e: IOException) {
            emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
    }
}
