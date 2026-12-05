package com.aicontrolcenter.core.localbrain

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.ModelId
import com.aicontrolcenter.core.ProviderId
import com.aicontrolcenter.core.agents.AgentKind
import com.aicontrolcenter.core.agents.AgentProfile
import com.aicontrolcenter.core.llm.RemoteModel
import com.aicontrolcenter.core.operator.OwnerResult
import com.aicontrolcenter.core.registry.Locality
import com.aicontrolcenter.core.registry.ModelCapabilities
import com.aicontrolcenter.core.registry.ModelDescriptor
import com.aicontrolcenter.core.registry.ModelProvider
import com.aicontrolcenter.core.registry.ModelSource
import com.aicontrolcenter.core.registry.ModelStatus
import com.aicontrolcenter.core.registry.ProviderKind
import com.aicontrolcenter.core.settings.FrameworkSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.Serializable

/*
 * How the on-phone models meet the rest of the app: their records in the registry, the limits that
 * hold for work done by them, and the on-phone team (which model is the worker, which the checker,
 * and giving them to the agents).
 */

/**
 * The on-phone models in the registry. There is one provider record of kind
 * [ProviderKind.ON_DEVICE] with a fixed id, made when the first model file is installed, and one
 * model record per installed file. Everything here is pure, so the side that writes the records
 * ([OnPhoneTeam]) and the side that lists them (the ON_DEVICE provider) cannot disagree.
 */
object OnPhoneModels {
    /** Fixed, so the record is recognised on every start and after a restore. */
    val PROVIDER_ID: ProviderId = ProviderId("prv_on_phone")

    const val PROVIDER_NAME: String = LocalBrainTexts.TITLE

    /** "Is this model on the phone": true for a provider whose models run on this phone itself. Null (not registered) is false. */
    fun isOnPhone(provider: ModelProvider?): Boolean = provider?.kind == ProviderKind.ON_DEVICE

    /**
     * "What are the on-phone limits": the limits that hold for work done by [provider]'s models, or null for a
     * provider that is not on this phone (the general limits of [settings] hold).
     */
    fun limitsFor(provider: ModelProvider?, settings: FrameworkSettings): OnPhoneLimits? = if (isOnPhone(provider)) settings.onPhoneLimits else null

    /** The provider record. Its models run in this app's own engine: no address, no key, nothing leaves the phone. */
    fun provider(now: Long): ModelProvider = ModelProvider(
        id = PROVIDER_ID, name = PROVIDER_NAME, kind = ProviderKind.ON_DEVICE, locality = Locality.ON_DEVICE, createdAt = now, updatedAt = now,
    )

    /**
     * The registry id of an on-phone model. Made from its own id, so the same file gets the same registry id on every
     * phone: after a restore on a new phone the agents' models fit again once the file is downloaded again.
     */
    fun modelId(id: LocalModelId): ModelId = ModelId(MODEL_ID_PREFIX + id.value)

    private const val MODEL_ID_PREFIX = "mdl_phone_"

    /** True for the registry id of an on-phone model ([modelId]), known from the id alone. */
    fun isOnPhoneId(id: ModelId?): Boolean = id != null && id.value.startsWith(MODEL_ID_PREFIX)

    /** The on-phone id of a registry model of this provider (its wire name), or null for any other model. */
    fun localId(model: ModelDescriptor): LocalModelId? = if (model.providerId == PROVIDER_ID) LocalModelId(model.modelName) else null

    /**
     * What the registry states the model can do: stated, never guessed from its name. The window is the one the app
     * is told ([LocalModelSettings.toldWindow]); the output limit is the engine's answer cap.
     */
    fun capabilities(settings: LocalModelSettings): ModelCapabilities = ModelCapabilities(
        chat = true,
        toolCalling = settings.toolCalling,
        vision = false,
        streaming = true,
        // The engine writes JSON on request, but refuses the request when it also offers tools: the provider asks for JSON
        // only on calls that carry none.
        jsonOutput = true,
        contextWindow = settings.toldWindow,
        maxOutputTokens = settings.answerCap,
    )

