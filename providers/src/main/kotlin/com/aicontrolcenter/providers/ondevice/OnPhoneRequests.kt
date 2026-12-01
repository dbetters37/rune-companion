package com.aicontrolcenter.providers.ondevice

import com.aicontrolcenter.core.llm.ChatRequest
import com.aicontrolcenter.core.localbrain.LocalModelSettings
import com.aicontrolcenter.providers.openai.EngineSettings

/**
 * What a request to a model on this phone is given on its way out. A small model on a phone is
 * slow, thinks by default for as long as it likes, and its engine refuses some combinations a
 * cloud service accepts; all three are settled here, in one place, for every call.
 *
 *  - AN ANSWER CAP on every request (`max_tokens`): the model's own cap
 *    ([LocalModelSettings.answerCap]), or less when the agent asks for less. Without one a model that
 *    does not stop writes until its window is full. Thinking counts against it.
 *  - A THINKING BUDGET by the kind of call, told from the request's shape:
 *     - a call that offers tools is a step of work (pick a tool, fill in its arguments): [TOOL_TURN];
 *     - a call that asks for one JSON object and offers no tools is a plan, a review or the
 *       Director's decision, where a moment of thought decides the quality: [STRUCTURED];
 *     - any other call writes prose (a result, the final document, a chat answer): [WRITING].
 *    The model's own setting ([LocalModelSettings.thinkingBudget]) is an upper bound for all three, so
 *    0 there switches thinking off for that model.
 *  - JSON MODE ONLY WITHOUT TOOLS: the engine answers HTTP 400 to `response_format` together with
 *    `tools` (measured). A call that offers tools is sent without it; the brief asks for JSON in
 *    words as well, and the app's reader accepts JSON inside prose or a code fence.
 *
 * The numbers were chosen on the build machine with the two default models (2026-12-01): without a
 * budget the worker thought for 9,400 characters on a plan and never answered; with [STRUCTURED]
 * it answered in valid JSON. They are not tuned on a phone.
 */
internal object OnPhoneRequests {
    /** Thinking on a call that offers tools: enough to choose the tool, little enough that a step stays quick. */
    const val TOOL_TURN: Int = 128

    /** Thinking on a plan, a review or a decision (one JSON object, no tools). */
    const val STRUCTURED: Int = 512

    /** Thinking before prose. */
    const val WRITING: Int = 256

    /** The kind of call a request is, as far as the engine's settings go. */
    enum class Kind { TOOL_TURN, STRUCTURED, WRITING }

    fun kindOf(request: ChatRequest): Kind = when {
        request.tools.isNotEmpty() -> Kind.TOOL_TURN
        request.jsonOutput -> Kind.STRUCTURED
        else -> Kind.WRITING
    }

    /** The thinking budget of [request] for a model run with [settings]. */
    fun thinkingBudget(request: ChatRequest, settings: LocalModelSettings): Int {
        val byKind = when (kindOf(request)) {
            Kind.TOOL_TURN -> TOOL_TURN
            Kind.STRUCTURED -> STRUCTURED
            Kind.WRITING -> WRITING
        }
        return minOf(byKind, settings.thinkingBudget ?: Int.MAX_VALUE).coerceAtLeast(0)
    }

    /** [request] as it is sent to the engine of a model run with [settings]: capped, and JSON mode only without tools. */
    fun shaped(request: ChatRequest, settings: LocalModelSettings): ChatRequest = request.copy(
        maxOutputTokens = minOf(request.maxOutputTokens?.takeIf { it > 0 } ?: settings.answerCap, settings.answerCap),
        jsonOutput = request.jsonOutput && request.tools.isEmpty(),
    )

    /** What the engine is told beyond the protocol for [request]. */
    fun engineSettings(request: ChatRequest, settings: LocalModelSettings): EngineSettings =
        EngineSettings(thinkingBudgetTokens = thinkingBudget(request, settings))
}
