package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.SpaceId
import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.agents.AgentProfile
import com.aicontrolcenter.core.activity.Severity
import com.aicontrolcenter.core.settings.FrameworkSettings
import com.aicontrolcenter.core.taskId
import com.aicontrolcenter.core.tasks.MessageType
import com.aicontrolcenter.core.tasks.ObjectiveLimits
import com.aicontrolcenter.core.tasks.Participant
import com.aicontrolcenter.core.tasks.ReviewDecision
import com.aicontrolcenter.core.tasks.TaskKind
import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskRequester
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.agents.RunLimits
import com.aicontrolcenter.framework.agents.TaskCallBudget
import com.aicontrolcenter.framework.memory.MemoryTools
import com.aicontrolcenter.framework.orchestration.OrchestrationContext.Companion.WORKING
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Runs WORK tasks: the planned ones the scheduler starts, and the delegated ones a teammate's
 * team_delegate call runs. One call is one attempt; it leaves the task COMPLETED, IN_REVIEW
 * (with its review task created in the same transaction), QUEUED for another attempt or a
 * revision, or finally FAILED or TIMED_OUT.
 *
 * Every state change is stored before anything acts on it, and only while the task still has
 * the status this step expects: when the owner paused or cancelled the task meanwhile, the
 * step leaves the owner's decision in place and records nothing over it.
 *
 * Cancellation (pause, cancel, a time limit of the objective) writes no status here: whoever
 * cancels decides the status, and has written it before cancelling.
 *
 * Phase 6: a run stopped by today's limit of model answers, tokens or money pauses the whole
 * objective and uses no attempt (rule 6); a provider that is only not answering, or asks the app
 * to slow down, makes the task wait and be tried again later, also without using an attempt
 * (R4 part 1); an agent that cannot run only because its provider is not answering waits for it
 * too, never handing its task to an agent farther from the phone (rule 25).
 */
internal class WorkSteps(private val ctx: OrchestrationContext) {

