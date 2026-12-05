package com.aicontrolcenter.core.settings

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.OnPhoneAgentBefore
import com.aicontrolcenter.core.localbrain.OnPhoneLimits
import com.aicontrolcenter.core.localbrain.OnPhoneTeamState
import com.aicontrolcenter.core.usage.DailyLimits
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/** Framework-wide configuration and safety limits. Persisted locally; never leaves the device. */
@Serializable
data class FrameworkSettings(
    // --- privacy ---
    /** When on, no provider or tool that sends data off this device may be used. */
    val localOnlyMode: Boolean = false,
    /** Days of activity history to keep. 0 keeps everything. */
    val activityRetentionDays: Int = 30,

    // --- orchestration ---
    val directorAgentId: AgentId? = null,
    val maxConcurrentTasks: Int = 2,
    // Not used: there are no count or time limits on work for any team (the owner's decision of 5 December 2026). The
    // nine fields below are kept only so stored settings and backups still read; whatever they hold, the framework works
    // without a limit ([com.aicontrolcenter.core.tasks.ObjectiveLimits.NO_COUNT_LIMIT]) and no screen shows them. What
    // still stops work: the owner's Stop, Pause and Cancel, today's limits ([dailyLimits]) and the stuck-loop guards.
    val maxDelegationDepth: Int = 3,
    val maxTasksPerObjective: Int = 24,
    val maxMessagesPerObjective: Int = 200,
    val maxModelCallsPerTask: Int = 24,
    val maxToolCallsPerTask: Int = 40,
    val maxRevisionRounds: Int = 2,
    val maxTaskAttempts: Int = 2,
    val taskTimeoutMinutes: Int = 15,
    val objectiveTimeoutMinutes: Int = 90,
    /** How long an agent waits for the user to answer an approval before the action is refused. */
    val approvalTimeoutMinutes: Int = 30,
    /** Re-queue tasks that were running when the app was killed, instead of leaving them paused. */
    val autoResumeInterruptedTasks: Boolean = false,

    // --- phone operator master switches ---
    /** Master switch for every phone-operation tool. Off means no agent can touch the phone. */
    val operatorEnabled: Boolean = false,
    /** Separate switch for accessibility-driven UI operation. */
    val accessibilityOperatorEnabled: Boolean = false,

    // --- first-run bookkeeping ---
    val onboardingCompleted: Boolean = false,
    /** Version of the built-in starter content already applied; lets later versions add to it once. */
    val seedVersion: Int = 0,
    /** Version of the built-in memory content (the starter knowledge space) already applied. */
    val memorySeedVersion: Int = 0,

    // --- Phase 6 (section 4 of the plan). Added last, each with its default, so stored
    // settings without them read as before (the codec reads each field on its own). ---

    /** Keep the phone awake (partial wake lock) while agents work or are about to try again (rule 5). */
    val keepAwakeWhileAgentsWork: Boolean = true,
    /** Notify "Finished" or "Stopped" when an objective ends while the app is not on screen. */
    val notifyWhenWorkEnds: Boolean = true,
    /** Daily limit of model answers (Q2: 200). See [dailyLimits]. */
    val maxModelCallsPerDay: Int = DailyLimits.DEFAULT_MAX_CALLS,
    /** Daily limit of tokens (Q2: 500,000). */
    val maxTokensPerDay: Long = DailyLimits.DEFAULT_MAX_TOKENS,
    /** Daily limit of estimated cost in millionths of the price's currency (Q2: US$1.00), for models with a price; null: no money limit. */
    val maxSpendPerDayMicros: Long? = DailyLimits.DEFAULT_MAX_SPEND_MICROS,
    /** Agents may ask the owner questions while they work (Q3; Tier B: forced off if C1 is switched off). */
    val agentQuestionsEnabled: Boolean = true,
    /** How long a question waits for the owner before the agent decides itself, in minutes ([SettingsBounds.QUESTION_TIMEOUT_MINUTES]). */
    val ownerQuestionTimeoutMinutes: Int = 20,
    /** Days of usage history to keep: 90, 365, 730, or 0 for forever ([SettingsBounds.USAGE_RETENTION_DAYS]). */
    val usageRetentionDays: Int = 730,
    /** "Calm": nothing travels or pulses on screen (rule 17). */
    val calmMotion: Boolean = false,
    /** Master switch for routines (Q1, Appendix A, Tier B): off after installing. */
    val routinesEnabled: Boolean = false,
    /** Master switch for automatic folder pick-up (Q1, Appendix A, Tier B): off after installing. */
    val folderPickUpEnabled: Boolean = false,

    // --- On this phone: models that run on the phone itself ([OnPhoneLimits]). Added last, each with its default.
    // None of them is in the backup file (its settings are the allow-list `BackupSettings`), so a restore keeps what
    // is set on this phone. ---

    /** Not used: on-phone work has no time limit ([OnPhoneLimits.taskTimeoutMinutes]). Kept because it is stored. */
    val onPhoneTaskTimeoutMinutes: Int = OnPhoneLimits.DEFAULT_TASK_TIMEOUT_MINUTES,
    /** Not used: on-phone work has no time limit ([OnPhoneLimits.objectiveTimeoutMinutes]). Kept because it is stored. */
    val onPhoneObjectiveTimeoutMinutes: Int = OnPhoneLimits.DEFAULT_OBJECTIVE_TIMEOUT_MINUTES,
    /** Not used: no count of plan tasks for any model (the owner's decision of 5 December 2026). Kept because it is stored. */
    val onPhoneMaxPlanTasks: Int = OnPhoneLimits.DEFAULT_MAX_PLAN_TASKS,
    /** Not used: no count of revision rounds for any model (the owner's decision of 5 December 2026). Kept because it is stored. */
    val onPhoneMaxRevisionRounds: Int = OnPhoneLimits.DEFAULT_MAX_REVISION_ROUNDS,
    /** A team on this phone runs one task at a time. */
    val onPhoneOneTaskAtATime: Boolean = true,
    // The on-phone team's record ([onPhoneTeam]): `core.localbrain.OnPhoneTeam` writes these four, everyone else only reads them.
    /** The on-phone model every agent but the Reviewer uses; null: none chosen. */
    val onPhoneWorker: LocalModelId? = null,
    /** The on-phone model the Reviewer uses; null: none chosen. */
    val onPhoneChecker: LocalModelId? = null,
    /** True from "Use my on-phone team" until "Go back to my other models". */
    val onPhoneTeamInUse: Boolean = false,
    /** While the team is in use: what each agent used before, for going back. */
    val onPhoneTeamBefore: List<OnPhoneAgentBefore> = emptyList(),

    // --- Shell commands (owner decision of 5 December 2026). Added last, with its default, so settings stored before it
    // existed read as off. Not in the backup file (its settings are the allow-list `BackupSettings`), so a restore keeps
    // what is set on this phone. ---

    /**
     * "Ask me before each shell command": on, every shell or Termux command waits for the owner's yes; off (the default),
     * commands run without asking. Every other protection holds either way (local-only mode, the master switch, the
     * workspace, one command at a time, the time and size limits, Stop and the activity log).
     */
    val askBeforeEachShellCommand: Boolean = false,

    // --- Fact look-up (5 December 2026). Added last, with its default. Not in the backup file. ---

    /**
     * "Look facts up before a review": on (the default), the Reviewer names up to three facts of a result, the app
     * searches the web for them (Wikipedia, or Brave Search with the owner's key) and the fact check reads what was
     * found. Local-only mode blocks the searches either way.
     */
    val factLookup: Boolean = true,
) {
    /** Today's limits as the daily limiter applies them (rule 6). */
    val dailyLimits: DailyLimits get() = DailyLimits(maxModelCallsPerDay, maxTokensPerDay, maxSpendPerDayMicros)

    /** The limits for work done by a model on this phone, each inside the range the settings screen accepts. */
    val onPhoneLimits: OnPhoneLimits
        get() = OnPhoneLimits(
            taskTimeoutMinutes = onPhoneTaskTimeoutMinutes,
            objectiveTimeoutMinutes = onPhoneObjectiveTimeoutMinutes,
            maxPlanTasks = onPhoneMaxPlanTasks,
            maxRevisionRounds = onPhoneMaxRevisionRounds,
            oneTaskAtATime = onPhoneOneTaskAtATime,
        ).coerced()

    /** The on-phone team as it is stored: the owner's worker and checker, and what "Use my on-phone team" changed. */
    val onPhoneTeam: OnPhoneTeamState get() = OnPhoneTeamState(onPhoneWorker, onPhoneChecker, onPhoneTeamInUse, onPhoneTeamBefore)

    /** These settings with [team] as the stored on-phone team. */
    fun withOnPhoneTeam(team: OnPhoneTeamState): FrameworkSettings =
        copy(onPhoneWorker = team.worker, onPhoneChecker = team.checker, onPhoneTeamInUse = team.inUse, onPhoneTeamBefore = team.before)
}

