package com.aicontrolcenter.app.brain

import com.aicontrolcenter.core.Clock
import com.aicontrolcenter.core.activity.ActivityRecorder
import com.aicontrolcenter.core.activity.ActivityType
import com.aicontrolcenter.core.agents.AgentManager
import com.aicontrolcenter.core.agents.toDraft
import com.aicontrolcenter.core.localbrain.InstalledLocalModel
import com.aicontrolcenter.core.localbrain.InstalledLocalModels
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.core.localbrain.OnPhoneRole
import com.aicontrolcenter.core.localbrain.OnPhoneTeam
import com.aicontrolcenter.core.localbrain.OnPhoneTeamChange
import com.aicontrolcenter.core.localbrain.OnPhoneTeamPlan
import com.aicontrolcenter.core.localbrain.OnPhoneTeamRules
import com.aicontrolcenter.core.localbrain.OnPhoneTeamState
import com.aicontrolcenter.core.operator.OwnerResult
import com.aicontrolcenter.core.registry.AgentRepository
import com.aicontrolcenter.core.registry.ModelRepository
import com.aicontrolcenter.core.registry.ProviderRepository
import com.aicontrolcenter.core.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The on-phone team of the app ([OnPhoneTeam]): the rules are `OnPhoneTeamRules`; this class reads the agents and the
 * installed files, applies the rules' assignments through the agent manager (validated and logged there, model AND
 * fallback models), stores the team in the settings and logs each choice as the owner's action.
 *
 * It also keeps the registry in step with the model files ([syncRegistry], called for every change of the installed
 * files): the provider record from the first installed file on, one model record per installed file, the record of a
 * deleted file kept and marked unavailable, and a role whose file is gone cleared.
 *
 * Every call runs under one lock, so the owner's taps and a change of the files never interleave.
 */