    /**
     * Runs one attempt of [taskId]. [notAfter] bounds it further than the task time limit: a
     * delegated task gets no more time than the task that delegated it has left.
     */
    suspend fun run(rt: ObjectiveRuntime, taskId: TaskId, notAfter: Long? = null) {
        val queued = ctx.tasks.get(taskId) ?: return
        val objective = ctx.tasks.get(queued.rootId) ?: return
        val settings = ctx.settings.get()
        val limits = ctx.limits(objective, settings)
        val delegated = queued.delegationChain.isNotEmpty()

        val ready = when (val choice = chooseAgent(queued, delegated)) {
            is Readiness.Ready -> choice
            is Readiness.NotReady -> {
                if (choice.transient) {
                    ctx.waitForProvider(rt, queued, ProviderWaits.named(choice.provider, "The provider"), null, setOf(TaskStatus.QUEUED, TaskStatus.RUNNING))
                    return
                }
                // Local-only mode stops the team's cloud models: the objective pauses and says so once, using no attempt.
                if (choice.localOnly) {
                    ctx.pauseForLocalOnly(rt, "No agent could take \"${queued.title}\": ${choice.reason}.")
                    return
                }
                return finalFailure(rt, queued, TaskStatus.FAILED, "No agent could take this task: ${choice.reason}.")
            }
        }
        // Its provider asked the app to slow down for another step: this one waits with it instead of probing it (INT-1).
        if (ctx.waitIfHeld(rt, queued, ready.provider, ready.providerName, setOf(TaskStatus.QUEUED, TaskStatus.RUNNING))) return
        val agent = ready.agent
        val conversationId = queued.conversationId ?: ctx.transcripts.open(agent.id, "Task · ${queued.title}")
        if (queued.conversationId != null) ctx.transcripts.note(conversationId, restartNote(queued))
        val now = ctx.clock.now()
        // No time limit of its own; a delegated task gets no more time than the task that delegated it has left (if any).
        val timeoutMs = ctx.taskTimeoutMs(ready, limits, settings).let { own -> notAfter?.let { minOf(own, (it - now).coerceAtLeast(1)) } ?: own }
        val task = ctx.change(rt, taskId, setOf(TaskStatus.QUEUED, TaskStatus.RUNNING)) {
            it.copy(
                status = TaskStatus.RUNNING, assignee = agent.id, conversationId = conversationId,
                startedAt = it.startedAt ?: now, finishedAt = null, deadlineAt = ObjectiveLimits.deadlineAfter(now, timeoutMs), retryAt = null,
                statusDetail = "${agent.name} is working, ${ready.destination}.",
            )
        } ?: return
        ctx.journal.taskChanged(task, if (task.attempt == 0 && task.revisionRound == 0) "Task started" else "Task restarted")
        if (queued.startedAt == null) ctx.journal.countStats(agent.id) { it.copy(tasksAssigned = it.tasksAssigned + 1) }
        if (!delegated) {
            ctx.journal.send(task.rootId, task, ctx.assigner(task), Participant.Agent(agent.id), MessageType.ASSIGNMENT, assignmentBody(task))
        }

        // A run that answers a review does not ask the owner: the reviewer's points are the author's to deal with.
        val tools = teamTools(agent, settings).let { if (ReviewPolicy.ownerQuestionsAllowed(task)) it else it - TeamTools.ASK_OWNER_ID }
        val ledger = ledgerFor(task)
        // A run of this task that did not finish (an error, the money limit, a provider that did not answer) is gone on from,
        // not started over, when the same agent works on the same model again.
        val carry = rt.carried.remove(task.id)?.takeIf { it.agentId == agent.id && it.modelId == ready.modelId }
        val history = carry?.history.orEmpty()
        val brief = if (carry != null) ctx.briefs.goOn(carry.why) else ctx.briefs.work(
            WorkBrief(
                objective = objective, task = task, assignedBy = assignerName(task), delegated = delegated,
                dependencies = task.dependsOn.mapNotNull { ctx.tasks.get(it) }.filter { it.status == TaskStatus.COMPLETED }
                    .map { SourceResult(it, authorName(it.assignee), ReviewSteps.noteOn(it)) },
                previousFailure = task.error, feedback = feedback(task),
                canAsk = TeamTools.ASK_ID in tools, canDelegate = TeamTools.DELEGATE_ID in tools,
                notes = notesFor(task), canAskOwner = TeamTools.ASK_OWNER_ID in tools,
                files = filesSection(ready, task, objective),
            ),
            ctx.steps.briefBudget(ready, tools),
        )
        val saveKnowledge = objective.options?.saveKnowledge == true
        // Shared with the teammates' answers to this run's questions, which count against its limits.
        val budget = TaskCallBudget().also { rt.callBudgets[task.id] = it }
        ctx.runtimes.started(agent.id, task.id)
        val onTool: suspend (com.aicontrolcenter.framework.tools.ToolExecution) -> Unit = { execution ->
            // The app's own record of what the run did to files and which code it ran: what the proof check reads.
            ledger.record(execution, ctx.clock.now())
            if (execution.spec?.id == MemoryTools.SHARE_ID && execution.outcome.ok) {
                // Shared into a knowledge space: every agent the owner lets read it can use it from now on.
                val space = ((execution.outcome.data as? JsonObject)?.get("spaceId") as? JsonPrimitive)?.takeIf { it.isString }?.content
                val to = space?.let { Participant.Space(SpaceId(it)) } ?: Participant.System
                ctx.journal.send(task.rootId, task, Participant.Agent(agent.id), to, MessageType.MEMORY_SHARE, execution.outcome.content)
            }
        }
        val runLimits = RunLimits(timeoutMs = timeoutMs)
        val screens = objective.options?.screenActionsAllowed ?: true
        val result = try {
            ctx.steps.run(
                ready, task, conversationId, brief, history = history, extraTools = tools, callBudget = budget,
                limits = runLimits, screens = screens, memorySave = saveKnowledge, onTool = onTool,
            )
        } finally {
            rt.callBudgets.remove(task.id, budget)
            ctx.runtimes.ended(agent.id, task.id)
        }
        ctx.account(rt, task.id) { it.copy(usage = it.usage + result.usage) }
        if (!result.ok && result.produced.any { it.role == com.aicontrolcenter.core.llm.ChatRole.TOOL }) {
            val why = result.failure ?: "The previous run stopped before it finished."
            rt.carried[task.id] = CarriedWork(agent.id, ready.modelId, history + com.aicontrolcenter.core.llm.ChatMessage.user(brief) + result.produced, why)
        }
        when (val trouble = Trouble.of(result)) {
            is Trouble.DailyLimit -> ctx.pauseForDailyLimit(rt, trouble.sentence)
            // Waits a few times at most; then, or for a used-up quota, it is an ordinary failed attempt (INT-1).
            is Trouble.Passing ->
                if (ctx.mayWait(rt, task.id, ready.provider, trouble.error)) {
                    ctx.waitForProvider(rt, task, ProviderWaits.named(ready.provider, ready.providerName), trouble.error, WORKING)
                } else {
                    failed(rt, task, agent, result, limits.maxTaskAttempts)
                }
            null -> {
                ctx.providerAnswered(rt, task.id, ready.provider)
                if (result.ok) {
                    val conversation = history + com.aicontrolcenter.core.llm.ChatMessage.user(brief) + result.produced
                    val checked = proved(rt, task, ready, ledger, conversationId, conversation, result.text) { prompt, past ->
                        ctx.runtimes.started(agent.id, task.id)
                        try {
                            ctx.steps.run(
                                ready, task, conversationId, prompt, history = past, extraTools = tools, callBudget = budget,
                                limits = runLimits, screens = screens, memorySave = saveKnowledge, onTool = onTool,
                            )
                        } finally {
                            ctx.runtimes.ended(agent.id, task.id)
                        }
                    }
                    finished(rt, task, ready, checked.first, limits.maxTasks, checked.second)
                } else {
                    failed(rt, task, agent, result, limits.maxTaskAttempts)
                }
            }
        }
    }

