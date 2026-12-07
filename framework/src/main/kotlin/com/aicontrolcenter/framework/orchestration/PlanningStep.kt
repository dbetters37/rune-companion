package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.activity.Severity
import com.aicontrolcenter.core.llm.LlmException
import com.aicontrolcenter.core.agents.label
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.taskId
import com.aicontrolcenter.core.tasks.MessageType
import com.aicontrolcenter.core.tasks.Participant
import com.aicontrolcenter.core.tasks.TaskKind
import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskRequester
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.agents.RunLimits

/**
 * The Director turns the objective into a plan: one run with the planning brief, asking for
 * one JSON object (as JSON output where the model supports it). A plan that cannot be used is
 * sent back once with every problem quoted; a second failure fails the objective with the
 * problems as its reason.
 *
 * A valid plan is stored in one transaction: its WORK tasks (each with the agent chosen for
 * it, or failed at once when nobody can take it), and the SYNTHESIS task, whose instructions
 * keep the Director's interpretation and final instructions. Everything the rest of the run
 * needs is then in the task store, so an interrupted objective resumes without planning again.
 *
 * Phase 6: today's limit reached pauses the objective (rule 6); a Director whose provider is not
 * answering, or asks the app to slow down, waits and plans again without using a planning round
 * (R4): the objective's status says until when, and [com.aicontrolcenter.core.tasks.TaskRecord.retryAt]
 * on the objective publishes the wait. The objective's own time limit bounds it.
 */
internal class PlanningStep(private val ctx: OrchestrationContext) {

    /** Returns true when the plan is stored; false when the objective failed, paused or is no longer running. */
    suspend fun plan(rt: ObjectiveRuntime): Boolean {
        while (true) {
            val objective = ctx.tasks.get(rt.rootId) ?: return false
            val directorId = objective.assignee ?: return failObjective(rt, "No Director was set for this objective.")
            val ready = when (val readiness = ctx.prepareChecked(directorId)) {
                is Readiness.Ready -> readiness
                is Readiness.NotReady -> {
                    // Local-only mode stops the Director's cloud model: the objective pauses and says so once.
                    if (readiness.localOnly) {
                        ctx.pauseForLocalOnly(rt, "The Director cannot plan: ${readiness.reason}.")
                        return false
                    }
                    if (!readiness.transient) return failObjective(rt, "The Director cannot plan: ${readiness.reason}.")
                    if (!waitToPlan(rt, ProviderWaits.named(readiness.provider, "The provider"), null)) return false
                    continue
                }
            }
            val name = ProviderWaits.named(ready.provider, ready.providerName)
            // The Director's provider asked the app to slow down for another step: planning waits with it (INT-1).
            val held = ctx.slowDowns.heldUntil(ready.provider?.id, ctx.clock.now())
            if (held != null) {
                if (!waitToPlan(rt, name, held.second, at = held.first)) return false
                continue
            }
            when (val outcome = planWith(rt, objective, directorId, ready)) {
                is Planned.Done -> return outcome.stored
                is Planned.Wait -> {
                    // A few waits at most; then, or for a used-up quota, the objective cannot be planned (INT-1).
                    if (!ctx.mayWait(rt, rt.rootId, ready.provider, outcome.error)) {
                        val daily = (outcome.error as? LlmException.RateLimited)?.dailyQuota == true
                        return failObjective(
                            rt,
                            if (daily) "The Director could not plan: ${ProviderWaits.what(name, outcome.error)}. Try again tomorrow, or give the Director a model of another provider."
                            else "The Director could not plan: ${ProviderWaits.what(name, outcome.error)}, and waiting for it did not help. Try again later.",
                        )
                    }
                    if (!waitToPlan(rt, name, outcome.error)) return false
                }
            }
        }
    }

    /** How one planning attempt ended: stored (or failed, or paused), or waiting for the Director's provider. */
    private sealed interface Planned {
        class Done(val stored: Boolean) : Planned

        class Wait(val error: LlmException) : Planned
    }

