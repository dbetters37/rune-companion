package com.aicontrolcenter.framework.agents

import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.ToolDefinition
import com.aicontrolcenter.framework.llm.TokenEstimator
import java.util.IdentityHashMap

/**
 * Keeps what one run sends inside what its model can keep in mind at once. Used for models on this
 * phone only: their window is stated and true, and it is small, so one large file or web page read
 * by a tool would otherwise make the next call fail as too long, which ends the step.
 *
 * When a request would not fit [windowTokens] less [replyRoomTokens]:
 *  1. The OLDEST tool results are left out first, each replaced by one line saying which tool's
 *     result it was and how long ([leftOut]). Never those of the newest turn: the model has not
 *     read them yet.
 *  2. If that is not enough, the newest results are cut to share the room that is left, each with a
 *     note saying how much is missing ([cutNote]).
 * What the owner sees and what is stored stay whole: only the copy the model reads is shortened.
 * A decision is kept for the rest of the run, so the start of the request stays the same from call
 * to call and the engine does not read it again. When even that does not fit, the request is sent as
 * it is and the engine's own "too long" answer ends the step, as before.
 *
 * Sizes are the app's estimate ([TokenEstimator]); the window the registry states for an on-phone
 * model is already lower than the engine's real one by the margin that estimate is off by.
 */
internal class WindowFit(private val windowTokens: Int, private val replyRoomTokens: Int) {
    /** The shortened copy of each message this run decided to shorten, by the message it replaces. */
    private val shortened = IdentityHashMap<ChatMessage, ChatMessage>()

    /** How many results were left out, and how many were cut, so far in this run. */
    var leftOutCount = 0
        private set
    var cutCount = 0
        private set

    fun fit(messages: List<ChatMessage>, tools: List<ToolDefinition>): List<ChatMessage> {
        val room = windowTokens - replyRoomTokens
        val current = messages.mapTo(ArrayList(messages.size)) { shortened[it] ?: it }
        var size = TokenEstimator.tokens(current, tools)
        if (size <= room) return current
        val newestTurn = current.indexOfLast { it.role == ChatRole.ASSISTANT }
        for (i in 0 until newestTurn.coerceAtLeast(0)) {
            val message = current[i]
            val result = message.toolResult?.takeIf { message.role == ChatRole.TOOL } ?: continue
            val note = leftOut(result.toolName, result.content.length)
            if (result.content.length <= note.length || result.content.startsWith(LEFT_OUT_OPEN)) continue
            val replacement = message.copy(toolResult = result.copy(content = note))
            size += TokenEstimator.tokens(replacement) - TokenEstimator.tokens(message)
            shortened[messages[i]] = replacement
            current[i] = replacement
            leftOutCount++
            if (size <= room) return current
        }
        // The newest results share what is left.
        val newest = (newestTurn + 1 until current.size).filter { current[it].role == ChatRole.TOOL && current[it].toolResult != null }
        if (newest.isEmpty()) return current
        val others = size - newest.sumOf { TokenEstimator.tokens(current[it].toolResult!!.content) }
        val share = (room - others) / newest.size
        if (share < MIN_RESULT_TOKENS) return current
        for (i in newest) {
            val message = current[i]
            val result = message.toolResult!!
            if (TokenEstimator.tokens(result.content) <= share) continue
            val replacement = message.copy(toolResult = result.copy(content = cut(result.content, share)))
            shortened[messages[i]] = replacement
            current[i] = replacement
            cutCount++
        }
        return current
    }

    companion object {
        /** A result is not cut below this: less would be a note and nothing else. */
        const val MIN_RESULT_TOKENS = 120

        private const val LEFT_OUT_OPEN = "[Left out to make room:"
        private const val CHARS_PER_TOKEN = 4

        /** What stands in for an older tool result that was left out. */
        fun leftOut(toolName: String, characters: Int): String {
            val what = if (toolName.isBlank()) "an earlier tool result" else "the result of $toolName"
            return "$LEFT_OUT_OPEN $what, $characters characters. It was read earlier in this task; call the tool again if you still need it.]"
        }

        /** What follows a tool result that was cut to fit. */
        fun cutNote(omitted: Int): String =
            "[cut: $omitted more characters did not fit what this model can keep in mind at once. Ask for a smaller part if you need the rest.]"

        /** [text] in about [maxTokens] tokens: its beginning, then [cutNote]. */
        fun cut(text: String, maxTokens: Int): String {
            var end = ((maxTokens - TokenEstimator.tokens(cutNote(text.length))) * CHARS_PER_TOKEN).coerceIn(0, text.length)
            // Characters outside Latin text count as a token each: shorten until the estimate agrees.
            while (end > 0 && TokenEstimator.tokens(text.substring(0, end)) + TokenEstimator.tokens(cutNote(text.length - end)) > maxTokens) end -= (end / 8).coerceAtLeast(1)
            if (end > 0 && end < text.length && text[end - 1].isHighSurrogate()) end--
            val kept = text.substring(0, end).trimEnd()
            return if (kept.isEmpty()) cutNote(text.length) else "$kept\n${cutNote(text.length - kept.length)}"
        }
    }
}