    /** [taskId]'s record of file changes and code runs in this process, or null when it has none. */
    fun ledger(taskId: TaskId): ChangeLedger? = ledgers[taskId]

    /** Forgets the records of an objective's tasks once it has ended. */
    fun forget(rootId: TaskId) {
        ledgers.entries.removeIf { it.value.rootId == rootId }
    }

    private val ledgers = java.util.concurrent.ConcurrentHashMap<TaskId, ChangeLedger>()

    private fun ledgerFor(task: TaskRecord): ChangeLedger = ledgers.computeIfAbsent(task.id) { ChangeLedger(task.title, task.rootId) }

    /**
     * The proof check ([ProofCheck]) of [text], [task]'s result: what is missing gets ONE follow-up run ([followUp], in the
     * same conversation, [conversation]); what is still missing after it is said on the result, which is then used as
     * [ProofCheck.NOT_VERIFIED] (at once when the agent has no tool to fix it). Returns the result to store and the note for its status line (null: all checked).
     */
    private suspend fun proved(
        rt: ObjectiveRuntime,
        task: TaskRecord,
        ready: Readiness.Ready,
        ledger: ChangeLedger,
        conversationId: com.aicontrolcenter.core.ConversationId,
        conversation: List<com.aicontrolcenter.core.llm.ChatMessage>,
        text: String,
        followUp: suspend (String, List<com.aicontrolcenter.core.llm.ChatMessage>) -> StepResult,
    ): Pair<String, String?> {
        val current = ctx.tasks.get(task.id) ?: task
        val canRun = AgentSelector.canRunCode(ready.agent)
        val others = othersChanged(task, ledger)
        val problems = ProofCheck.missing(current, text, ledger, canRun, others, probe(ready, current))
        if (problems.isEmpty()) {
            val unrun = ProofCheck.unrunCode(ledger, canRun) ?: return text to null
            return ProofCheck.marked(text, listOf(unrun)) to unrun
        }
        // An agent that can neither save files nor run code cannot do it now either: no follow-up, said at once.
        if (!canRun && !AgentSelector.canWriteFiles(ready.agent)) return ProofCheck.marked(text, problems) to "not verified: ${problems.joinToString(" ")}"
        ctx.change(rt, task.id, WORKING) { it.copy(statusDetail = "${ready.agent.name} is finishing it: ${problems.joinToString(" ")}") }
            ?.let { ctx.journal.taskChanged(it, PROOF_MISSED) }
        val more = followUp(ProofCheck.followUp(problems), conversation)
        ctx.account(rt, task.id) { it.copy(usage = it.usage + more.usage) }
        val answer = if (more.ok) more.text else text
        val left = ProofCheck.missing(current, answer, ledger, canRun, others, probe(ready, current))
        if (left.isEmpty()) return answer to null
        return ProofCheck.marked(answer, left) to "not verified: ${left.joinToString(" ")}"
    }

