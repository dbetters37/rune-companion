package com.aicontrolcenter.framework.agents

import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.llm.ToolDefinition
import com.aicontrolcenter.core.operator.HeadTail
import com.aicontrolcenter.core.registry.ProviderKind
import com.aicontrolcenter.framework.llm.TokenEstimator
import java.util.IdentityHashMap
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Keeps what one run sends inside what its model can keep in mind at once. Used for models on this
 * phone only: their window is stated and true, and it is small, so one large file or web page read
 * by a tool would otherwise make the next call fail as too long, which ends the step.
 *
 *  0. Once the request takes more than half the room, the text of OLDER write and edit calls that a later call to the same
 *     file replaced (and of older inline code that a later run of a revised version replaced) is put as a short stub ([OlderWrites]):
 *     "[wrote notes.txt, 2,340 chars]". The file holds the newer text, so the older copy is out of date as well as long.
 *     The newest call for each file, and every call of the newest turn, stay whole. Below half the room nothing is
 *     changed, so the engine does not read the start of the request again for a few hundred tokens.
 * When a request would not fit [windowTokens] less [replyRoomTokens]:
 *  1. Going from the oldest message on (never the newest turn: the model has not read its results yet), each tool result
 *     is left out, replaced by one line saying which tool's result it was and how long ([leftOut]), and each call's long
 *     written text is put as a stub ([OlderWrites]), until it fits.
 *  2. If that is not enough, the newest results are cut to share the room that is left, each with a
 *     note saying how much is missing ([cutNote]). Command and console output keeps its start AND its end
 *     ([HeadTail]): a traceback ends with the real error.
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

    /** How many results were left out, how many were cut, and how many calls' written text was stubbed, so far in this run. */
    var leftOutCount = 0
        private set
    var cutCount = 0
        private set
    var stubbedCount = 0
        private set

    fun fit(messages: List<ChatMessage>, tools: List<ToolDefinition>): List<ChatMessage> {
        val room = windowTokens - replyRoomTokens
        val current = messages.mapTo(ArrayList(messages.size)) { shortened[it] ?: it }
        var size = TokenEstimator.tokens(current, tools)
        val newestTurn = current.indexOfLast { it.role == ChatRole.ASSISTANT }
        if (size > room / 2) {
            for ((i, ids) in OlderWrites.superseded(current, newestTurn)) {
                val replacement = OlderWrites.stub(current[i], ids) ?: continue
                size += TokenEstimator.tokens(replacement) - TokenEstimator.tokens(current[i])
                shortened[messages[i]] = replacement
                current[i] = replacement
                stubbedCount++
            }
        }
        if (size <= room) return current
        for (i in 0 until newestTurn.coerceAtLeast(0)) {
            val message = current[i]
            val replacement = if (message.role == ChatRole.ASSISTANT) {
                OlderWrites.stub(message, null)?.also { stubbedCount++ } ?: continue
            } else {
                val result = message.toolResult?.takeIf { message.role == ChatRole.TOOL } ?: continue
                val note = leftOut(result.toolName, result.content.length)
                if (result.content.length <= note.length || result.content.startsWith(LEFT_OUT_OPEN)) continue
                leftOutCount++
                message.copy(toolResult = result.copy(content = note))
            }
            size += TokenEstimator.tokens(replacement) - TokenEstimator.tokens(message)
            shortened[messages[i]] = replacement
            current[i] = replacement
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
            val content = if (CommandOutput.looksLike(result.toolName, result.content)) cutHeadTail(result.content, share) else cut(result.content, share)
            val replacement = message.copy(toolResult = result.copy(content = content))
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

        /** Command or console output in about [maxTokens] tokens: its start and its end ([HeadTail]), where the error is. */
        fun cutHeadTail(text: String, maxTokens: Int): String {
            var chars = (maxTokens * CHARS_PER_TOKEN).coerceIn(0, text.length)
            var kept = HeadTail.cut(text, chars)
            // Characters outside Latin text count as a token each: shorten until the estimate agrees.
            while (chars > 0 && TokenEstimator.tokens(kept) > maxTokens) {
                chars -= (chars / 8).coerceAtLeast(1)
                kept = HeadTail.cut(text, chars)
            }
            return kept
        }
    }
}

/** Whether a tool result is command or console output, whose end matters most (a traceback ends with the error). */
internal object CommandOutput {
    /** The tools that run code or commands and answer with their output. */
    val TOOLS = setOf("scripts_run_js", "scripts_run_shell", "termux_run")

    fun looksLike(toolName: String, content: String): Boolean =
        toolName in TOOLS || "Traceback (most recent call last)" in content || "\n--- errors ---\n" in content
}

/**
 * The long text a model wrote into its own tool calls (a whole file for `workspace_write`, a program for `scripts_run_js`),
 * as a short stub in the copy the model reads: "[wrote notes.txt, 2,340 chars]". The text is in the file (or was run), and
 * the result of the call says what happened, so the model loses nothing it cannot read again; a small model's window keeps
 * room for the work. The stored transcript keeps every call whole.
 *
 * Only calls whose message the provider rebuilds from the app's own fields are changed: a message carrying the provider's
 * own record of its calls (providers that replay their own turn, or an OpenAI-compatible turn with extra fields per call)
 * is sent back unchanged, as those providers require ([canRewrite]).
 */
internal object OlderWrites {
    /** A written text shorter than this stays: its stub would not save much. */
    const val MIN_CHARS = 200

    private enum class Kind(val noun: String) { WRITE("wrote"), APPEND("appended to"), EDIT("edit of"), CODE("code run"), COMMAND("command run") }

