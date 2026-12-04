package com.aicontrolcenter.framework.tools

import com.aicontrolcenter.core.llm.ToolCallRequest

/**
 * A tool call that was still being written when the model reached its output limit
 * ([ToolCallRequest.wasCutOff]). A model on this phone has a small limit and reaches it in the
 * middle of a long file. Such a call is never run and never shown to the owner as text: it is
 * answered with what happened and how to make the call fit, and the model goes on. When the next
 * call is cut short too, the run ends as cut off with no text, because what the model wrote before
 * its call ("I will write the file now.") is an announcement, not a result.
 */
internal object CutOffCalls {
    /** What the model is told about its call to [functionName]. */
    fun answer(functionName: String): String =
        "The call to $functionName was not run: it was cut off at your output limit before it was complete, so nothing was done. " +
            "Make the call again with less text in it. Send a long text in parts: a first part now, and the rest with further calls."

    /** After this many model calls in a row whose tool call was cut short, the run ends. */
    const val MAX_IN_A_ROW = 2

    /** What the owner reads when a run ended that way. */
    const val NOTICE = "Stopped: the model tried twice to use a tool with more text than it can write in one go, so the tool was not run."
}
