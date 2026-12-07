package com.aicontrolcenter.core.operator

/**
 * Cuts long command or console output so that both ends survive: the start says what ran, and the
 * end is where a Python or Node traceback, a compiler or a test runner names the real error. A cut
 * that kept only the start would hand a model the wrong end of a failure, and it would then "fix"
 * the wrong thing.
 *
 * Kept: about [HEAD_SHARE] of the room from the start and the rest from the end, each moved to a
 * line break when one is close, with [marker] in the middle saying how much was left out. Used for
 * what a model reads of command output (the runner's shortened copies, the on-phone window fit);
 * runners that cut a stream to a size limit should use it too, so a traceback's last line is never
 * the part that is dropped.
 */
object HeadTail {
    /** The share of the kept characters taken from the start of the text; the rest come from its end. */
    const val HEAD_SHARE = 0.3

    /** What stands where the middle of the text was cut out. */
    fun marker(omitted: Int): String = "\n[... $omitted characters cut from the middle; the start and the end are kept ...]\n"

    /**
     * [text] in at most [maxChars] characters: its start, [marker], its end. Text that fits is returned as it is.
     * With less room than the marker needs, only the end is kept (the end holds the error).
     */
    fun cut(text: String, maxChars: Int, headShare: Double = HEAD_SHARE): String = cut(text, maxChars, headShare) { marker(it.length) }

    /**
     * A document's head and tail ([cut]) with a marker that says a part of the FILE is left out and names the headings
     * ("# ...", Markdown) that were in it: the tail is not what follows the head. Bench p10, run 6: with the command-output
     * marker, a small model read Day 1's start and Day 2's end of plan.md as one day. The marker is at most about
     * [FILE_MARKER_MAX] characters.
     */
    fun cutFile(text: String, maxChars: Int, headShare: Double): String = cut(text, maxChars, headShare, ::fileMarker)

    /** What stands where the middle of a document was cut out ([cutFile]). */
    fun fileMarker(middle: String): String {
        val headings = middle.lineSequence().map { it.trim() }.filter { it.startsWith('#') }
            .map { it.trimStart('#').trim() }.filter { it.isNotEmpty() }.joinToString(" | ").take(HEADINGS_CHARS)
        return "\n… [middle of file left out: ${middle.length} characters" + (if (headings.isEmpty()) "" else "; headings in it: $headings") + "] …\n"
    }

    /** How many characters of left-out headings a document marker names. */
    private const val HEADINGS_CHARS = 80
    const val FILE_MARKER_MAX = 150

    /** [cut] with [marker] made from the left-out middle; [marker] of the whole text must be at least as long as of any part. */
    private fun cut(text: String, maxChars: Int, headShare: Double, marker: (String) -> String): String {
        if (text.length <= maxChars) return text
        val room = maxChars - marker(text).length
        if (room <= 0) return safeSuffix(text, maxChars.coerceAtLeast(0))
        var head = (room * headShare.coerceIn(0.0, 1.0)).toInt()
        var tailStart = text.length - (room - head)
        // A line break near either cut makes both pieces whole lines.
        text.lastIndexOf('\n', head - 1).takeIf { it >= 0 && it >= head / 2 }?.let { head = it }
        text.indexOf('\n', tailStart).takeIf { it in tailStart until tailStart + (text.length - tailStart) / 2 }?.let { tailStart = it + 1 }
        if (head > 0 && text[head - 1].isHighSurrogate()) head--
        if (tailStart < text.length && text[tailStart].isLowSurrogate()) tailStart++
        if (tailStart <= head) return text
        return text.substring(0, head) + marker(text.substring(head, tailStart)) + text.substring(tailStart)
    }

    private fun safeSuffix(text: String, chars: Int): String {
        var start = text.length - chars
        if (start < text.length && start > 0 && text[start].isLowSurrogate()) start++
        return text.substring(start.coerceIn(0, text.length))
    }
}