    /**
     * The registry record of an installed file: wire name = the on-phone id, source [ModelSource.IMPORTED_FILE], the
     * file's path and size, stated capabilities, available. [existing] is the record the registry already has for it:
     * the owner's display name, notes and on/off switch and its creation time are kept.
     */
    fun descriptor(installed: InstalledLocalModel, now: Long, existing: ModelDescriptor? = null): ModelDescriptor = ModelDescriptor(
        id = modelId(installed.id),
        providerId = PROVIDER_ID,
        modelName = installed.id.value,
        displayName = existing?.displayName ?: installed.title,
        capabilities = capabilities(installed.settings),
        source = ModelSource.IMPORTED_FILE,
        localPath = installed.path,
        sizeBytes = installed.totalBytes,
        enabled = existing?.enabled ?: true,
        status = ModelStatus.AVAILABLE,
        notes = existing?.notes ?: "",
        createdAt = existing?.createdAt ?: now,
        updatedAt = now,
    )

    /** The record of a file that is no longer on the phone: kept, marked unavailable, so its agents can say why they cannot run. */
    fun missing(existing: ModelDescriptor, now: Long): ModelDescriptor =
        if (existing.status == ModelStatus.UNAVAILABLE) existing else existing.copy(status = ModelStatus.UNAVAILABLE, updatedAt = now)

    /** The same model as the provider's listing reports it. */
    fun remoteModel(installed: InstalledLocalModel): RemoteModel = RemoteModel(
        name = installed.id.value,
        displayName = installed.title,
        capabilities = capabilities(installed.settings),
        ownedBy = PROVIDER_NAME,
        sizeBytes = installed.totalBytes,
    )
}

/**
 * The limits for work done by a model on this phone (owner settings, stored in [FrameworkSettings]
 * as `onPhone…`). Such a model is slow, not stuck: a task may take an hour where a cloud model's
 * may take minutes, and the phone answers one request at a time. They hold wherever the model in
 * use is on the phone ([OnPhoneModels.isOnPhone]), whether the owner gave it to one agent or to the
 * whole team; there is no separate switch. On-phone work has NO time or count limit (the owner's
 * decisions of 2026-12-04 and 2026-12-05): the time fields, [maxPlanTasks] and [maxRevisionRounds]
 * are stored but not used; the stuck-loop guard and the owner's Stop end work that goes nowhere.
 * Only [oneTaskAtATime] is used.
 */
data class OnPhoneLimits(
    /**
     * Not used: on-phone work has no time limit (the owner's decision of 2026-12-04). Kept only because it is stored;
     * no screen shows it and the framework never reads it.
     */
    val taskTimeoutMinutes: Int = DEFAULT_TASK_TIMEOUT_MINUTES,
    /**
     * Not used: on-phone work has no time limit (the owner's decision of 2026-12-04). Kept only because it is stored;
     * no screen shows it and the framework never reads it.
     */
    val objectiveTimeoutMinutes: Int = DEFAULT_OBJECTIVE_TIMEOUT_MINUTES,
    /** Not used (the owner's decision of 2026-12-05): no count of plan tasks; the on-phone brief asks for as few as possible. */
    val maxPlanTasks: Int = DEFAULT_MAX_PLAN_TASKS,
    /** Not used (the owner's decision of 2026-12-05): no count of revision rounds. */
    val maxRevisionRounds: Int = DEFAULT_MAX_REVISION_ROUNDS,
    /** One task at a time: the phone runs one generation at a time anyway, and a second task would only wait and time out. */
    val oneTaskAtATime: Boolean = true,
) {
    /** The same limits, each brought into the range the settings screen accepts. */
    fun coerced(): OnPhoneLimits = copy(
        taskTimeoutMinutes = taskTimeoutMinutes.coerceIn(TASK_TIMEOUT_MINUTES),
        objectiveTimeoutMinutes = objectiveTimeoutMinutes.coerceIn(OBJECTIVE_TIMEOUT_MINUTES),
        maxPlanTasks = maxPlanTasks.coerceIn(MAX_PLAN_TASKS),
        maxRevisionRounds = maxRevisionRounds.coerceIn(MAX_REVISION_ROUNDS),
    )

    companion object {
        const val DEFAULT_TASK_TIMEOUT_MINUTES: Int = 60
        const val DEFAULT_OBJECTIVE_TIMEOUT_MINUTES: Int = 8 * 60
        const val DEFAULT_MAX_PLAN_TASKS: Int = 5
        const val DEFAULT_MAX_REVISION_ROUNDS: Int = 1

        /** What the settings screen accepts. */
        val TASK_TIMEOUT_MINUTES: IntRange = 10..480
        val OBJECTIVE_TIMEOUT_MINUTES: IntRange = 60..(48 * 60)
        val MAX_PLAN_TASKS: IntRange = 1..12
        val MAX_REVISION_ROUNDS: IntRange = 0..3
    }
}