    private val KINDS = mapOf(
        "workspace_write" to Kind.WRITE, "folders_write" to Kind.WRITE,
        "workspace_append" to Kind.APPEND,
        "workspace_replace_text" to Kind.EDIT, "workspace_edit" to Kind.EDIT,
        "scripts_run_js" to Kind.CODE,
        "scripts_run_shell" to Kind.COMMAND, "termux_run" to Kind.COMMAND,
    )

    /** Whether [call] writes text the model sent whole: a file write or edit, code or a command run. */
    fun isWrite(call: ToolCallRequest): Boolean = call.name in KINDS

    /**
     * What [call] writes to: a later call to the same target makes it out of date. A code or command run has none: its
     * code may be the only copy of a program (review of 7 December 2026), so only a later run of a revised version of it
     * makes it out of date ([revises]).
     */
    private fun target(call: ToolCallRequest): String? {
        val kind = KINDS[call.name] ?: return null
        return when (kind) {
            Kind.CODE, Kind.COMMAND -> null
            else -> {
                val path = string(call.arguments, "path") ?: return null
                val where = if (call.name.startsWith("folders_")) "folder:" + string(call.arguments, "folder").orEmpty() + ":" else "workspace:"
                where + path.trim().trimStart('/')
            }
        }
    }

    /** The code or command [call] sent inline (not a file it ran), or null. */
    private fun inlineCode(call: ToolCallRequest): String? {
        val kind = KINDS[call.name] ?: return null
        if (kind != Kind.CODE && kind != Kind.COMMAND) return null
        return string(call.arguments, "code") ?: string(call.arguments, "command")
    }

    private fun codeLines(code: String): Set<String> = code.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** A run of [newer] is a revised version of [older]: it keeps at least half of [older]'s lines. */
    private fun revises(older: Set<String>, newer: Set<String>): Boolean =
        older.isNotEmpty() && older.count { it in newer } * 2 >= older.size

    /**
     * The calls of the messages before [before] that a later call (in any message, the newest turn included) made out of
     * date, by message index: their ids. A write is out of date after a later write to the same file; inline code after a
     * later run of the same tool with a revised version of it.
     */
    fun superseded(messages: List<ChatMessage>, before: Int): Map<Int, Set<String>> {
        val latest = HashMap<String, Pair<Int, String>>()
        val runs = HashMap<String, MutableList<Triple<Int, String, Set<String>>>>()
        val out = LinkedHashMap<Int, MutableSet<String>>()
        for ((index, message) in messages.withIndex()) {
            if (message.role != ChatRole.ASSISTANT) continue
            for (call in message.toolCalls) {
                inlineCode(call)?.let { code ->
                    val lines = codeLines(code)
                    val earlier = runs.getOrPut(call.name) { ArrayList() }
                    earlier.removeAll { (i, id, old) ->
                        revises(old, lines).also { if (it && i < before) out.getOrPut(i) { LinkedHashSet() } += id }
                    }
                    earlier += Triple(index, call.id, lines)
                }
                val target = target(call) ?: continue
                latest.put(target, index to call.id)?.let { (i, id) -> if (i < before) out.getOrPut(i) { LinkedHashSet() } += id }
            }
        }
        return out
    }

    /**
     * [message] with the long written text of its calls (only those in [callIds], or all when null) as stubs, or null when
     * nothing changes: no such call, nothing long, or a message the provider must get back unchanged ([canRewrite]).
     * Inline code is stubbed only when named in [callIds] (a revised version ran later): it may be the program's only copy.
     */
    fun stub(message: ChatMessage, callIds: Set<String>?): ChatMessage? {
        if (message.role != ChatRole.ASSISTANT || !canRewrite(message)) return null
        var changed = false
        val calls = message.toolCalls.map { call ->
            val kind = KINDS[call.name]
            if (kind == null || (callIds != null && call.id !in callIds)) return@map call
            if (callIds == null && inlineCode(call) != null) return@map call
            val stubbed = stubbed(call, kind) ?: return@map call
            changed = true
            stubbed
        }
        return if (changed) message.copy(toolCalls = calls) else null
    }

    private fun stubbed(call: ToolCallRequest, kind: Kind): ToolCallRequest? {
        val path = string(call.arguments, "path")?.trim()
        var changed = false
        val arguments = call.arguments.mapValues { (name, value) ->
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            val long = if (text != null) text.length else value.toString().length.takeIf { value !is JsonPrimitive } ?: 0
            if (name == "path" || name == "folder" || long < MIN_CHARS) return@mapValues value
            changed = true
            JsonPrimitive(stubText(kind, path, long))
        }
        return if (changed) call.copy(arguments = JsonObject(arguments)) else null
    }

    /** "[wrote notes.txt, 2,340 chars]", "[code run, 1,200 chars]": what stands for [chars] of text the model sent earlier. */
    fun stubText(kindNoun: String, path: String?, chars: Int): String =
        "[" + kindNoun + (if (path.isNullOrBlank()) "" else " $path") + ", " + String.format(Locale.US, "%,d", chars) + " chars]"

    private fun stubText(kind: Kind, path: String?, chars: Int): String =
        stubText(kind.noun, path.takeIf { kind != Kind.CODE && kind != Kind.COMMAND }, chars)

    /**
     * Whether the provider rebuilds [message] from the app's fields: no record of its own, or an OpenAI-compatible record
     * without its own copy of the calls (reasoning text only), which the adapter sends next to the app's calls.
     */
    fun canRewrite(message: ChatMessage): Boolean {
        val data = message.providerData ?: return true
        return data.kind == ProviderKind.OPENAI_COMPATIBLE && (data.payload as? JsonObject)?.containsKey("tool_calls") == false
    }

    private fun string(arguments: JsonObject, name: String): String? = (arguments[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
