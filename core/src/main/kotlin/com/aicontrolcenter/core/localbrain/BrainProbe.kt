package com.aicontrolcenter.core.localbrain

import java.util.Locale

/*
 * What "Test this model" found ([LocalBrainHost.probe]). The phone this app is built for cannot be
 * reached from where it is built, so this result, copied by the owner with "Copy report", is how
 * its speed and memory become known. It must therefore be complete and say plainly what failed.
 */

/** How warm the phone says it is (Android's thermal status, in four steps). */
enum class PhoneHeat(val words: String) {
    UNKNOWN("Not known"),
    NORMAL("Normal"),

    /** Warm, not yet slowed down. */
    WARM("Warm"),

    /** The phone is slowing itself down to cool. Speeds measured now are lower than usual. */
    HOT("Hot: the phone is slowing itself down"),

    /** The phone is close to protecting itself; a model should not be run now. */
    VERY_HOT("Very hot"),
}

/** A measured speed with its raw numbers: [tokens] handled in [millis]. */
data class BrainSpeed(val tokens: Int, val millis: Long) {
    init {
        require(tokens >= 0 && millis >= 0) { "A speed is not negative." }
    }

    /** Null when nothing was measured long enough to divide. */
    val tokensPerSecond: Double? get() = if (tokens > 0 && millis > 0) tokens * 1000.0 / millis else null

    /** What the screen shows: about three quarters of a word to a token in English ([WORDS_PER_TOKEN]). */
    val wordsPerSecond: Double? get() = tokensPerSecond?.let { it * WORDS_PER_TOKEN }

    companion object {
        /** The usual rule of thumb for English text. An estimate, said as "about". */
        const val WORDS_PER_TOKEN: Double = 0.75
    }
}

/** The steps of the test, in order. */
enum class BrainProbeStep(val words: String) {
    LOAD("loading the model"),
    QUESTION("answering a short question"),
    TOOL_CALL("asking for a tool"),
}

/** Where the test stopped and why, in plain words. */
data class BrainProbeFailure(
    val step: BrainProbeStep,
    /** For the owner: one sentence, no jargon. */
    val sentence: String,
    /** The typed reason when the engine did not start. */
    val start: BrainStartFailure? = null,
    /** What the host knows about the engine's end, when its process ended. */
    val stopped: BrainStopped? = null,
    /** For the report only: an HTTP status, an error text of the engine. Never a prompt or an answer. */
    val detail: String? = null,
)

/**
 * The outcome of "Test this model". Every measured field is null when it was not measured; the
 * report says "not measured" for it rather than leaving it out.
 */