class AppOnPhoneTeam(
    private val models: InstalledLocalModels,
    private val agents: AgentRepository,
    private val agentManager: AgentManager,
    private val providers: ProviderRepository,
    private val registry: ModelRepository,
    private val settings: SettingsRepository,
    private val activity: ActivityRecorder,
    private val clock: Clock,
    /** The role the catalogue suggests for a model, or null (`LocalModelCatalogEntry.suggestedRole`). */
    private val suggested: (LocalModelId) -> OnPhoneRole? = { null },
) : OnPhoneTeam {
    private val lock = Mutex()

    /** The files seen at the last sync of this process; null before the first. */
    private var lastInstalled: Set<LocalModelId>? = null

    override val state: Flow<OnPhoneTeamState> = settings.settings.map { it.onPhoneTeam }.distinctUntilChanged()

    override suspend fun setRole(role: OnPhoneRole, id: LocalModelId?): OwnerResult<OnPhoneTeamState> = lock.withLock {
        val installed = models.installed()
        val current = settings.get().onPhoneTeam
        val chosen = when (val result = OnPhoneTeamRules.setRole(current, role, id, installed.ids())) {
            is OwnerResult.Refused -> return@withLock result
            is OwnerResult.Done -> result.value
        }
        if (chosen == current) return@withLock OwnerResult.Done(current)
        store(chosen)
        val title = id?.let { wanted -> installed.firstOrNull { it.id == wanted }?.title } ?: id?.value
        record(
            if (title == null) "On this phone: no ${role.title.lowercase()} chosen" else "On this phone: $title is now the ${role.title.lowercase()}",
            role.description,
        )
        // A team in use gives the new model to its agents at once.
        if (chosen.inUse) {
            syncLocked(installed)
            (OnPhoneTeamRules.use(chosen, agents.getAll(), installed.ids()) as? OwnerResult.Done)?.let { apply(it.value) }
        }
        OwnerResult.Done(settings.get().onPhoneTeam)
    }

    override suspend fun use(): OwnerResult<OnPhoneTeamChange> = lock.withLock {
        val installed = models.installed()
        // The records the agents are given must exist first.
        syncLocked(installed)
        when (val plan = OnPhoneTeamRules.use(settings.get().onPhoneTeam, agents.getAll(), installed.ids())) {
            is OwnerResult.Refused -> plan
            is OwnerResult.Done -> {
                val change = apply(plan.value)
                record(
                    "Using my on-phone team",
                    "${change.agentsChanged} agent(s) changed to the models on this phone; their other models were set aside." +
                        (if (change.checkerIsWorker) " The Reviewer uses the worker too: no checker is chosen." else "") +
                        change.leftAlone.joinToString("") { " $it" },
                )
                OwnerResult.Done(change)
            }
        }
    }

    override suspend fun goBack(): OwnerResult<OnPhoneTeamChange> = lock.withLock {
        val registered = registry.getAll().map { it.id }.toSet()
        when (val plan = OnPhoneTeamRules.goBack(settings.get().onPhoneTeam, agents.getAll(), registered)) {
            is OwnerResult.Refused -> plan
            is OwnerResult.Done -> {
                val change = apply(plan.value)
                record("Went back to my other models", "${change.agentsChanged} agent(s) got their earlier models back." + change.leftAlone.joinToString("") { " $it" })
                OwnerResult.Done(change)
            }
        }
    }

    /**
     * Brings the registry and the team in step with [installed] (the files on the phone now). A file that has just
     * arrived (since the last sync of this process) takes the role the catalogue suggests for it when nobody has that
     * role yet, so the owner who downloads the worker has a worker without another tap.
     */
    suspend fun syncRegistry(installed: List<InstalledLocalModel>) = lock.withLock {
        syncLocked(installed)
        val ids = installed.ids()
        val arrived = lastInstalled?.let { ids - it }.orEmpty()
        lastInstalled = ids
        val current = settings.get().onPhoneTeam
        var kept = OnPhoneTeamRules.afterInstalledChanged(current, ids)
        for (id in arrived) {
            val role = suggested(id) ?: continue
            if (kept.modelFor(role) == null) {
                kept = (OnPhoneTeamRules.setRole(kept, role, id, ids) as? OwnerResult.Done)?.value ?: kept
                val title = installed.first { it.id == id }.title
                record("On this phone: $title is now the ${role.title.lowercase()}", "Chosen by itself after the download. ${role.description}")
            }
        }
        if (kept != current) {
            store(kept)
            // A team in use gives a newly chosen model to its agents at once.
            if (kept.inUse && (kept.worker != current.worker || kept.checker != current.checker)) {
                (OnPhoneTeamRules.use(kept, agents.getAll(), ids) as? OwnerResult.Done)?.let { apply(it.value) }
            }
        }
    }

    private suspend fun syncLocked(installed: List<InstalledLocalModel>) {
        val existing = registry.getByProvider(OnPhoneModels.PROVIDER_ID)
        // Nothing on-phone yet: nothing to write, and the clock is not even read.
        if (installed.isEmpty() && existing.isEmpty()) return
        val now = clock.now()
        if (providers.get(OnPhoneModels.PROVIDER_ID) == null) providers.upsert(OnPhoneModels.provider(now))
        val byId = existing.associateBy { it.id }
        val wanted = installed.map { file ->
            val before = byId[OnPhoneModels.modelId(file.id)]
            val record = OnPhoneModels.descriptor(file, now, before)
            if (before != null && record.copy(updatedAt = before.updatedAt) == before) before else record
        }
        val wantedIds = wanted.map { it.id }.toSet()
        val gone = existing.filter { it.id !in wantedIds }.map { OnPhoneModels.missing(it, now) }
        val changed = (wanted + gone).filter { it != byId[it.id] }
        if (changed.isNotEmpty()) registry.upsertAll(changed)
    }

    /**
     * Applies [plan]. A team going into use is stored first, with the earlier models of every agent it changes, so "Go
     * back" works even if the app stops halfway. An agent whose update is refused (deleted meanwhile, or a stored profile
     * that no longer passes the checks) is left as it was and named in [OnPhoneTeamChange.leftAlone]; the others go on.
     */
    private suspend fun apply(plan: OnPhoneTeamPlan): OnPhoneTeamChange {
        if (plan.state.inUse) store(plan.state)
        var changed = 0
        val failed = mutableListOf<String>()
        for (assignment in plan.assignments) {
            val agent = agents.get(assignment.agentId) ?: continue
            try {
                agentManager.update(agent.id, agent.toDraft().copy(modelId = assignment.modelId, fallbackModelIds = assignment.fallbackModelIds))
                changed++
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failed += "${agent.name} was left as it was: ${e.message ?: "its change was refused"}."
            }
        }
        if (!plan.state.inUse) store(plan.state)
        return plan.toChange().copy(agentsChanged = changed, leftAlone = plan.leftAlone + failed)
    }

    private suspend fun store(team: OnPhoneTeamState) {
        settings.update { it.withOnPhoneTeam(team) }
    }

    private suspend fun record(title: String, detail: String) {
        activity.record(type = ActivityType.USER_ACTION, title = title, detail = detail)
    }

    private fun List<InstalledLocalModel>.ids(): Set<LocalModelId> = mapTo(HashSet()) { it.id }
}