/** What an agent used before the on-phone team took it over, kept so "Go back to my other models" can return it. */
@Serializable
data class OnPhoneAgentBefore(
    val agentId: AgentId,
    /** Null: it had no model. */
    val modelId: ModelId? = null,
    val fallbackModelIds: List<ModelId> = emptyList(),
)

/**
 * The on-phone team as it is stored: the owner's choice of worker and checker, and what "Use my
 * on-phone team" changed. It is kept in the settings ([FrameworkSettings.onPhoneTeam] reads it,
 * [FrameworkSettings.withOnPhoneTeam] writes it; like every on-phone setting it is not in the
 * backup file).
 */
data class OnPhoneTeamState(
    /** The model every agent but the Reviewer uses. Null: none chosen yet. */
    val worker: LocalModelId? = null,
    /** The model the Reviewer uses. Null: none chosen; the Reviewer then gets the worker, and reviews say "same model". */
    val checker: LocalModelId? = null,
    /** True from "Use my on-phone team" until "Go back to my other models". */
    val inUse: Boolean = false,
    /** While [inUse]: every agent the team took over, with what it used before. */
    val before: List<OnPhoneAgentBefore> = emptyList(),
) {
    fun modelFor(role: OnPhoneRole): LocalModelId? = when (role) {
        OnPhoneRole.WORKER -> worker
        OnPhoneRole.CHECKER -> checker
    }

    /** The roles [id] has, for its row on the screen. */
    fun rolesOf(id: LocalModelId): Set<OnPhoneRole> = OnPhoneRole.entries.filterTo(LinkedHashSet()) { modelFor(it) == id }
}

/** What "Use my on-phone team" or "Go back to my other models" did, for the screen's one-line answer. */
data class OnPhoneTeamChange(
    val state: OnPhoneTeamState,
    /** Agents whose model was changed by this call. */
    val agentsChanged: Int,
    /**
     * Agents left as they were, each with the reason in plain words: on going back, one whose model the owner had
     * changed by hand since, or whose earlier model no longer exists.
     */
    val leftAlone: List<String> = emptyList(),
    /** True when the Reviewer got the worker's model because no checker is chosen or its file is missing. */
    val checkerIsWorker: Boolean = false,
)

/** One agent's new model, as [OnPhoneTeamRules] worked it out. */
data class OnPhoneAssignment(
    val agentId: AgentId,
    /** Null: the agent is left without a model. */
    val modelId: ModelId?,
    val fallbackModelIds: List<ModelId> = emptyList(),
)

/** What an owner's choice changes: the agents to change, the team to store afterwards, and what to tell the owner. */
data class OnPhoneTeamPlan(
    /** Only agents whose model or fallback models really change. */
    val assignments: List<OnPhoneAssignment>,
    val state: OnPhoneTeamState,
    val leftAlone: List<String> = emptyList(),
    val checkerIsWorker: Boolean = false,
) {
    fun toChange(): OnPhoneTeamChange = OnPhoneTeamChange(state, assignments.size, leftAlone, checkerIsWorker)
}