data class BrainProbeResult(
    val spec: BrainSpec,
    /** When the test ended, epoch milliseconds. */
    val at: Long = 0,
    /** The engine loaded the file and answered its health check. */
    val loaded: Boolean = false,
    /** It answered the short question with text. */
    val answered: Boolean = false,
    /** Asked for one tool call, it made a well-formed one. Agents need this to do anything but talk. */
    val usedTool: Boolean = false,
    /** Null when every step passed. */
    val failure: BrainProbeFailure? = null,
    /** From asking for the engine until it answered its health check; 0 or small when it was already loaded ([alreadyLoaded]). */
    val loadMillis: Long? = null,
    /** True when the engine was running before the test, so [loadMillis] is not a load time. */
    val alreadyLoaded: Boolean = false,
    /** How fast it read the test's prompts. */
    val reading: BrainSpeed? = null,
    /** How fast it wrote its answers. */
    val writing: BrainSpeed? = null,
    /** Memory of the engine's process after the test. */
    val processMemoryBytes: Long? = null,
    /** Free memory of the phone after the test, and its whole memory. */
    val freeMemoryBytes: Long? = null,
    val totalMemoryBytes: Long? = null,
    /** The line of the engine's log that lists what the processor offers and what the engine uses of it. */
    val processorFeatures: String? = null,
    val heat: PhoneHeat = PhoneHeat.UNKNOWN,
    /** Threads the engine really ran with. */
    val threads: Int? = null,
    val channel: BrainChannel? = null,
    /** The engine ran with the processor's baseline code only ([BrainSlotState.safeMode]). */
    val safeMode: Boolean = false,
    /** The last lines of the engine's own log, for the report. They hold no prompt and no answer. */
    val engineLog: List<String> = emptyList(),
) {
    /** "Works": loaded, answered and made a tool call. */
    val works: Boolean get() = loaded && answered && usedTool && failure == null

    /** One line for the screen. */
    val verdict: String
        get() = when {
            works -> "Works."
            failure != null -> "Does not work: ${failure.sentence}"
            !loaded -> "Does not work: the model did not load."
            !answered -> "Does not work: the model did not answer."
            else -> "Answers, but cannot use tools: agents could only talk with it."
        }

    /**
     * The plain-text report "Copy report" puts on the clipboard: every field above, measured or not, then [phone]
     * and [app] when the caller knows them (the phone's model and Android version, the app's version), then the
     * engine's last log lines. It holds numbers and settings, never a prompt or an answer. It is written for whoever
     * reads it to help, so unlike the screen it names tokens and threads.
     */
    fun report(modelTitle: String? = null, phone: String? = null, app: String? = null): String = buildString {
        fun line(label: String, value: String?) = appendLine("$label: ${value ?: NOT_MEASURED}")
        appendLine("On this phone: model test")
        line("Model", listOfNotNull(modelTitle, "id ${spec.modelId.value}").joinToString(", "))
        line("File", spec.modelPath.substringAfterLast('/'))
        line("Result", verdict)
        line("Loaded", if (loaded) "yes" else "no")
        line(
            "Time to load",
            loadMillis?.let { if (alreadyLoaded) "${seconds(it)} (it was already loaded, so this is not a load time)" else seconds(it) },
        )
        line("Answered a short question", if (answered) "yes" else "no")
        line("Made a tool call", if (usedTool) "yes" else "no")
        line("Reading", reading?.let(::speed))
        line("Writing", writing?.let(::speed))
        line("Memory used by the model's process", processMemoryBytes?.let(::bytes))
        line(
            "Free memory on the phone",
            freeMemoryBytes?.let { free -> totalMemoryBytes?.let { "${bytes(free)} of ${bytes(it)}" } ?: bytes(free) },
        )
        line("Phone heat", heat.words)
        line("Processor features", processorFeatures)
        line(
            "Engine settings",
            "window ${spec.contextWindow} tokens, answers up to ${spec.answerCap} tokens, " +
                "threads ${threads ?: spec.threads ?: "chosen by the app"}, thinking budget ${spec.thinkingBudget ?: "engine default"}",
        )
        line("Channel", channel?.words)
        line("Safe mode (baseline processor code only)", if (safeMode) "yes" else "no")
        failure?.let { failed ->
            line("Failed while", failed.step.words)
            line("Failure", failed.sentence)
            failed.start?.let { line("Start failure", it.name) }
            failed.stopped?.let { line("Engine stopped", listOfNotNull(it.why.name, it.detail).joinToString(": ")) }
            failed.detail?.let { line("Detail", it) }
        }
        line("Phone", phone)
        line("App", app)
        if (at > 0) line("Tested at (ms since 1970, UTC)", at.toString())
        if (engineLog.isEmpty()) {
            appendLine("Engine log: none")
        } else {
            appendLine("Engine log (last ${engineLog.size} lines):")
            engineLog.forEach { appendLine("  $it") }
        }
    }.trimEnd()

    companion object {
        const val NOT_MEASURED: String = "not measured"

        /** The result of a test whose engine never started. */
        fun notStarted(spec: BrainSpec, failure: BrainStartFailure, stopped: BrainStopped? = null, at: Long = 0): BrainProbeResult =
            BrainProbeResult(
                spec = spec,
                at = at,
                failure = BrainProbeFailure(BrainProbeStep.LOAD, failure.sentence, start = failure, stopped = stopped),
            )

        private fun seconds(millis: Long): String = String.format(Locale.US, "%.1f s", millis / 1000.0)

        private fun bytes(value: Long): String = String.format(Locale.US, "%.2f GB (%,d bytes)", value / GIB, value)

        private fun speed(speed: BrainSpeed): String {
            val perSecond = speed.tokensPerSecond ?: return "${speed.tokens} tokens in ${seconds(speed.millis)} (too little to measure)"
            return String.format(
                Locale.US, "about %.1f words a second (%d tokens in %s = %.1f tokens a second)",
                perSecond * BrainSpeed.WORDS_PER_TOKEN, speed.tokens, seconds(speed.millis), perSecond,
            )
        }

        private const val GIB = 1024.0 * 1024.0 * 1024.0
    }
}
