package com.aicontrolcenter.framework.agents

/**
 * The no-progress guard of one run (WP-B, design A6). It ends a run that keeps working without getting anywhere, which the
 * stuck-loop guard ([AgentRunner.Repeats]) cannot see because the calls differ a little each time:
 *
 *  - The same error again and again: each failed tool call's result is reduced to an error signature (the tool, the result's
 *    first line and its last line that names an error, with line numbers, positions, durations, addresses and absolute paths
 *    masked, so "line 12" and "line 13" of the same mistake match; and the program's own line that failed, as a traceback
 *    shows it, so a failure at another assert is another error). Only what the tool or program said counts: the app's notes
 *    after it ("--- files ---", "--- note ---") do not. The same signature [SAME_ERROR] times within the run's
 *    last [FAILURE_WINDOW] failed calls, counted once per round of calls, ends the run: write, run, same error, edit, run, same error ... is no progress,
 *    whatever was edited in between.
 *  - Rounds that bring nothing new: a round of calls is stale when the model wrote the same text and made the same calls as
 *    in an earlier round, got the same results, and no round since then got any result it had not seen before. [STALE_ROUNDS]
 *    stale rounds within the last [ROUND_WINDOW] end the run. A series that moves on (a wizard read page by page, a list
 *    scrolled through) is never stale: each read brings something new.
 *
 * It is not a count of work: errors that change, results that change and rounds that bring something new never add up to an
 * ending, however many there are. The owner's Stop and money limit stay the other ways a run ends (the owner's decision of
 * 5 December 2026: no count or time limits). Not thread-safe: one guard belongs to one run.
 */
internal class NoProgress {
    private val failures = ArrayDeque<String>()

    /** The error signatures already noted in the current round ([startRound]); null before the first round. */
    private var roundErrors: HashSet<String>? = null

    /** Every call key (name, arguments, result) seen in this run. */
    private val seenCalls = HashSet<String>()

    /** The index of the last round with each round key. */
    private val roundSeenAt = HashMap<String, Int>()
    private val staleRounds = ArrayDeque<Boolean>()
    private var rounds = 0

    /** The index of the last round that got a result not seen before in this run. */
    private var lastNewRound = -1

    /**
     * Starts a round of calls (one model turn). Within a round an error counts once: parallel calls that all fail the same
     * way are one mistake the model has not seen yet, not the same error again and again (bench p9, run 7).
     */
    fun startRound() {
        roundErrors = HashSet()
    }

    /**
     * Notes one failed tool call of [toolName] that answered [content]. Returns the notice that ends the run when the same
     * error came back [SAME_ERROR] times within the last [FAILURE_WINDOW] failed calls; null otherwise. An error already
     * noted in this round ([startRound]) is not noted again.
     */
    fun failed(toolName: String, content: String): String? {
        val line = errorLine(content)
        val signature = signature(toolName, content)
        if (roundErrors?.add(signature) == false) return null
        failures.addLast(signature)
        while (failures.size > FAILURE_WINDOW) failures.removeFirst()
        if (failures.count { it == signature } < SAME_ERROR) return null
        return sameErrorNotice(toolName, line)
    }

    /**
     * Notes one round: the model's [text] and the [callKeys] of the calls it made, with their results ([AgentRunner.Repeats.key]),
     * [excused] for calls that read again what the app had shortened (they count as new). Returns the notice that ends the
     * run when [STALE_ROUNDS] of the last [ROUND_WINDOW] rounds were stale; null otherwise.
     */
    fun round(text: String, callKeys: List<String>, excused: Boolean = false): String? {
        val index = rounds++
        val anyNew = excused or callKeys.map { seenCalls.add(it) }.any { it }
        if (anyNew) lastNewRound = index
        val key = normaliseText(text) + '\u0001' + callKeys.joinToString("\u0002")
        val before = roundSeenAt.put(key, index)
        val stale = !anyNew && before != null && lastNewRound <= before
        staleRounds.addLast(stale)
        while (staleRounds.size > ROUND_WINDOW) staleRounds.removeFirst()
        return if (staleRounds.count { it } >= STALE_ROUNDS) STALE_NOTICE else null
    }