    /**
     * Waits for the Director's provider ([provider], [error] as for [OrchestrationContext.waitForProvider]): the
     * objective, still running, says until when and carries the time as its retryAt. False when it is no longer running.
     */
    private suspend fun waitToPlan(rt: ObjectiveRuntime, provider: String, error: LlmException?, at: Long? = null): Boolean {
        val earlier = rt.waitsSoFar[rt.rootId] ?: 0
        val until = at ?: (ctx.clock.now() + ProviderWaits.waitMs(earlier, error))
        val waiting = ctx.change(rt, rt.rootId, setOf(TaskStatus.RUNNING)) {
            it.copy(retryAt = until, statusDetail = ProviderWaits.text(provider, error, until, ctx.zone()))
        } ?: return false
        if (at == null) rt.waitsSoFar[rt.rootId] = earlier + 1
        ctx.journal.taskChanged(waiting, "Planning waits for its provider")
        ctx.waits.until(rt, rt.rootId, until)
        return ctx.change(rt, rt.rootId, setOf(TaskStatus.RUNNING)) { it.copy(retryAt = null) } != null
    }

    private suspend fun planWith(rt: ObjectiveRuntime, objective: TaskRecord, directorId: AgentId, ready: Readiness.Ready): Planned {
        val settings = ctx.settings.get()
        val limits = ctx.limits(objective, settings)
        val conversationId = objective.conversationId ?: ctx.transcripts.open(directorId, "Plan · ${objective.title}")
        val planning = ctx.change(rt, objective.id, setOf(TaskStatus.RUNNING)) {
            it.copy(conversationId = conversationId, retryAt = null, statusDetail = "${ready.agent.name} is planning, ${ready.destination}.")
        } ?: return Planned.Done(false)
        ctx.journal.taskChanged(planning, "Planning started")

        val snapshot = ctx.directory.snapshot()
        val roster = roster(snapshot.agents, directorId)
        val codeLine = codeLine(snapshot.agents, directorId)
        val reviewOn = objective.options?.reviewResults ?: true
        val notes = ctx.ownerNotes(planning.id).map { it.id.value to it.body }
        // A Director on a model on this phone plans from the short brief, without tools. No count of tasks for any model
        // (the owner's decision of 5 December 2026): only a number the owner set on the objective itself.
        val onPhone = ready.onPhone
        val tools = StepRunner.offersTools(ready)
        val planCap = limits.maxTasks
        val timeoutMs = ctx.taskTimeoutMs(ready, limits, settings)
        val budget = ctx.steps.briefBudget(ready, tools = tools)
        var prompt = if (onPhone) ctx.briefs.planOnPhone(planning, roster, ready.agent.name, planCap, reviewOn, budget, notes, codeLine)
        else ctx.briefs.plan(planning, roster, ready.agent.name, limits.maxTasks, reviewOn, budget, notes, codeLine)
        var history = emptyList<ChatMessage>()
        var problems = emptyList<String>()
        var answered = false
        for (round in 0 until PLANNING_ROUNDS) {
            // Planning is part of the objective's time: it never runs past the objective's deadline as its running
            // limit has it now (a wait for the owner during the last round moved it later; the run's own limit pauses meanwhile).
            val deadline = rt.deadlineNow(ctx.tasks.get(planning.id)?.deadlineAt ?: planning.deadlineAt)
            val left = ((deadline ?: Long.MAX_VALUE) - ctx.clock.now()).coerceAtLeast(1)
            ctx.runtimes.started(directorId, planning.id)
            val result = try {
                ctx.steps.run(
                    ready, planning, conversationId, prompt, history, json = true, limits = RunLimits(timeoutMs = minOf(timeoutMs, left)),
                    label = "Task: Planning · ${planning.title}", purpose = "the owner's objective and the team roster",
                    screens = planning.options?.screenActionsAllowed ?: true, tools = tools,
                )
            } finally {
                ctx.runtimes.ended(directorId, planning.id)
            }
            ctx.account(rt, planning.id) { it.copy(usage = it.usage + result.usage) }
            when (val trouble = Trouble.of(result)) {
                is Trouble.DailyLimit -> {
                    ctx.pauseForDailyLimit(rt, trouble.sentence)
                    return Planned.Done(false)
                }
                is Trouble.Passing -> return Planned.Wait(trouble.error)
                null -> {
                    rt.waitsSoFar.remove(rt.rootId)
                    ctx.providerAnswered(rt, rt.rootId, ready.provider)
                }
            }
            if (result.ok) answered = true
            problems = if (result.ok) {
                when (val reading = PlanParser.read(result.text, limits.maxTasks, reviewOn, maxPlanned = planCap)) {
                    is PlanReading.Valid -> return Planned.Done(store(rt, planning, directorId, reading.plan, reviewOn, limits.maxTasks))
                    is PlanReading.Invalid -> reading.problems
                }
            } else {
                listOf(result.failure ?: "The planning run did not produce an answer.")
            }
            if (round + 1 < PLANNING_ROUNDS) {
                ctx.journal.warn(planning.rootId, planning, "Plan sent back to the Director", StoredText.capChars(problems.joinToString(" "), StoredText.MAX_REASON_CHARS), directorId)
                history = history + ChatMessage.user(prompt) + result.produced
                prompt = ctx.briefs.planCorrection(problems, planCap)
            }
        }
        // A Director that answered but could not write a usable plan twice still gets the work done: as one task, for every
        // model. (A Director whose model call failed is another matter: the work would fail the same way.)
        if (answered) {
            val why = StoredText.capChars(problems.joinToString(" "), StoredText.MAX_REASON_CHARS)
            ctx.journal.warn(planning.rootId, planning, ONE_TASK_PLAN, "The Director could not produce a usable plan ($why), so the objective is done as one task.", directorId)
            return Planned.Done(store(rt, planning, directorId, oneTaskPlan(planning, reviewOn), reviewOn, limits.maxTasks))
        }
        return Planned.Done(failObjective(rt, StoredText.capChars("The Director could not produce a usable plan. ${problems.joinToString(" ")}", StoredText.MAX_REASON_CHARS)))
    }