/**
 * The rules of the on-phone team as pure functions: an implementation of [OnPhoneTeam] reads the
 * agents and the installed files, asks here, applies the assignments (through the agent manager, so
 * each is validated and logged) and stores the state. The fake does the same without the agents.
 */
object OnPhoneTeamRules {
    const val NO_WORKER: String = "Choose a worker first: download a model and tap \"Use as worker\"."
    const val WORKER_FILE_MISSING: String = "The worker's model file is not on this phone any more. Download it again, or choose another worker."
    const val FILE_NOT_INSTALLED: String = "That model's file is not on this phone."
    const val NOT_IN_USE: String = "Your on-phone team is not in use."
    const val WORKER_NEEDED_WHILE_IN_USE: String =
        "Your on-phone team is in use and needs a worker. Choose another worker, or go back to your other models first."

    /** "Use as worker" / "Use as checker" ([OnPhoneTeam.setRole]); [installed] are the ids of the files on the phone. */
    fun setRole(state: OnPhoneTeamState, role: OnPhoneRole, id: LocalModelId?, installed: Set<LocalModelId>): OwnerResult<OnPhoneTeamState> {
        if (id != null && id !in installed) return OwnerResult.Refused(FILE_NOT_INSTALLED)
        if (id == null && role == OnPhoneRole.WORKER && state.inUse) return OwnerResult.Refused(WORKER_NEEDED_WHILE_IN_USE)
        return OwnerResult.Done(
            when (role) {
                OnPhoneRole.WORKER -> state.copy(worker = id)
                OnPhoneRole.CHECKER -> state.copy(checker = id)
            },
        )
    }

    /** The team after the installed files changed: a role whose file is gone is cleared. */
    fun afterInstalledChanged(state: OnPhoneTeamState, installed: Set<LocalModelId>): OnPhoneTeamState = state.copy(
        worker = state.worker?.takeIf { it in installed },
        checker = state.checker?.takeIf { it in installed },
    )

    /** "Use my on-phone team" ([OnPhoneTeam.use]) over every agent there is, enabled or not. */
    fun use(state: OnPhoneTeamState, agents: List<AgentProfile>, installed: Set<LocalModelId>): OwnerResult<OnPhoneTeamPlan> {
        val worker = state.worker ?: return OwnerResult.Refused(NO_WORKER)
        if (worker !in installed) return OwnerResult.Refused(WORKER_FILE_MISSING)
        val checker = state.checker?.takeIf { it in installed }
        val workerModel = OnPhoneModels.modelId(worker)
        val checkerModel = OnPhoneModels.modelId(checker ?: worker)
        val known = state.before.associateBy { it.agentId }
        val assignments = ArrayList<OnPhoneAssignment>()
        val before = ArrayList<OnPhoneAgentBefore>()
        for (agent in agents) {
            // What is stored for going back is never overwritten: it is what the agent had before the team.
            before += known[agent.id] ?: OnPhoneAgentBefore(agent.id, agent.modelId, agent.fallbackModelIds)
            val target = if (agent.kind == AgentKind.REVIEWER) checkerModel else workerModel
            if (agent.modelId != target || agent.fallbackModelIds.isNotEmpty()) assignments += OnPhoneAssignment(agent.id, target)
        }
        return OwnerResult.Done(
            OnPhoneTeamPlan(assignments, state.copy(inUse = true, before = before), checkerIsWorker = checker == null || checker == worker),
        )
    }