    companion object {
        /** The same error this many times within [FAILURE_WINDOW] failed calls ends the run. */
        const val SAME_ERROR = 4
        const val FAILURE_WINDOW = 8

        /** This many stale rounds within the last [ROUND_WINDOW] rounds end the run. */
        const val STALE_ROUNDS = 4
        const val ROUND_WINDOW = 8

        const val STALE_NOTICE = "Stopped because it was making no progress: it repeated earlier steps $STALE_ROUNDS times in its last " +
            "$ROUND_WINDOW rounds of tool calls and got nothing new from them."

        private const val MAX_SHOWN = 160
        private const val MAX_KEY = 240

        fun sameErrorNotice(toolName: String, line: String): String =
            "Stopped because it was making no progress: $toolName failed with the same error $SAME_ERROR times in its last " +
                "$FAILURE_WINDOW failed tool calls: \"${line.take(MAX_SHOWN)}\""

        private val ERROR_WORDS = Regex(
            "error|exception|traceback|failed|failure|fatal|denied|refused|not found|no such|cannot|can't|could not|unable|invalid|" +
                "undefined|not defined|missing|syntax|timed out|time limit|is not|not allowed|panic",
            RegexOption.IGNORE_CASE,
        )
        private val ABSOLUTE_PATH = Regex("(?<![\\w.])/(?:[\\w.@+-]+/)+[\\w.@+-]*")
        private val LINE_NUMBER = Regex("\\b(line|lines|row|col|column)\\s*\\d+", RegexOption.IGNORE_CASE)
        private val POSITION = Regex(":\\d+(:\\d+)?\\b")
        private val HEX = Regex("\\b0x[0-9a-f]+\\b", RegexOption.IGNORE_CASE)
        private val DURATION = Regex("\\b\\d+(\\.\\d+)?\\s*(ms|s|sec|secs|seconds|milliseconds)\\b", RegexOption.IGNORE_CASE)
        private val SNAPSHOT = Regex("(\"?snapshot\"?\\s*[:=]?\\s*)\\d+", RegexOption.IGNORE_CASE)
        private val SPACE = Regex("\\s+")

        /** The line of [content] that says what went wrong: its last line that names an error, else its last line. */
        fun errorLine(content: String): String {
            val lines = said(content).lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("---") }.toList()
            return (lines.lastOrNull { ERROR_WORDS.containsMatchIn(it) } ?: lines.lastOrNull()).orEmpty()
        }

        /**
         * The error signature of a failed call: the tool, the result's first line and its [errorLine], masked ([mask]), and
         * the program's line that failed ([failedCode]) when the output shows one.
         */
        fun signature(toolName: String, content: String): String {
            val output = said(content)
            val first = output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
            val line = errorLine(output)
            val masked = if (line == first) mask(line) else mask(first) + " / " + mask(line)
            val code = failedCode(output)?.let { " @ " + it.replace(SPACE, " ").take(MAX_KEY) }.orEmpty()
            return toolName + '\u0000' + masked + code
        }

        /** [content] without the app's own notes after a command's output ([APP_NOTES]): only what the tool or program said. */
        fun said(content: String): String {
            val lines = content.lines()
            val end = lines.indexOfFirst { it.trim() in APP_NOTES }
            return if (end < 0) content else lines.subList(0, end).joinToString("\n")
        }

        /**
         * The program's own line where it failed, as its output shows it: the source line Python prints under its last
         * `File "...", line N`, or the one Node prints under `file.js:N`; null when there is none.
         */
        fun failedCode(content: String): String? {
            val lines = content.lines()
            var found: String? = null
            for (i in 0 until lines.size - 1) {
                if (!TRACE_PLACE.containsMatchIn(lines[i])) continue
                val next = lines[i + 1].trim()
                if (next.isNotEmpty() && !TRACE_PLACE.containsMatchIn(next) && !next.startsWith("^") && !next.startsWith("Traceback")) found = next
            }
            return found
        }

        /** The app's own notes after a command's output (termux_run's files section and hints). */
        private val APP_NOTES = setOf("--- files ---", "--- note ---")

        /** Where a traceback names a place in a program: Python's `File "x.py", line 10`, Node's `/path/x.js:10`. */
        private val TRACE_PLACE = Regex("^\\s*File \"[^\"]+\", line \\d+|^\\S+\\.(?:js|mjs|cjs|ts):\\d+\\s*$")

        /** [line] without what changes from run to run of the same mistake: line numbers, positions, durations, addresses, absolute paths. */
        fun mask(line: String): String = line
            .replace(SNAPSHOT, "$1#")
            .replace(ABSOLUTE_PATH, "<path>")
            .replace(LINE_NUMBER, "$1 #")
            .replace(POSITION, ":#")
            .replace(HEX, "0x#")
            .replace(DURATION, "# $2")
            .replace(SPACE, " ")
            .trim()
            .lowercase()
            .take(MAX_KEY)

        private fun normaliseText(text: String): String = text.replace(SPACE, " ").trim().lowercase()
    }
}