/** What the owner's settings screens accept for the Phase 6 settings. */
object SettingsBounds {
    val QUESTION_TIMEOUT_MINUTES: IntRange = 5..240

    /** The retention choices offered; 0 keeps everything. */
    val USAGE_RETENTION_DAYS: List<Int> = listOf(90, 365, 730, 0)
}

/**
 * Reading the settings (Phase 6, K16, rule 3). Agent-facing code holds only this, through
 * [ReadOnlySettings]; only the owner's screens and start-up bookkeeping hold the writer
 * ([SettingsRepository]).
 */
interface SettingsView {
    val settings: Flow<FrameworkSettings>

    suspend fun get(): FrameworkSettings
}

/**
 * The settings store, which can also change them. Owner-only from Phase 6 on (rule 3): the
 * architecture tests forbid it, and its [update], anywhere an agent can reach.
 */
interface SettingsRepository : SettingsView {
    override val settings: Flow<FrameworkSettings>

    override suspend fun get(): FrameworkSettings

    /** Atomically applies [transform] and returns the new settings. */
    suspend fun update(transform: (FrameworkSettings) -> FrameworkSettings): FrameworkSettings
}

/**
 * A read-only view of [source]: the only settings object agent-facing code may hold (rule 3).
 * It cannot be cast to a writer, and it offers no way to change anything, whatever [source] is.
 * The app's architecture test lists it among the views it does not walk into.
 */
class ReadOnlySettings(private val source: SettingsView) : SettingsView {
    override val settings: Flow<FrameworkSettings> get() = source.settings

    override suspend fun get(): FrameworkSettings = source.get()
}
