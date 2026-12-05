package com.aicontrolcenter.app.ui.settings

import com.aicontrolcenter.core.settings.FrameworkSettings

/**
 * The numbers of [FrameworkSettings] the owner can still change, each with the range the settings
 * screen allows and a one-line explanation. Declared as data so the screen, the view model and the
 * tests all share one definition of what is adjustable and how far.
 *
 * There are no count or time limits on work any more (the owner's decision of 5 December 2026):
 * tasks and messages per objective, model and tool calls per task, revision rounds, attempts,
 * delegation depth and the task and objective time-outs are gone from this list. Their stored
 * values are still read from older settings and backups, and are not used.
 *
 * @param unit shown after the number ("min"), or null for plain counts.
 */
enum class OrchestrationLimit(
    val title: String,
    val description: String,
    val range: IntRange,
    val step: Int = 1,
    val unit: String? = null,
    private val read: (FrameworkSettings) -> Int,
    private val write: (FrameworkSettings, Int) -> FrameworkSettings,
) {
    MAX_CONCURRENT_TASKS(
        "Tasks at once", "How many tasks may run at the same time.", 1..8,
        read = { it.maxConcurrentTasks }, write = { s, v -> s.copy(maxConcurrentTasks = v) },
    ),
    APPROVAL_TIMEOUT_MINUTES(
        "Approval time-out", "How long an agent waits for your answer before the action is refused.", 5..240, step = 5, unit = "min",
        read = { it.approvalTimeoutMinutes }, write = { s, v -> s.copy(approvalTimeoutMinutes = v) },
    ),
    ;

    fun valueIn(settings: FrameworkSettings): Int = read(settings)

    /** Returns [settings] with this limit set to [value], forced into [range]. */
    fun applyTo(settings: FrameworkSettings, value: Int): FrameworkSettings =
        write(settings, value.coerceIn(range.first, range.last))

    fun format(value: Int): String = if (unit == null) value.toString() else "$value $unit"
}

/** The retention periods offered for the activity log. Zero keeps everything. */
val ActivityRetentionChoices: List<Int> = listOf(7, 30, 90, 365, 0)

fun retentionLabel(days: Int): String = when (days) {
    0 -> "Keep everything"
    1 -> "1 day"
    365 -> "1 year"
    else -> "$days days"
}
