package com.aicontrolcenter.framework.agents

/**
 * An answer that is not one (WP-B, design A10): a short reply that only announces work ("I will now save it to report.txt.")
 * or that writes a tool call out as text (`<tool_call>{"name": "workspace_write", ...}`), so nothing ran. Taken as the
 * answer, such a reply ends the task as done with nothing done. The runner gives the model ONE follow-up turn instead
 * ([followUp]); a second such reply is taken as it is.
 *
 * Deliberately narrow: a reply longer than [MAX_CHARS], or one that reports what was done ("I saved ..."), is an answer.
 */
internal object Announcements {
    /** A reply longer than this is an answer, whatever its last sentence says. */
    const val MAX_CHARS = 400

    /** The follow-up turn after a tool call written as text (about 30 tokens). */
    const val TEXT_CALL = "Your last reply wrote a tool call as text, so nothing ran. Make the call with the tool itself now, then answer with the result."

    /** The follow-up turn after a reply that only announced the work (about 30 tokens). */
    const val ANNOUNCED = "Your last reply only said what you will do; nothing was done yet. Do it now with your tools, then answer with the result."

    private val MARKERS = listOf("<tool_call>", "</tool_call>", "<function_call", "<|tool_call|>", "[TOOL_CALLS]", "<function=", "<|python_tag|>")
    private val JSON_CALL = Regex("\"(?:name|function|tool)\"\\s*:\\s*\"([A-Za-z0-9_.-]+)\"\\s*,\\s*\"(?:arguments|parameters|args|input)\"\\s*:")
    private val CALL_FORM = Regex("\\b([a-z][a-z0-9]*_[a-z0-9_]+)\\s*\\(\\s*\\{")
    private val FUTURE = Regex(
        "\\b(i will|i'll|i am going to|i'm going to|i am about to|i'm about to|let me(?! know)|let's|now i|next,? i|i need to|i shall)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val REPORTED = Regex(
        "\\b(i have|i've|i saved|i wrote|i created|i ran|i fixed|i updated|have been|has been|saved|written|created|completed|finished|done)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val SENTENCE_END = Regex("(?<=[.!?])\\s+")

    /**
     * The follow-up turn for a final reply [text] of a run that offers [functionNames], or null when it is an answer:
     * [TEXT_CALL] when it writes one of those tools' calls as text, [ANNOUNCED] when it is short, announces work in its last
     * two sentences ("I will", "Let me", "Next I"), and reports nothing done.
     */
    fun followUp(text: String, functionNames: Collection<String>): String? {
        if (functionNames.isEmpty()) return null
        val reply = text.trim()
        if (writesCall(reply, functionNames)) return TEXT_CALL
        if (reply.isEmpty() || reply.length > MAX_CHARS || REPORTED.containsMatchIn(reply)) return null
        val tail = reply.split(SENTENCE_END).takeLast(2).joinToString(" ")
        return if (FUTURE.containsMatchIn(tail)) ANNOUNCED else null
    }

    /** Whether [text] writes a call of one of [functionNames] (or a tool-call block of any kind) as text. */
    fun writesCall(text: String, functionNames: Collection<String>): Boolean {
        if (MARKERS.any { it in text }) return true
        val names = functionNames.toHashSet()
        return JSON_CALL.findAll(text).any { it.groupValues[1] in names } || CALL_FORM.findAll(text).any { it.groupValues[1] in names }
    }
}