    /**
     * The plan used when a Director on a model on this phone could not write one: the whole objective as a single
     * task, given to whoever fits it best, reviewed when the owner wants reviews. The text is the owner's own, under
     * a sentence of the app's; nothing of the Director's unusable answer goes into it.
     */
    private fun oneTaskPlan(objective: TaskRecord, reviewOn: Boolean): ObjectivePlan = ObjectivePlan(
        interpretation = "",
        tasks = listOf(
            PlannedTask(
                key = "t1", title = objective.title.take(PlanParser.MAX_TITLE),
                instructions = ("Do everything the owner's objective asks, yourself, with your tools. The objective:\n" + objective.instructions.trim()).take(PlanParser.MAX_INSTRUCTIONS),
                completionCriteria = listOf("Everything the objective asks for is done"), skills = emptyList(), assignee = null, dependsOn = emptyList(), needsReview = reviewOn,
            ),
        ),
        finalInstructions = PlanParser.DEFAULT_FINAL_INSTRUCTIONS,
    )

    private suspend fun store(rt: ObjectiveRuntime, objective: TaskRecord, directorId: AgentId, plan: ObjectivePlan, reviewOn: Boolean, maxTasks: Int): Boolean {
        val snapshot = ctx.directory.snapshot()
        val team = snapshot.agents
        val blockedByLocalOnly = team.any {
            (it.availability as? com.aicontrolcenter.core.agents.AgentAvailability.Unavailable)?.reason ==
                com.aicontrolcenter.core.agents.UnavailableReason.BLOCKED_BY_LOCAL_ONLY_MODE
        }
        val load = ctx.runtimes.loads().toMutableMap()
        val overrides = ArrayList<String>()
        val idsByKey = plan.tasks.associate { it.key to ctx.ids.taskId() }
        val base = ctx.clock.now()
        val director = TaskRequester.Agent(directorId)
        val works = plan.tasks.mapIndexed { index, planned ->
            val at = base + index
            val record = TaskRecord(
                id = idsByKey.getValue(planned.key), rootId = objective.id, parentId = objective.id, kind = TaskKind.WORK,
                title = planned.title, instructions = planned.instructions, completionCriteria = planned.completionCriteria,
                requestedBy = director, status = TaskStatus.QUEUED, dependsOn = planned.dependsOn.map { idsByKey.getValue(it) },
                order = index, needsReview = planned.needsReview && reviewOn, createdAt = at, updatedAt = at,
            )
            when (val selection = ctx.selector.forWork(TaskNeeds(planned.title, planned.instructions, planned.skills, planned.assignee), team, load, models = snapshot.modelsById)) {
                is Selection.Chosen -> {
                    load[selection.agent.id] = (load[selection.agent.id] ?: 0) + 1
                    selection.overrode?.let { overrides += it }
                    folderWork(record, planned, selection.agent).copy(assignee = selection.agent.id, statusDetail = "Assigned to ${selection.agent.name}: ${selection.why}.")
                }
                // Local-only mode keeps the team's models off: the task waits, unassigned, and its turn pauses the objective
                // once with what to do (WorkSteps), using no attempt; it is not failed for it.
                is Selection.NoneSuitable -> if (blockedByLocalOnly) {
                    record.copy(statusDetail = "Waits: Local-only mode is on.")
                } else {
                    record.copy(
                        status = TaskStatus.FAILED, error = "No suitable agent: ${selection.reason}.", statusDetail = "No suitable agent: ${selection.reason}.", finishedAt = at,
                    )
                }
            }
        }
        val synthesisAt = base + works.size
        val synthesis = TaskRecord(
            id = ctx.ids.taskId(), rootId = objective.id, parentId = objective.id, kind = TaskKind.SYNTHESIS, title = SYNTHESIS_TITLE,
            instructions = synthesisInstructions(plan), completionCriteria = SYNTHESIS_CRITERIA, assignee = directorId,
            requestedBy = director, status = TaskStatus.QUEUED, statusDetail = "Waits until every task has finished.",
            order = works.size, createdAt = synthesisAt, updatedAt = synthesisAt,
        )
        val stored = rt.lock.withLockNonCancellable {
            val current = ctx.tasks.get(objective.id)?.takeIf { it.status == TaskStatus.RUNNING } ?: return@withLockNonCancellable null
            val updated = current.copy(statusDetail = "Working on ${works.size} task(s).", updatedAt = ctx.clock.now())
            ctx.tasks.upsertAll(works + synthesis + updated)
            updated
        } ?: return false
        works.forEach { ctx.journal.taskChanged(it, if (it.status == TaskStatus.FAILED) "Task could not be assigned" else "Task planned", if (it.status == TaskStatus.FAILED) Severity.WARNING else Severity.INFO) }
        // The Director named an agent without the tools the task needs: the log says who took it instead.
        overrides.forEach { ctx.journal.warn(stored.rootId, stored, ASSIGNEE_CHANGED, it, directorId) }
        val names = team.associate { it.profile.id to it.profile.name }
        val summary = buildString {
            append("Plan: ").append(plan.interpretation.ifBlank { stored.title })
            works.forEachIndexed { index, task ->
                append("\n${index + 1}. ${task.title} → ").append(task.assignee?.let { names[it] } ?: "nobody (${task.error})")
                if (task.needsReview) append(" (reviewed)")
                if (plan.tasks[index].key in plan.unreviewed) append(" (not reviewed: no task place left for its review)")
            }
        }
        ctx.journal.send(stored.rootId, stored, Participant.Agent(directorId), Participant.Owner, MessageType.STATUS, summary)
        if (plan.unreviewed.isNotEmpty()) {
            val skipped = works.filterIndexed { index, _ -> plan.tasks[index].key in plan.unreviewed }.joinToString(", ") { "\"${it.title}\"" }
            val note = "Not every task marked for review will be reviewed: each review takes a task place of its own, and the objective allows " +
                "$maxTasks tasks for ${works.size} planned. Reviews are kept in plan order; not reviewed: $skipped."
            ctx.journal.send(stored.rootId, stored, Participant.System, Participant.Owner, MessageType.STATUS, note)
            ctx.journal.warn(stored.rootId, stored, "Some tasks will not be reviewed", note, directorId)
        }
        return true
    }