    /** Another task of [task]'s objective changed a file or folder, or ran code, in this process. */
    private fun othersChanged(task: TaskRecord, ledger: ChangeLedger): Boolean =
        ledgers.values.any { it !== ledger && it.rootId == task.rootId && it.changedSomething() }

    /** Reads a workspace file's state for the proof check, through the agent's own `workspace_list` (UNKNOWN without it). */
    private fun probe(ready: Readiness.Ready, task: TaskRecord): suspend (String) -> FileState {
        val listed = HashMap<String, List<Pair<String, Long?>>?>()
        return { name ->
            val parent = name.substringBeforeLast('/', "")
            val entries = if (parent in listed) listed[parent] else listing(ready, task, parent).also { listed[parent] = it }
            when {
                entries == null -> if (parent.isEmpty()) FileState.UNKNOWN else FileState.MISSING
                else -> entries.firstOrNull { it.first.equals(name, ignoreCase = true) }?.let { (_, size) -> if (size == 0L) FileState.EMPTY else FileState.PRESENT } ?: FileState.MISSING
            }
        }
    }

    /**
     * The entries of workspace folder [path] (path, size; null size for a folder), read by the app with the agent's own
     * `workspace_list`; null when it cannot look (no such tool, refused) or the folder does not exist.
     */
    private suspend fun listing(ready: Readiness.Ready, task: TaskRecord, path: String): List<Pair<String, Long?>>? {
        if (LIST_ID !in ready.agent.toolIds) return null
        val spec = ctx.tools.byId(LIST_ID)?.spec ?: return null
        val call = com.aicontrolcenter.core.llm.ToolCallRequest(
            "app-list", spec.functionName,
            kotlinx.serialization.json.buildJsonObject { if (path.isNotEmpty()) put("path", JsonPrimitive(path)) },
        )
        val execution = ctx.steps.frameworkCall(ready, task, null, call)
        if (!execution.outcome.ok) return null
        val array = execution.outcome.data as? kotlinx.serialization.json.JsonArray ?: return null
        return array.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val entryPath = (o["path"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            val folder = (o["folder"] as? JsonPrimitive)?.content == "true"
            entryPath to if (folder) null else ((o["size"] as? JsonPrimitive)?.content?.toLongOrNull() ?: -1L)
        }
    }

    /**
     * The work brief's "## Files" lines ([PlanTexts.MAX_FILE_LINES] at most, each path and title cut short: about 1,400
     * characters at the very most): what this objective's other tasks wrote, then the workspace's top level (not when the
     * task names its files). Only for an agent that can list files, and only where files matter: earlier tasks
     * wrote some, or the objective or task speaks of files. Read by the app, never by a model call.
     */
    private suspend fun filesSection(ready: Readiness.Ready, task: TaskRecord, objective: TaskRecord): List<String> {
        if (LIST_ID !in ready.agent.toolIds) return emptyList()
        val written = LinkedHashMap<String, String>()
        ctx.tasks.getTree(task.rootId).filter { it.id != task.id && it.kind == TaskKind.WORK }.sortedBy { it.order }.forEach { t ->
            ledgers[t.id]?.changedFiles()?.forEach { written[it] = t.title }
        }
        val words = "${objective.instructions}\n${task.title}\n${task.instructions}\n${task.completionCriteria.joinToString("\n")}"
        if (written.isEmpty() && !WorkNeeds.files(words)) return emptyList()
        // A task that names its files knows where to look: the workspace's top level is not listed for it (fewer tokens).
        val ownWords = "${task.title}\n${task.instructions}\n${task.completionCriteria.joinToString("\n")}"
        // Null: not listed (skipped, or the app could not look). Only a listing that ran and found nothing says "empty".
        val top = if (ProofCheck.namedFiles(ownWords).isEmpty()) listing(ready, task, "") else null
        val lines = ArrayList<String>()
        for ((path, by) in written) lines += "- \"${label(path)}\": written by \"${DataBlock.cleanLabel(by.take(FILE_TITLE_CHARS))}\""
        for ((path, size) in top.orEmpty()) {
            if (path in written) continue
            lines += if (size == null) "- \"${label(path)}/\" (folder)" else "- \"${label(path)}\" (${sizeText(size)})"
        }
        // Bench p9b runs 3 and 6: "The workspace is empty." went to a Writer whose task named notes-dump.txt, which was there.
        if (lines.isEmpty()) return if (top != null) listOf("- The workspace is empty.") else emptyList()
        val max = PlanTexts.MAX_FILE_LINES
        return if (lines.size <= max) lines else lines.take(max - 1) + "- and ${lines.size - (max - 1)} more"
    }

    private fun label(path: String): String = DataBlock.cleanLabel(path).let { if (it.length <= FILE_PATH_CHARS) it else "…" + it.takeLast(FILE_PATH_CHARS - 1) }

    private fun sizeText(bytes: Long): String = when {
        bytes < 0 -> "size unknown"
        bytes < 1024 -> "$bytes bytes"
        bytes < 1024 * 1024 -> "${(bytes + 512) / 1024} KB"
        else -> "${(bytes + 512 * 1024) / (1024 * 1024)} MB"
    }

    /**
     * The stored assignee when it can run; otherwise, for planned work, the best other agent. A delegated task keeps the
     * agent it was handed to. An assignee that cannot run only because its provider is not answering is waited for
     * (after its provider was checked again, D28): its task is never handed to another agent, which could be farther
     * from the phone (rule 25).
     */
    private suspend fun chooseAgent(task: TaskRecord, delegated: Boolean): Readiness {
        val assigned = task.assignee?.let { ctx.prepareChecked(it) }
        if (assigned is Readiness.Ready) return assigned
        if (assigned is Readiness.NotReady && assigned.transient) return assigned
        if (delegated && assigned != null) return assigned
        val snapshot = ctx.directory.snapshot()
        val selection = ctx.selector.forWork(TaskNeeds(task.title, task.instructions), snapshot.agents, ctx.runtimes.loads(), exclude = setOfNotNull(task.assignee), models = snapshot.modelsById)
        return when (selection) {
            is Selection.Chosen -> ctx.steps.prepare(selection.agent.id)
            is Selection.NoneSuitable -> (assigned as? Readiness.NotReady)?.let { Readiness.NotReady(it.reason, localOnly = it.localOnly) }
                ?: Readiness.NotReady(
                    selection.reason,
                    // Nobody can take it because Local-only mode keeps the team's models off: a pause, not a failure.
                    localOnly = snapshot.agents.any {
                        (it.availability as? com.aicontrolcenter.core.agents.AgentAvailability.Unavailable)?.reason ==
                            com.aicontrolcenter.core.agents.UnavailableReason.BLOCKED_BY_LOCAL_ONLY_MODE
                    },
                )
        }
    }

    /** The owner's notes a brief for [task] holds: the objective's, the task's own and its parent's (rule 24). */
    suspend fun notesFor(task: TaskRecord, also: TaskRecord? = null): List<BriefNote> {
        val about = setOfNotNull(task.rootId, task.id, task.parentId, also?.id, also?.parentId)
        return ctx.ownerNotes(task.rootId).filter { it.taskId == null || it.taskId in about }.map { it.id.value to it.body }
    }

    private suspend fun finished(rt: ObjectiveRuntime, task: TaskRecord, ready: Readiness.Ready, text: String, maxTasks: Int, note: String? = null) {
        val agent = ready.agent
        val noted = note?.let { "; ${it.trimEnd('.')}" }.orEmpty()
        rt.waitsSoFar.remove(task.id)
        val objective = ctx.tasks.get(task.rootId) ?: return
        val reviewOn = objective.options?.reviewResults ?: true
        val wantsReview = reviewOn && task.needsReview && task.delegationChain.isEmpty()
        var reviewer: AgentProfile? = null
        var unreviewed: String? = null
        // C4: the agents that helped the author do not review it, unless nobody else can.
        val helpers = if (wantsReview) contributors(task) else emptySet()
        val stored = rt.lock.withLockNonCancellable {
            val current = ctx.tasks.get(task.id)?.takeIf { it.status in WORKING } ?: return@withLockNonCancellable null
            val now = ctx.clock.now()
            val withResult = current.copy(result = text, error = null, updatedAt = now)
            if (!wantsReview) return@withLockNonCancellable completed(withResult, "Completed by ${agent.name}$noted.").also { ctx.tasks.upsert(it) }
            val tree = ctx.tasks.getTree(task.rootId)
            val needs = TaskNeeds(current.title, current.instructions)
            // The plan kept a place for this task's first review; later rounds need a free one.
            val limitProblem = if (ObjectiveLimits.isLimited(maxTasks) && ctx.committedTasks(tree, current.id) >= maxTasks) "the objective has reached its limit of $maxTasks tasks" else null
            val snapshot = ctx.directory.snapshot()
            val selection = ctx.selector.forReview(
                needs, agent.id, snapshot.agents, ctx.runtimes.loads(), contributors = helpers + tree.filter { it.parentId == current.id && it.kind == TaskKind.WORK }.mapNotNull { it.assignee },
                previousReviewer = current.reviews.lastOrNull()?.reviewer, authorModel = ready.modelId, models = snapshot.modelsById,
            )
            if (limitProblem == null && selection is Selection.Chosen) {
                reviewer = selection.agent
                val same = if (selection.modelId == ready.modelId) SAME_MODEL else ""
                val review = reviewTask(current, selection.agent, ReviewKind.REVIEW, "Check the result of \"${current.title}\" against its completion criteria.", now)
                    .let { it.copy(statusDetail = "Waiting to review$same.") }
                val inReview = withResult.copy(status = TaskStatus.IN_REVIEW, statusDetail = "Waiting for ${selection.agent.name}'s review$same.")
                ctx.tasks.upsertAll(listOf(inReview, review))
                inReview
            } else {
                unreviewed = limitProblem ?: (selection as Selection.NoneSuitable).reason
                completed(withResult, "Completed by ${agent.name}$noted; not reviewed: $unreviewed.").also { ctx.tasks.upsert(it) }
            }
        } ?: return
        val to = ctx.assigner(stored)
        val chosen = reviewer
        if (chosen != null) {
            ctx.journal.taskChanged(stored, "Result ready for review")
            ctx.journal.send(stored.rootId, stored, Participant.Agent(agent.id), to, MessageType.FINDINGS, summaryBody("Result ready for review", stored))
            val director = objective.assignee
            ctx.journal.send(
                stored.rootId, stored, director?.let { Participant.Agent(it) } ?: Participant.System, Participant.Agent(chosen.id),
                MessageType.REVIEW_REQUEST, "Please review \"${stored.title}\" by ${agent.name} against its completion criteria.",
            )
            return
        }
        unreviewed?.let { ctx.journal.limitReached(stored.rootId, stored, "\"${stored.title}\" was used without review: $it.") }
        ctx.journal.taskChanged(stored, "Task completed")
        ctx.journal.send(stored.rootId, stored, Participant.Agent(agent.id), to, MessageType.COMPLETION, summaryBody("Completed", stored), hop = stored.delegationChain.size)
        ctx.journal.countFinished(stored)
    }

    /** The agents that answered [task]'s questions (C4); the assignees of its delegated parts are read with the tree. */
    private suspend fun contributors(task: TaskRecord): Set<AgentId> =
        ctx.messages.listOfTypes(task.rootId, setOf(MessageType.ASSISTANCE_RESPONSE), task.id)
            .mapNotNull { (it.from as? Participant.Agent)?.agentId }.toSet()

    /**
     * A failed attempt. The task is tried again, with no count of attempts (the owner's decision of 5 December 2026), until
     * the stuck guard stops it: the same failure [SAME_FAILURE_IN_A_ROW] times in a row, or running out of time (a delegated
     * task's deadline, or a limit the owner set). An older limit of attempts, if one is given, still holds.
     */
    private suspend fun failed(rt: ObjectiveRuntime, task: TaskRecord, agent: AgentProfile, result: StepResult, maxAttempts: Int) {
        rt.waitsSoFar.remove(task.id)
        val reason = result.failure ?: "The task did not produce a result."
        val timedOut = result.end == StepEnd.TIMED_OUT
        val sameBefore = sameFailuresInARow(task, reason)
        val stuck = sameBefore + 1 >= SAME_FAILURE_IN_A_ROW
        val stored = ctx.change(rt, task.id, WORKING) { current ->
            val now = ctx.clock.now()
            if (!timedOut && !stuck && current.attempt + 1 < maxAttempts) {
                current.copy(status = TaskStatus.QUEUED, attempt = current.attempt + 1, error = reason, statusDetail = "Attempt ${current.attempt + 1} did not succeed; trying again. $reason")
            } else {
                current.copy(
                    status = if (timedOut) TaskStatus.TIMED_OUT else TaskStatus.FAILED, error = reason, finishedAt = now,
                    statusDetail = when {
                        timedOut -> "Ran out of time."
                        stuck -> "Stopped after ${current.attempt + 1} attempts: it failed the same way $SAME_FAILURE_IN_A_ROW times in a row."
                        else -> "Failed after ${current.attempt + 1} attempt(s)."
                    },
                )
            }
        } ?: return
        val final = stored.status.isFinished
        ctx.journal.taskChanged(stored, if (final) (if (timedOut) "Task timed out" else "Task failed") else "Task will be retried", if (final) Severity.WARNING else Severity.INFO)
        ctx.journal.send(stored.rootId, stored, Participant.Agent(agent.id), ctx.assigner(stored), MessageType.FAILURE, "${stored.title}: $reason", hop = stored.delegationChain.size)
        if (final) ctx.journal.countFinished(stored)
    }

    /** How many of [task]'s last failures in a row (its FAILURE messages, newest first) failed like [reason]. */
    private suspend fun sameFailuresInARow(task: TaskRecord, reason: String): Int {
        val body = "${task.title}: $reason"
        val failures = ctx.messages.listOfTypes(task.rootId, setOf(MessageType.FAILURE), task.id)
            .sortedWith(compareBy({ it.at }, { it.id.value }))
            .map { it.body }
        return failures.asReversed().takeWhile { TeamGuards.similar(it, body) }.size
    }

    /** Fails a task that never started, for example because nobody can take it. */
    suspend fun finalFailure(rt: ObjectiveRuntime, task: TaskRecord, status: TaskStatus, reason: String) {
        val stored = ctx.change(rt, task.id, setOf(TaskStatus.QUEUED, TaskStatus.RUNNING)) {
            it.copy(status = status, error = reason, statusDetail = reason, finishedAt = ctx.clock.now())
        } ?: return
        ctx.journal.taskChanged(stored, "Task failed", Severity.WARNING)
        ctx.journal.send(stored.rootId, stored, Participant.System, ctx.assigner(stored), MessageType.FAILURE, "${stored.title}: $reason")
    }

    /**
     * The team tools offered to [agent] in a task, as its delegation policy allows and where they are registered; a
     * question to the owner while the owner allows agents' questions ([settings]: the run's own reading).
     */
    private fun teamTools(agent: AgentProfile, settings: FrameworkSettings): Set<ToolId> = buildSet {
        if (agent.delegation.canRequestAssistance && ctx.tools.byId(TeamTools.ASK_ID) != null) add(TeamTools.ASK_ID)
        if (agent.delegation.canDelegate && ctx.tools.byId(TeamTools.DELEGATE_ID) != null) add(TeamTools.DELEGATE_ID)
        if (ctx.tools.byId(TeamTools.ASK_OWNER_ID) != null && settings.agentQuestionsEnabled) add(TeamTools.ASK_OWNER_ID)
    }

    /** The last verdict, when it asked for changes that this attempt must address. */
    private suspend fun feedback(task: TaskRecord): ReviewFeedback? {
        val verdict = task.reviews.lastOrNull()?.takeIf { it.decision != ReviewDecision.APPROVED } ?: return null
        return ReviewFeedback(verdict, authorName(verdict.reviewer), task.result.takeIf { verdict.decision == ReviewDecision.REVISE })
    }

    private suspend fun assignerName(task: TaskRecord): String = when (val by = task.requestedBy) {
        is TaskRequester.Agent -> authorName(by.agentId)
        TaskRequester.Owner -> "the owner"
    }

    private suspend fun authorName(id: AgentId?): String = id?.let { ctx.agents.get(it)?.name } ?: "a former team member"

    private fun restartNote(task: TaskRecord): String = when {
        task.revisionRound > 0 && task.error == null -> "Revision round ${task.revisionRound} started."
        task.error != null -> "Attempt ${task.attempt + 1} started."
        else -> "Restarted from its brief."
    }

    private fun assignmentBody(task: TaskRecord): String {
        val what = when {
            task.revisionRound > 0 -> "Revise (round ${task.revisionRound})"
            task.attempt > 0 -> "Attempt ${task.attempt + 1}"
            else -> "New task"
        }
        return "$what: ${task.title}\n${task.instructions.lineSequence().firstOrNull().orEmpty()}"
    }

    private fun completed(task: TaskRecord, detail: String) =
        task.copy(status = TaskStatus.COMPLETED, statusDetail = detail, finishedAt = ctx.clock.now())

    companion object {
        /** A path in the "## Files" lines keeps at most this many characters (its end), a task title this many. */
        const val FILE_PATH_CHARS = 80
        const val FILE_TITLE_CHARS = 60

        /** A short summary of a result for a message: the first lines, cut. */
        fun summaryBody(what: String, task: TaskRecord): String {
            val result = task.result.orEmpty().trim()
            val excerpt = if (result.length <= SUMMARY_CHARS) result else result.take(SUMMARY_CHARS).trimEnd() + "…"
            return "$what: ${task.title}\n$excerpt".trim()
        }

        private const val SUMMARY_CHARS = 400

        /** The stuck guard of attempts: a task that fails the same way this many times in a row stops. */
        const val SAME_FAILURE_IN_A_ROW = 3

        /** C4: said of a review when the reviewer works on the same model as the author. */
        const val SAME_MODEL = " (same model as the author)"

        /** Logged when the proof check found something not done and the worker gets its one follow-up. */
        const val PROOF_MISSED = "Checked by the app: not done yet"

        private val LIST_ID = ToolId("workspace.list")
    }

    /** Builds a REVIEW task: a review by [reviewer], or the Director's arbitration. */
    fun reviewTask(work: TaskRecord, reviewer: AgentProfile, kind: ReviewKind, instructions: String, now: Long): TaskRecord = TaskRecord(
        id = ctx.ids.taskId(), rootId = work.rootId, parentId = work.id, kind = TaskKind.REVIEW,
        title = kind.prefix + work.title, instructions = instructions, completionCriteria = work.completionCriteria,
        assignee = reviewer.id, requestedBy = work.requestedBy, status = TaskStatus.QUEUED,
        statusDetail = if (kind == ReviewKind.REVIEW) "Waiting to review." else "Waiting for the Director's decision.",
        order = work.order, attempt = 0, createdAt = now, updatedAt = now,
    )
}

/** What a REVIEW task is for; told apart by the title prefix the framework gives it. */
internal enum class ReviewKind(val prefix: String) {
    REVIEW("Review: "),
    ARBITRATION("Decide: "),
    ;

    companion object {
        fun of(task: TaskRecord): ReviewKind = if (task.title.startsWith(ARBITRATION.prefix)) ARBITRATION else REVIEW
    }
}