    /**
     * "Go back to my other models" ([OnPhoneTeam.goBack]); [registered] are the ids of the models the registry holds
     * now. An agent that no longer exists is skipped without a word.
     */
    fun goBack(state: OnPhoneTeamState, agents: List<AgentProfile>, registered: Set<ModelId>): OwnerResult<OnPhoneTeamPlan> {
        if (!state.inUse) return OwnerResult.Refused(NOT_IN_USE)
        val byId = agents.associateBy { it.id }
        val assignments = ArrayList<OnPhoneAssignment>()
        val leftAlone = ArrayList<String>()
        for (record in state.before) {
            val agent = byId[record.agentId] ?: continue
            if (agent.modelId != null && !OnPhoneModels.isOnPhoneId(agent.modelId)) {
                leftAlone += "${agent.name} keeps the model you gave it since."
                continue
            }
            val fallbacks = record.fallbackModelIds.filter { it in registered }
            val model = record.modelId?.takeIf { it in registered }
            if (record.modelId != null && model == null) leftAlone += "${agent.name} has no model now: the one it used before no longer exists."
            if (agent.modelId != model || agent.fallbackModelIds != fallbacks) assignments += OnPhoneAssignment(agent.id, model, fallbacks)
        }
        return OwnerResult.Done(OnPhoneTeamPlan(assignments, state.copy(inUse = false, before = emptyList()), leftAlone))
    }
}

/**
 * The on-phone team. Owner-only (the app's architecture test lists it): it changes every agent's
 * model. The screen calls one method for each of the owner's choices; the framework never holds
 * this, it asks [OnPhoneModels.isOnPhone] and reads [FrameworkSettings.onPhoneLimits].
 *
 * What an implementation does, so that the real one (`:app`) and the fake (`:testkit`) agree:
 *
 *  - It keeps the registry in step with the model files, at start and after every change of
 *    [InstalledLocalModels.observeInstalled]: the provider record ([OnPhoneModels.provider]) exists
 *    from the first installed file on; every installed file has its record
 *    ([OnPhoneModels.descriptor]); the record of a deleted file is kept and marked unavailable
 *    ([OnPhoneModels.missing]). A role whose file was deleted is cleared.
 *  - [use] gives the worker to every agent whose kind is not Reviewer and the checker to every
 *    Reviewer (the worker when no checker is chosen or its file is missing), and sets their
 *    fallback models aside: otherwise an agent whose on-phone model is switched off would move to
 *    a model that costs money by itself. What each agent had is stored in [OnPhoneTeamState.before].
 *    Calling it again while in use takes over agents added since and re-applies a changed role; it
 *    never overwrites what is stored for going back.
 *  - [goBack] returns to each stored agent what it had, where that still makes sense: an agent the
 *    owner gave another model by hand since keeps it; an earlier model that no longer exists is
 *    not given back (the agent is left without a model). Both are counted in the answer.
 *  - The team is stored in the settings ([FrameworkSettings.withOnPhoneTeam]), so it is there again
 *    after a restart; every change is logged as the owner's action.
 */
interface OnPhoneTeam {
    /** The stored team, emitted at once and after every change. */
    val state: Flow<OnPhoneTeamState>

    /**
     * "Use as worker" / "Use as checker": [id] takes [role], or null clears it. Refused when [id]'s file is not
     * installed. While the team is in use the agents of that role get the new model at once.
     */
    suspend fun setRole(role: OnPhoneRole, id: LocalModelId?): OwnerResult<OnPhoneTeamState>

    /** "Use my on-phone team". Refused, with a sentence for the owner, when no worker is chosen or its file is missing. */
    suspend fun use(): OwnerResult<OnPhoneTeamChange>

    /** "Go back to my other models". Refused when the team is not in use. */
    suspend fun goBack(): OwnerResult<OnPhoneTeamChange>

    /** No on-phone team in this build. */
    object Unavailable : OnPhoneTeam {
        override val state: Flow<OnPhoneTeamState> = flowOf(OnPhoneTeamState())

        override suspend fun setRole(role: OnPhoneRole, id: LocalModelId?): OwnerResult<OnPhoneTeamState> = OwnerResult.Refused(LocalBrainTexts.UNAVAILABLE)

        override suspend fun use(): OwnerResult<OnPhoneTeamChange> = OwnerResult.Refused(LocalBrainTexts.UNAVAILABLE)

        override suspend fun goBack(): OwnerResult<OnPhoneTeamChange> = OwnerResult.Refused(LocalBrainTexts.UNAVAILABLE)
    }
}