    /** Fails the objective while it is still running; always returns false. */
    suspend fun failObjective(rt: ObjectiveRuntime, reason: String): Boolean {
        val failed = ctx.change(rt, rt.rootId, setOf(TaskStatus.RUNNING)) {
            it.copy(status = TaskStatus.FAILED, error = reason, statusDetail = "Planning failed.", finishedAt = ctx.clock.now())
        } ?: return false
        ctx.journal.taskChanged(failed, "Objective failed", Severity.WARNING)
        ctx.journal.send(failed.rootId, failed, failed.assignee?.let { Participant.Agent(it) } ?: Participant.System, Participant.Owner, MessageType.FAILURE, reason)
        return false
    }

    private fun synthesisInstructions(plan: ObjectivePlan): String = buildString {
        if (plan.interpretation.isNotBlank()) append("Interpretation: ").append(plan.interpretation.trim()).append("\n\n")
        append(plan.finalInstructions.trim())
    }

    /** The team as the Director's briefs show it: everyone but the Director, with what each one's tools let it do. */
    private fun roster(agents: List<com.aicontrolcenter.core.registry.AgentEntry>, directorId: AgentId): List<RosterEntry> =
        agents.filter { it.profile.id != directorId }.map {
            RosterEntry(it.profile.name, it.profile.kind.label, it.profile.description, it.profile.skills.toList(), it.availability.isReady, AgentSelector.abilities(registered(it.profile)))
        }

