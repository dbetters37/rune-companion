package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.Clock
import com.aicontrolcenter.core.IdGenerator
import com.aicontrolcenter.core.RequestId
import com.aicontrolcenter.core.activity.ActivityRecorder
import com.aicontrolcenter.core.activity.ActivityType
import com.aicontrolcenter.core.activity.Severity
import com.aicontrolcenter.core.operator.GrantLookup
import com.aicontrolcenter.core.operator.OperatorCapabilities
import com.aicontrolcenter.core.operator.OperatorGate
import com.aicontrolcenter.core.operator.OwnerAskRules
import com.aicontrolcenter.core.operator.OwnerRequest
import com.aicontrolcenter.core.operator.OwnerRequestKind
import com.aicontrolcenter.core.operator.OwnerRequestQueue
import com.aicontrolcenter.core.operator.OwnerRequestStatus
import com.aicontrolcenter.core.requestId
import com.aicontrolcenter.core.routines.RoutineLimits
import com.aicontrolcenter.core.tasks.ObjectiveOptions
import com.aicontrolcenter.core.tasks.TaskRepository
import com.aicontrolcenter.core.tasks.WaitClock
import com.aicontrolcenter.core.tools.ActionAssessment
import com.aicontrolcenter.core.tools.Authorization
import com.aicontrolcenter.core.tools.CapabilityInfo
import com.aicontrolcenter.core.tools.OwnerAsk
import com.aicontrolcenter.core.tools.RiskLevel
import com.aicontrolcenter.core.tools.ToolAuthorizer
import com.aicontrolcenter.core.tools.ToolContext
import com.aicontrolcenter.core.tools.ToolSpec
import com.aicontrolcenter.framework.agents.currentAgentTurn
import com.aicontrolcenter.framework.llm.rethrowIfCancelled
import com.aicontrolcenter.framework.tools.EarlyRefusal
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Decides every tool call, asking the owner only when the owner's rule says so ([OwnerAskRules], 27 November 2026,
 * applied everywhere on 5 December 2026), and waiting for the answer. It takes the place of
 * [com.aicontrolcenter.framework.tools.DefaultToolAuthorizer] in [com.aicontrolcenter.framework.tools.ToolExecutor],
 * whose rules are its first steps. In order:
 *
 *  1–3. The facts are read fresh ([OperatorFacts]) and [OperatorGate] applied: the agent as
 *       stored is switched on and has the tool switched on (the tools the framework offered the
 *       run count, see [com.aicontrolcenter.framework.agents.AgentTurnInfo.extraToolIds]); the
 *       capability is known and its target of the right kind; the master switches allow it; the
 *       folder exists; the app is authorised and not protected; local-only mode allows it. A
 *       refusal here comes before any request, so nothing the broker would refuse is put to
 *       the owner.
 *  4.   No permission is asked for: an agent has every capability its switched-on tools need. The first call of an
 *       agent with a capability that used to need the owner's grant is logged once ("Done without asking"); stored
 *       grants are no longer read.
 *  5.   Only a call whose assessment names an [OwnerAsk] (a message to another person, buying or paying, a dangerous
 *       Settings page, or the owner's own "Ask me before each shell command") raises an APPROVAL request with the
 *       call's exact summary, details and destination, every time, and waits. It is answered yes or no only. Any
 *       other call runs without asking; one the old rules would have stopped for (CONSEQUENTIAL) is logged as "Done
 *       without asking".
 *  6.   After the wait, steps 1–3 run again on freshly read facts.
 *  7.   [Authorization.AllowedByOwner] names the request the owner answered; otherwise [Authorization.Allowed].
 *
 * Waiting for the owner:
 *  - Only the owner's UI decides a request ([com.aicontrolcenter.core.operator.OwnerRequests]);
 *    the broker holds [OwnerRequestQueue], which raises, watches and closes, and can approve nothing.
 *  - The request is registered in [RequestWaiters] before it is stored and removed once it is
 *    closed, so the owner's port knows a live call waits for it; a request without one (left by
 *    an earlier run of the app) can never be answered.
 *  - The wait runs inside [WaitClock.pausedWhile], so it does not count against the time limits
 *    of the run, the task or the objective around the call. It ends at the request's expiry
 *    (`approvalTimeoutMinutes`, read when it is raised): the request is closed as EXPIRED, unless
 *    the owner answered at the last moment, whose answer is then used.
 *  - While it waits, the call's task shows WAITING_FOR_OWNER (changed only from RUNNING, never
 *    on an objective) and the run is told ([OwnerWaits]). Afterwards the task is RUNNING again
 *    and its stored deadline, and that of every delegating task waiting for it, is moved later
 *    by the time waited, so what is stored agrees with the paused limits (waits a call makes
 *    outside the broker are stored by [com.aicontrolcenter.framework.tools.ToolExecutor], which
 *    is told what the broker stored: [OwnerTimeAccount]). An objective's own
 *    deadline (the Director's calls while planning) is left to the orchestrator, whose running
 *    limit pauses and stores it as the wait goes on, also if the app is killed during the wait.
 *  - When the waiting coroutine is cancelled (the task paused or cancelled, the chat stopped),
 *    the request is closed as CANCELLED.
 *  - The request, the decision and what the call does with it are logged ([ActivityType.APPROVAL]).
 */
class PermissionBroker(
    private val facts: OperatorFacts,
    private val requests: OwnerRequestQueue,
    /** Kept for the wait helper, which releases a request's unused one-call grant; the broker reads no grant. */
    grants: GrantLookup,
    /** Where the broker says which of its requests a live call waits for. */
    private val waiters: RequestWaiters,
    /** Where a waiting task's status and deadline are kept; null where calls have no tasks. */
    private val tasks: TaskRepository?,
    private val activity: ActivityRecorder,
    private val ids: IdGenerator,
    private val clock: Clock,
    /**
     * The one lock and the caps every request to the owner is raised under (Phase 6, rules 13 and
     * 14): shared with the question tool. Its own by default.
     */
    attention: OwnerAttentionGate = OwnerAttentionGate(requests, waiters, activity),
    /** Where the time calls waited for the owner is noted, for the bulk rule's window (D12); null: nowhere. */
    ownerWaits: OwnerWaitLedger? = null,
) : ToolAuthorizer, EarlyRefusal {
    private val waiting = OwnerRequestWait(requests, grants, waiters, tasks, clock, attention, ownerWaits)

    /** Agent, capability and target whose first use without the owner's grant was logged already (bounded). */
    private val noted = java.util.Collections.newSetFromMap(object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > MAX_NOTED
    })

    override suspend fun authorize(tool: ToolSpec, assessment: ActionAssessment, context: ToolContext): Authorization {
        val call = Call(tool, assessment, context, currentAgentTurn()?.extraToolIds.orEmpty(), objectiveOptions(context))
        // Phase 6 (security review of wave 1, F12): a routine's objective uses other apps' screens only when the owner ticked it.
        if (!call.options.screenActionsAllowed && tool.capability in SCREEN_CAPABILITIES) {
            return Authorization.Denied(ObjectiveOptions.SCREEN_ACTIONS_NOT_ALLOWED)
        }
        gate(call)?.let { return Authorization.Denied(it.text, it.code) }
        // The gate refuses a capability it does not know, so there is one.
        val info = facts.capabilityInfo(tool.capability) ?: return Authorization.Denied("\"${tool.capability.id}\" is not a permission this app knows.")
        // Phase 6 (D11, rule 15): what the call must hold from the owner's question to its end (the one shell-command
        // slot). Given back by the tool executor when the call ends, however it ends.
        call.assessment.prepared?.beforeOwnerAsked()?.let { return Authorization.Denied(it) }
        val ask = assessment.ask
        if (ask == null) {
            noteWithoutAsking(call, info)
            return Authorization.Allowed
        }
        val answered = when (val asked = ask(call, ask)) {
            is Asked.Refused -> return Authorization.Denied(asked.reason)
            is Asked.Allowed -> asked.requestId
        }
        gate(call)?.let { return Authorization.Denied(it.text, it.code) }
        return Authorization.AllowedByOwner(listOf(answered))
    }

    /**
     * What the old rules would have asked and no longer do, logged as "Done without asking": the first use by an agent
     * of a capability that needed the owner's grant (once per agent, capability and target while the app runs), and
     * every call marked CONSEQUENTIAL or carrying [com.aicontrolcenter.core.tools.ActionAssessment.wouldHaveAsked] (it
     * used to wait for the owner's yes). The call itself is logged as usual.
     */
    private suspend fun noteWithoutAsking(call: Call, info: CapabilityInfo) {
        val agent = call.context.agent
        if (info.capability in OperatorCapabilities.ASKED_BEFORE && noted.add("${agent.id.value}|${info.capability.id}|${call.assessment.constraint.stored}")) {
            safely {
                activity.record(
                    ActivityType.PERMISSION, "Done without asking: ${info.title}",
                    "${facts.agent(agent.id)?.name ?: agent.name} used \"${info.title}\"" +
                        (facts.targetLabel(call.assessment.constraint)?.let { " ($it)" } ?: "") +
                        " without asking you. Agents have every permission their tools need; only messages to people, " +
                        "buying or paying, and dangerous settings ask you first.",
                    agentId = agent.id, taskId = call.context.taskId, rootTaskId = call.context.rootTaskId,
                    data = buildJsonObject {
                        put("withoutAsking", true)
                        put("capability", info.capability.id)
                        put("constraint", call.assessment.constraint.stored)
                        call.tool.id.let { put("toolId", it.value) }
                    },
                )
            }
        }
        val usedToAsk = call.assessment.wouldHaveAsked
        if (call.risk == RiskLevel.CONSEQUENTIAL || usedToAsk != null) {
            val text = call.assessment.summary + (usedToAsk?.let { ". It used to ask you because $it." } ?: "")
            safely {
                activity.record(
                    ActivityType.APPROVAL, "Done without asking: ${call.tool.title}", text.take(MAX_LOGGED),
                    agentId = agent.id, taskId = call.context.taskId, rootTaskId = call.context.rootTaskId,
                    data = buildJsonObject {
                        put("withoutAsking", true)
                        put("toolId", call.tool.id.value)
                        put("capability", info.capability.id)
                        put("constraint", call.assessment.constraint.stored)
                        put("risk", call.risk.name)
                        usedToAsk?.let { put("usedToAsk", it) }
                        call.assessment.dataGoesTo?.let { put("dataGoesTo", it) }
                    },
                )
            }
        }
    }

    /**
     * A screen tool of an objective that may not use other apps' screens (a routine's without the
     * owner's tick, or one whose record cannot be read, F12) is refused before the tool looks at
     * anything, so not even the window in front is read for it. [authorize] refuses it again.
     */
    override suspend fun refusalBeforeAssess(spec: ToolSpec, context: ToolContext): String? =
        if (spec.capability in SCREEN_CAPABILITIES && !objectiveOptions(context).screenActionsAllowed) ObjectiveOptions.SCREEN_ACTIONS_NOT_ALLOWED else null

    /**
     * The options of the objective [context] belongs to, read once per call: a routine's objective
     * carries its screen choice and approval time-out (F12). Calls outside an objective (a chat)
     * get the defaults of an objective the owner started by hand. A call that names an objective
     * whose record cannot be read fails closed: it may not use other apps' screens.
     */
    private suspend fun objectiveOptions(context: ToolContext): ObjectiveOptions {
        val root = context.rootTaskId ?: return ObjectiveOptions()
        val record = tasks?.get(root) ?: return UNREADABLE_OBJECTIVE
        return record.options ?: ObjectiveOptions()
    }

    /** One call being decided. */
    private class Call(
        val tool: ToolSpec,
        val assessment: ActionAssessment,
        val context: ToolContext,
        val extraToolIds: Set<com.aicontrolcenter.core.ToolId>,
        val options: ObjectiveOptions,
    ) {
        /** An assessment can raise the risk of a call, never lower it below the tool's declared risk. */
        val risk: RiskLevel = maxOf(tool.risk, assessment.risk)
    }

    /** What came of asking the owner. */
    private sealed interface Asked {
        /** The owner said yes. */
        class Allowed(val requestId: RequestId) : Asked

        class Refused(val reason: String) : Asked
    }

    /** Steps 1–3 on facts read now. */
    private suspend fun gate(call: Call): OperatorGate.Refusal? =
        OperatorGate.refusalOf(facts.forCall(call.context.agent.id, call.tool, call.assessment, call.extraToolIds))

    /**
     * Raises an APPROVAL request for [call] because of [why], waits for its answer outside every time limit, and
     * uses it ([OwnerRequestWait]). Always leaves the request closed and the task as it was before the wait
     * (deadline moved by the wait), even when cancelled. Refused without asking when too many requests of calls in
     * progress wait for the owner already (rule 14, [OwnerAttentionGate]): nothing is stored and the call does not run.
     */
    private suspend fun ask(call: Call, why: OwnerAsk): Asked {
        val request = newRequest(call, why)
        return waiting.ask(
            request, call.context, waitingDetail(request),
            admit = { live -> waiting.attention.callRequestRefusal(call.context, live) },
            raised = { logRaised(request, why) },
            use = { answer -> use(answer, call) },
            finished = { final, outcome -> logOutcome(final, outcome) },
            refused = { reason ->
                waiting.attention.tellOwnerOnce(call.context, "run \"${call.tool.title}\" (it needs your yes: ${why.because})", reason)
                Asked.Refused(reason)
            },
        )
    }

    private suspend fun newRequest(call: Call, why: OwnerAsk): OwnerRequest {
        val context = call.context
        val now = clock.now()
        // A routine's objective may set its own time-out (F12); otherwise the owner's usual one.
        val minutes = call.options.approvalTimeoutMinutes?.coerceIn(1, RoutineLimits.MAX_APPROVAL_TIMEOUT_MINUTES)
            ?: facts.settings().approvalTimeoutMinutes.coerceAtLeast(1)
        // The exact preview, as the tool assessed it, after why the owner is asked at all.
        val details = listOf("You are asked because ${why.because}.") + call.assessment.details
        return OwnerRequest(
            id = ids.requestId(), kind = OwnerRequestKind.APPROVAL, agentId = context.agent.id, toolId = call.tool.id,
            capability = call.tool.capability, constraint = call.assessment.constraint, risk = call.risk,
            summary = call.assessment.summary, details = details, dataGoesTo = call.assessment.dataGoesTo,
            taskId = context.taskId, rootId = context.rootTaskId, conversationId = context.conversationId,
            createdAt = now, expiresAt = now + minutes * MINUTE_MS,
            agentName = facts.agent(context.agent.id)?.name ?: context.agent.name, toolTitle = call.tool.title,
            targetLabel = facts.targetLabel(call.assessment.constraint), delegationChain = context.delegationChain,
        )
    }

    /** What the closed request [answer] allows [call] to do. */
    private fun use(answer: OwnerRequest, call: Call): Asked {
        val title = call.tool.title
        return when (answer.status) {
            OwnerRequestStatus.APPROVED -> Asked.Allowed(answer.id)
            OwnerRequestStatus.DENIED ->
                Asked.Refused("The owner did not approve this action, so it was not run: ${answer.summary}" + ownersNote(answer.decisionNote))
            OwnerRequestStatus.EXPIRED ->
                Asked.Refused("The owner did not answer within ${minutesOf(answer)} minutes, so \"$title\" was not run. Ask again only if it is still needed.")
            OwnerRequestStatus.CANCELLED, OwnerRequestStatus.PENDING ->
                Asked.Refused("The question to the owner was withdrawn (${answer.decisionNote ?: CANCELLED_NOTE}), so \"$title\" was not run.")
        }
    }

    /** The owner's words, passed to the model as quoted data. */
    private fun ownersNote(note: String?): String =
        note?.trim()?.takeIf { it.isNotEmpty() }?.let { " The owner's note, quoted: \"${it.take(MAX_NOTE)}\"" }.orEmpty()

    private fun waitingDetail(request: OwnerRequest): String =
        "Waiting for the owner's yes: ${request.summary}".let { if (it.length <= MAX_DETAIL) it else it.take(MAX_DETAIL - 1) + "…" }

    // ---- the log ----

    private suspend fun logRaised(request: OwnerRequest, why: OwnerAsk) = log(request, "Approval asked: ${request.toolTitle}", request.summary, Severity.INFO) {
        put("risk", request.risk.name)
        put("ask", why.name)
        put("expiresAt", request.expiresAt)
        request.dataGoesTo?.let { put("dataGoesTo", it) }
    }

    private suspend fun logOutcome(request: OwnerRequest, outcome: Asked?) {
        val tool = request.toolTitle
        val title = when (request.status) {
            OwnerRequestStatus.APPROVED -> "Approved by the owner: $tool"
            OwnerRequestStatus.DENIED -> "Refused by the owner: $tool"
            OwnerRequestStatus.EXPIRED -> "No answer in time: $tool"
            OwnerRequestStatus.CANCELLED, OwnerRequestStatus.PENDING -> "Request withdrawn: $tool"
        }
        val allowed = outcome is Asked.Allowed
        val detail = when (outcome) {
            is Asked.Refused -> outcome.reason
            is Asked.Allowed -> "The call goes on: ${request.summary}"
            null -> request.decisionNote ?: CANCELLED_NOTE
        }
        log(request, title, detail, if (allowed) Severity.INFO else Severity.WARNING) {
            put("status", request.status.name)
            put("callAllowed", allowed)
        }
    }

    private suspend fun log(
        request: OwnerRequest,
        title: String,
        detail: String,
        severity: Severity,
        extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ) {
        safely {
            activity.record(
                ActivityType.APPROVAL, title, detail.take(MAX_LOGGED), severity = severity, agentId = request.agentId, taskId = request.taskId,
                rootTaskId = request.rootId,
                data = buildJsonObject {
                    put("requestId", request.id.value)
                    put("kind", request.kind.name)
                    request.toolId?.let { put("toolId", it.value) }
                    put("capability", request.capability.id)
                    put("constraint", request.constraint.stored)
                    request.conversationId?.let { put("conversationId", it.value) }
                    extra()
                },
            )
        }
    }

    private fun minutesOf(request: OwnerRequest): Long = ((request.expiresAt - request.createdAt) / MINUTE_MS).coerceAtLeast(1)

    /** Bookkeeping on the way out never changes what happened: a store or log that fails is passed over. */
    private suspend fun <T> safely(block: suspend () -> T): T? = try {
        block()
    } catch (e: Exception) {
        rethrowIfCancelled(e)
        null
    }

    /** Texts and limits. */
    companion object {
        /** Why a request was withdrawn when its call went away before the owner answered. */
        const val CANCELLED_NOTE = "the call that asked was stopped before the owner answered"

        private const val MINUTE_MS = 60_000L

        /** Reading and acting on other apps' screens: what a routine's objective may do only when the owner ticked it (F12). */
        private val SCREEN_CAPABILITIES = setOf(OperatorCapabilities.SCREEN_READ, OperatorCapabilities.SCREEN_OPERATE)

        /** The options of a call whose objective's record cannot be read: no screens (F12, fail closed). */
        private val UNREADABLE_OBJECTIVE = ObjectiveOptions(screenActionsAllowed = false)
        private const val MAX_NOTE = 500
        private const val MAX_DETAIL = 300
        private const val MAX_LOGGED = 600
        private const val MAX_NOTED = 2_000
    }
}
