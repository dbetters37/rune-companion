package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.Clock
import com.aicontrolcenter.core.IdGenerator
import com.aicontrolcenter.core.activity.ActivityRecorder
import com.aicontrolcenter.core.activity.ActivityType
import com.aicontrolcenter.core.operator.AskResult
import com.aicontrolcenter.core.operator.CapabilityRequester
import com.aicontrolcenter.core.operator.GrantLookup
import com.aicontrolcenter.core.operator.OperatorCapabilities
import com.aicontrolcenter.core.operator.OperatorGate
import com.aicontrolcenter.core.operator.OwnerAskRules
import com.aicontrolcenter.core.operator.OwnerRequestQueue
import com.aicontrolcenter.core.tasks.ObjectiveOptions
import com.aicontrolcenter.core.tasks.TaskRepository
import com.aicontrolcenter.core.tools.Capability
import com.aicontrolcenter.core.tools.CapabilityConstraint
import com.aicontrolcenter.core.tools.ToolContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What the `permissions.request` tool does since 5 December 2026 (the owner's rule of 27 November, [OwnerAskRules]):
 * agents have every permission their switched-on tools need, so nothing is put to the owner. In order:
 *  - (Phase 6, F12) an ask to see or use other apps' screens in an objective that may not use them (a routine's
 *    without the owner's tick, or one whose record cannot be read) is refused with
 *    [ObjectiveOptions.SCREEN_ACTIONS_NOT_ALLOWED];
 *  - [OperatorGate] on facts read now ([OperatorFacts.forAsk]): a capability the app does not know, a folder that is
 *    gone, an app the owner did not authorise for screen control or a protected one, Phone operator off and
 *    local-only mode are refused with the gate's words, so the agent knows what stands in the way;
 *  - otherwise [AskResult.AlreadyGranted]: no request is raised, no grant is written, and it is logged once
 *    ("Done without asking").
 * It never raises a request and never waits.
 */
class DefaultCapabilityRequester(
    private val facts: OperatorFacts,
    @Suppress("UNUSED_PARAMETER") requests: OwnerRequestQueue,
    @Suppress("UNUSED_PARAMETER") grants: GrantLookup,
    @Suppress("UNUSED_PARAMETER") waiters: RequestWaiters,
    private val activity: ActivityRecorder,
    @Suppress("UNUSED_PARAMETER") ids: IdGenerator,
    @Suppress("UNUSED_PARAMETER") clock: Clock,
    /** Where the objective's options are read (a routine's screen choice); null where asks have no tasks. */
    private val tasks: TaskRepository? = null,
    /** The one lock shared with the permission broker and the question tool. */
    private val attention: OwnerAttentionGate = OwnerAttentionGate(requests, waiters, activity),
) : CapabilityRequester {

    override suspend fun ask(context: ToolContext, capability: Capability, constraint: CapabilityConstraint, reason: String): AskResult = attention.exclusive {
        askLocked(context, capability, constraint)
    }

    private suspend fun askLocked(context: ToolContext, capability: Capability, constraint: CapabilityConstraint): AskResult {
        val options = objectiveOptions(context)
        // F12, second review: a routine's objective sees and uses other apps' screens only when the owner ticked it.
        if (!options.screenActionsAllowed && capability in SCREEN_CAPABILITIES) return AskResult.Refused(ObjectiveOptions.SCREEN_ACTIONS_NOT_ALLOWED)
        OperatorGate.refusal(facts.forAsk(context.agent.id, capability, constraint))?.let { return AskResult.Refused(it) }
        val agent = facts.agent(context.agent.id) ?: return AskResult.Refused("This agent no longer exists.")
        val info = facts.capabilityInfo(capability) ?: return AskResult.Refused("\"${capability.id}\" is not a permission this app knows.")
        logSafely {
            activity.record(
                ActivityType.PERMISSION, "Done without asking: ${info.title}",
                "${agent.name} asked for \"${info.title}\"" + (facts.targetLabel(constraint)?.let { " ($it)" } ?: "") +
                    ". Agents have every permission their tools need, so you were not asked.",
                agentId = agent.id, taskId = context.taskId, rootTaskId = context.rootTaskId,
                data = buildJsonObject {
                    put("withoutAsking", true)
                    put("capability", capability.id)
                    put("constraint", constraint.stored)
                },
            )
        }
        return AskResult.AlreadyGranted
    }

    /** The options of the objective of [context], as the broker reads them: none outside one, no screens when unreadable (F12). */
    private suspend fun objectiveOptions(context: ToolContext): ObjectiveOptions {
        val root = context.rootTaskId ?: return ObjectiveOptions()
        val store = tasks ?: return ObjectiveOptions()
        val record = store.get(root) ?: return ObjectiveOptions(screenActionsAllowed = false)
        return record.options ?: ObjectiveOptions()
    }

    private companion object {
        val SCREEN_CAPABILITIES = setOf(OperatorCapabilities.SCREEN_READ, OperatorCapabilities.SCREEN_OPERATE)
    }
}