    /** [agent] with only the tools that are registered here (an id the app no longer has does nothing). */
    private fun registered(agent: com.aicontrolcenter.core.agents.AgentProfile) =
        agent.copy(toolIds = agent.toolIds.filterTo(LinkedHashSet()) { ctx.tools.byId(it) != null })

    /**
     * The planning brief's one line on which code can run here: JavaScript when an agent that can run now has the sandbox,
     * Python/Node/shell when one has Termux and Termux says it is set up ([com.aicontrolcenter.framework.tools.ToolReadiness]).
     */
    private suspend fun codeLine(agents: List<com.aicontrolcenter.core.registry.AgentEntry>, directorId: AgentId): String {
        val workers = agents.filter { it.profile.id != directorId && it.availability.isReady }.map { registered(it.profile) }
        val jsTool = ctx.tools.byId(JS_ID)
        val termuxTool = ctx.tools.byId(TERMUX_ID)
        val js = jsTool != null && workers.any { JS_ID in it.toolIds }
        val termux = termuxTool != null && workers.any { TERMUX_ID in it.toolIds } &&
            ((termuxTool as? com.aicontrolcenter.framework.tools.ToolReadiness)?.readyHere() ?: true)
        return PlanTexts.codeLine(js, termux, jsTool?.spec?.functionName ?: "scripts_run_js", termuxTool?.spec?.functionName ?: "termux_run")
    }

    /**
     * The one recovery of [failed], a planned task that failed for good (rule: no recovery of a replacement that failed
     * the same way, which the driver checks): the Director plans 0 to [PlanTexts.MAX_REPLACEMENTS] tasks in the plan's
     * answer shape, which are stored in its place, and the tasks that waited for it wait for them instead. Its record (a
     * message with an id of its own, [recoveryId]) is stored either way, so it is never asked twice; a daily limit pauses
     * the objective instead, and it is asked again on resume.
     */
    suspend fun recover(rt: ObjectiveRuntime, failed: TaskRecord) {
        val objective = ctx.tasks.get(rt.rootId)?.takeIf { it.status == TaskStatus.RUNNING } ?: return
        val directorId = objective.assignee
        val why = FinalDocument.whyNot(failed)
        // A Director whose provider is not answering just now is waited for, as a task waits for its own (review of
        // 7 December 2026): giving up for good over a short outage would cancel the tasks that wait for this one.
        var waits = 0
        var found: Readiness.Ready? = null
        while (found == null) {
            when (val readiness = directorId?.let { ctx.prepareChecked(it) }) {
                is Readiness.Ready -> found = readiness
                is Readiness.NotReady -> {
                    if (readiness.localOnly) {
                        ctx.pauseForLocalOnly(rt, "The Director cannot plan another way for \"${failed.title}\": ${readiness.reason}.")
                        return
                    }
                    if (!readiness.transient) return gaveUp(objective, failed, "the Director cannot plan now")
                    ctx.waits.until(rt, failed.id, ctx.clock.now() + ProviderWaits.waitMs(waits++, null))
                    if (ctx.tasks.get(rt.rootId)?.status != TaskStatus.RUNNING) return
                }
                null -> return gaveUp(objective, failed, "the Director cannot plan now")
            }
        }
        val ready: Readiness.Ready = found
        val settings = ctx.settings.get()
        val limits = ctx.limits(objective, settings)
        val reviewOn = objective.options?.reviewResults ?: true
        val snapshot = ctx.directory.snapshot()
        val tree = ctx.tasks.getTree(rt.rootId)
        val done = SynthesisStep.plannedWork(tree).filter { it.status == TaskStatus.COMPLETED }.map { it.title }
        val tools = StepRunner.offersTools(ready)
        val prompt = ctx.briefs.recover(
            objective, failed, failed.error ?: why, done, roster(snapshot.agents, ready.agent.id), ready.agent.name,
            codeLine(snapshot.agents, ready.agent.id), ctx.steps.briefBudget(ready, tools = tools),
        )
        ctx.runtimes.started(ready.agent.id, objective.id)
        val result = try {
            ctx.steps.run(
                ready, objective, objective.conversationId, prompt, json = true, limits = RunLimits(timeoutMs = ctx.taskTimeoutMs(ready, limits, settings)),
                label = "Task: Recovery · ${failed.title}", purpose = "a failed task and the team roster",
                screens = objective.options?.screenActionsAllowed ?: true, tools = tools,
            )
        } finally {
            ctx.runtimes.ended(ready.agent.id, objective.id)
        }
        ctx.account(rt, objective.id) { it.copy(usage = it.usage + result.usage) }
        val trouble = Trouble.of(result)
        if (trouble is Trouble.DailyLimit) {
            ctx.pauseForDailyLimit(rt, trouble.sentence)
            return
        }
        if (!result.ok) return gaveUp(objective, failed, "the Director could not plan it: ${(result.failure ?: "no answer").trimEnd('.')}")
        val plan = when (val reading = PlanParser.read(result.text, limits.maxTasks, reviewOn, maxPlanned = PlanTexts.MAX_REPLACEMENTS, allowEmpty = true)) {
            is PlanReading.Valid -> reading.plan
            is PlanReading.Invalid -> return gaveUp(objective, failed, "the Director's answer could not be used")
        }
        if (plan.tasks.isEmpty()) return gaveUp(objective, failed, "the Director found no other way")
        storeReplacements(rt, failed, plan, reviewOn)
    }

