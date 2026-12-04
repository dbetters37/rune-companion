package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.agents.AgentAvailability
import com.aicontrolcenter.core.localbrain.OnPhoneLimits
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.core.registry.RegistrySnapshot
import com.aicontrolcenter.core.settings.FrameworkSettings
import com.aicontrolcenter.core.tasks.WaitClock
import kotlinx.coroutines.sync.Mutex

/**
 * Which agents of the team work on a model that runs on this phone, and the owner's limits for
 * such work ([OnPhoneLimits]). A model on a phone is slow, not stuck, and the phone answers one
 * request at a time, so work done by it is planned small, given more time and run one task at a
 * time. Read from the registry each time it is asked: the owner may move an agent to another model
 * while an objective runs.
 *
 * What holds where (the rule is always "the model in use"):
 *  - a step whose own model is on the phone: no tools on calls that only answer, the short briefs,
 *    the on-phone task time limit, the plan's cap when it is the Director's;
 *  - a task whose author or reviewer is on the phone: the on-phone number of revision rounds;
 *  - an objective with any switched-on agent on the phone: at most one of its tasks at a time among
 *    those whose agent is on the phone;
 *  - a team whose every switched-on agent is on the phone ([all], what "Use my on-phone team" makes):
 *    no objective time limit. One agent on the phone beside a cloud team does not lift the limit of
 *    the cloud models' work.
 */
internal class OnPhoneSide(private val agents: Set<AgentId>, val limits: OnPhoneLimits, private val enabledAgents: Int = agents.size) {
    /** Some switched-on agent of the team works on a model on this phone. */
    val any: Boolean get() = agents.isNotEmpty()

    /** Every switched-on agent of the team works on a model on this phone (and there is at least one). */
    val all: Boolean get() = any && agents.size >= enabledAgents

    fun has(agent: AgentId?): Boolean = agent != null && agent in agents

    /** True when tasks of agents on the phone run one at a time (the owner's switch, on unless they turn it off). */
    val oneAtATime: Boolean get() = any && limits.oneTaskAtATime

    companion object {
        fun of(snapshot: RegistrySnapshot, settings: FrameworkSettings): OnPhoneSide {
            val enabled = snapshot.agents.filter { it.profile.enabled }
            val onPhone = enabled.filter { entry ->
                // The model it would run on now (a fallback counts), else the one it is given.
                val modelId = (entry.availability as? AgentAvailability.Ready)?.modelId ?: entry.profile.modelId
                OnPhoneModels.isOnPhone(modelId?.let { snapshot.modelsById[it] }?.let { snapshot.provider(it) })
            }
            return OnPhoneSide(onPhone.mapTo(HashSet()) { it.profile.id }, settings.onPhoneLimits, enabled.size)
        }
    }
}

/**
 * The phone's turn: one task of an agent on an on-phone model at a time, across every objective.
 * Inside one objective the scheduler already starts such tasks one at a time; this keeps the tasks
 * of two objectives from taking turns call by call, which would make the engine read every request
 * from its start again and swap the two models in and out of memory. Waiting for the turn is not
 * work: it does not count against the waiting objective's time limit.
 */
internal class PhoneTurn {
    private val turn = Mutex()

    /** Runs [block] holding the turn when [onPhone]; at once otherwise. */
    suspend fun <T> take(onPhone: Boolean, block: suspend () -> T): T {
        if (!onPhone) return block()
        WaitClock.pausedWhile { turn.lock() }
        try {
            return block()
        } finally {
            turn.unlock()
        }
    }
}