    /**
     * [record] of [planned], which [agent] takes: a step planned as a script that moves files into folders is told, in one
     * line, to use the move tools instead, and loses its criteria about the script ([FolderWork]); only when [agent] has them.
     */
    private fun folderWork(record: TaskRecord, planned: PlannedTask, agent: com.aicontrolcenter.core.agents.AgentProfile): TaskRecord {
        if (!AgentSelector.canMoveFiles(agent)) return record
        val moved = FolderWork.reroute(planned)
        return if (moved === planned) record else record.copy(instructions = moved.instructions, completionCriteria = moved.completionCriteria)
    }

    /** Stores [plan]'s tasks in [failed]'s place (ids [replacementId]), re-points the tasks that waited for it, and records it. */
    private suspend fun storeReplacements(rt: ObjectiveRuntime, failed: TaskRecord, plan: ObjectivePlan, reviewOn: Boolean) {
        val snapshot = ctx.directory.snapshot()
        val load = ctx.runtimes.loads().toMutableMap()
        val idsByKey = plan.tasks.mapIndexed { i, task -> task.key to replacementId(failed.id, i + 1) }.toMap()
        val base = ctx.clock.now()
        val replacements = plan.tasks.mapIndexed { index, planned ->
            val at = base + index
            val record = TaskRecord(
                id = idsByKey.getValue(planned.key), rootId = failed.rootId, parentId = failed.rootId, kind = TaskKind.WORK,
                title = planned.title, instructions = planned.instructions, completionCriteria = planned.completionCriteria,
                requestedBy = failed.requestedBy, status = TaskStatus.QUEUED,
                dependsOn = failed.dependsOn + planned.dependsOn.map { idsByKey.getValue(it) }, order = failed.order,
                needsReview = planned.needsReview && reviewOn, createdAt = at, updatedAt = at,
            )
            when (val selection = ctx.selector.forWork(TaskNeeds(planned.title, planned.instructions, planned.skills, planned.assignee), snapshot.agents, load, models = snapshot.modelsById)) {
                is Selection.Chosen -> {
                    load[selection.agent.id] = (load[selection.agent.id] ?: 0) + 1
                    folderWork(record, planned, selection.agent).copy(assignee = selection.agent.id, statusDetail = "Replaces \"${failed.title}\". Assigned to ${selection.agent.name}: ${selection.why}.")
                }
                is Selection.NoneSuitable -> record.copy(
                    status = TaskStatus.FAILED, error = "No suitable agent: ${selection.reason}.", statusDetail = "No suitable agent: ${selection.reason}.", finishedAt = at,
                )
            }
        }
        val ids = replacements.map { it.id }
        val names = snapshot.agents.associate { it.profile.id to it.profile.name }
        val stored = rt.lock.withLockNonCancellable {
            val objective = ctx.tasks.get(failed.rootId)?.takeIf { it.status == TaskStatus.RUNNING } ?: return@withLockNonCancellable null
            // The tasks that waited for the failed one wait for its replacements instead.
            val repointed = ctx.tasks.getTree(failed.rootId).filter { failed.id in it.dependsOn && !it.status.isFinished }
                .map { t -> t.copy(dependsOn = t.dependsOn.flatMap { if (it == failed.id) ids else listOf(it) }.distinct(), updatedAt = base) }
            ctx.tasks.upsertAll(replacements + repointed)
            objective
        } ?: return
        replacements.forEach { ctx.journal.taskChanged(it, if (it.status == TaskStatus.FAILED) "Task could not be assigned" else "Task planned", if (it.status == TaskStatus.FAILED) Severity.WARNING else Severity.INFO) }
        val body = buildString {
            append("\"").append(failed.title).append("\" ").append(FinalDocument.whyNot(failed).trimEnd('.')).append(". Done another way instead:")
            replacements.forEachIndexed { i, t -> append("\n${i + 1}. ${t.title} → ").append(t.assignee?.let { names[it] } ?: "nobody (${t.error})") }
        }
        record(stored, failed, body)
    }

    /** Records, with no model call, that [failed] (a replacement) is not tried another way: it was itself the other way. */
    suspend fun notAgain(objective: TaskRecord, failed: TaskRecord) = gaveUp(objective, failed, "it was already the other way of doing a failed task")

    /** Records that [failed] is not done another way, and [why]. */
    private suspend fun gaveUp(objective: TaskRecord, failed: TaskRecord, why: String) =
        record(objective, failed, "\"${failed.title}\" ${FinalDocument.whyNot(failed).trimEnd('.')}. Not tried another way: $why.")

    private suspend fun record(objective: TaskRecord, failed: TaskRecord, body: String) {
        val from = objective.assignee?.let { Participant.Agent(it) } ?: Participant.System
        ctx.journal.send(objective.rootId, objective, from, Participant.Owner, MessageType.STATUS, StoredText.capChars(body, StoredText.MAX_REASON_CHARS), id = recoveryId(failed.id))
        ctx.journal.taskChanged(failed, RECOVERY_ENTRY)
    }

    companion object {
        const val PLANNING_ROUNDS = 2

        /** Logged when the plan named an agent without the tools its task needs. */
        const val ASSIGNEE_CHANGED = "Assignee changed"

        /** Logged on a failed task once its recovery is decided. */
        const val RECOVERY_ENTRY = "Recovery decided"

        private val JS_ID = com.aicontrolcenter.core.ToolId("scripts.run_js")
        private val TERMUX_ID = com.aicontrolcenter.core.ToolId("termux.run")

        /** The record of [failed]'s recovery: one per failed task, which the message store keeps once. */
        fun recoveryId(failed: com.aicontrolcenter.core.TaskId) = com.aicontrolcenter.core.MessageId("${failed.value}_recovery")

        /** The [n]th replacement of [failed]: its id names the task it replaces ([replaced]). */
        fun replacementId(failed: com.aicontrolcenter.core.TaskId, n: Int) = com.aicontrolcenter.core.TaskId("${failed.value}_r$n")

        /** The task [id] replaces, when it is a replacement. */
        fun replaced(id: com.aicontrolcenter.core.TaskId): com.aicontrolcenter.core.TaskId? =
            REPLACEMENT.matchEntire(id.value)?.groupValues?.get(1)?.let { com.aicontrolcenter.core.TaskId(it) }

        private val REPLACEMENT = Regex("^(.+)_r\\d+$")

        /**
         * Whether [failed] may be done another way: it failed at the work itself (an empty or cut-off answer, a run that
         * went round in circles, the same failure again and again). Not when it ran out of time, the Director already
         * decided against it, its model or provider could not answer (a replacement on the same team would meet the
         * same), the owner stopped it, nobody could take it, or an error inside the app stopped it.
         */
        fun recoverable(failed: TaskRecord): Boolean {
            if (failed.status != TaskStatus.FAILED) return false
            val error = failed.error ?: return false
            return NOT_RECOVERABLE.none { error.contains(it, ignoreCase = true) }
        }

        private val NOT_RECOVERABLE = listOf(
            "The Director decided", " could not work: ", "An error inside the app", "No agent could take", "No suitable agent",
            "The run was stopped", "stopped by the owner", "reached its limit", "ran out of time",
        )

        /** The log entry of an objective done as one task because its on-phone Director wrote no usable plan. */
        const val ONE_TASK_PLAN = "Done as one task"
        const val SYNTHESIS_TITLE = "Final result"
        val SYNTHESIS_CRITERIA = listOf("Answers the objective directly", "States plainly what could not be completed and why")
    }
}
