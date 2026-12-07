package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.activity.Severity
import com.aicontrolcenter.core.agents.AgentProfile
import com.aicontrolcenter.core.tasks.MessageType
import com.aicontrolcenter.core.tasks.ObjectiveLimits
import com.aicontrolcenter.core.tasks.Participant
import com.aicontrolcenter.core.tasks.ReviewDecision
import com.aicontrolcenter.core.tasks.ReviewVerdict
import com.aicontrolcenter.core.tasks.TaskKind
import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.agents.RunLimits

/**
 * Runs REVIEW tasks: a reviewer's check of a result, and the Director's arbitration when a
 * review does not converge. A review's verdict is applied to the reviewed task in the same
 * transaction as the review's completion, with the next step ([ReviewPolicy]) already decided:
 * accepted, back to its author for a revision or a new attempt, or on to the Director.
 *
 * When a review cannot be done at all (no reviewer can run, its runs keep failing the same way,
 * a task limit the owner set is reached), the result is used as it is and the task's status line says that it was
 * not reviewed and why, so the final document can say so. Holding back a finished result
 * because nobody could check it would lose work the owner asked for.
 *
 * Phase 6: today's limit reached pauses the objective (rule 6); a reviewer whose provider is not
 * answering, or asks the app to slow down, waits and is tried again without using an attempt (R4);
 * the reviewer is chosen as [AgentSelector.forReview] says (C4), and a review by an agent on the
 * same model as the author says so.
 *
 * Since the task bench of 6 December 2026 (three of eight objectives stuck in endless review): the reviewer and the fact
 * check read the workspace files the task touched ([ReviewEvidence]); a review round whose result and files did not
 * change since the last "revise" is not run again, and the result is used with the reviewer's concerns
 * ([STILL_CONCERNS]); so it is when the reviewer raises again what it raised before ([SameConcern]). No round is
 * counted: what ends the loop is that nothing moves.
 */
internal class ReviewSteps(private val ctx: OrchestrationContext, private val work: WorkSteps) {

    /**
     * What each reviewed task looked like when its last review ran ([ReviewProgress]). Kept while the app runs: after a
     * restart one more round may run before [SameConcern] or this sees that nothing moves.
     */
    private val reviewedStates = java.util.concurrent.ConcurrentHashMap<TaskId, Pair<Int, ReviewedState>>()

    suspend fun run(rt: ObjectiveRuntime, reviewId: TaskId) {
        val review = ctx.tasks.get(reviewId) ?: return
        val reviewed = review.parentId?.let { ctx.tasks.get(it) }
        if (reviewed == null || reviewed.status != TaskStatus.IN_REVIEW) {
            ctx.change(rt, reviewId, setOf(TaskStatus.QUEUED, TaskStatus.RUNNING)) {
                it.copy(status = TaskStatus.CANCELLED, error = "There was nothing left to review.", finishedAt = ctx.clock.now())
            }
            return
        }
        val objective = ctx.tasks.get(review.rootId) ?: return
        val settings = ctx.settings.get()
        val limits = ctx.limits(objective, settings)
        val kind = ReviewKind.of(review)
        // What the task wrote, read and names, as the app reads it now; and whether anything moved since the last "revise".
        val messages = if (kind == ReviewKind.REVIEW) reviewed.conversationId?.let { ctx.transcripts.messages(it) }.orEmpty() else emptyList()
        // The app's own record of the task's code runs (package A's ledger): the reviewer sees whether the code ran and how it ended.
        val ran = if (kind == ReviewKind.REVIEW) work.ledger(reviewed.id)?.runLine() else null
        val gathered = if (kind == ReviewKind.REVIEW) ReviewEvidence.gather(ctx.workspace, reviewed, messages, ReviewEvidence.OFF_PHONE_CHARS, ran) else null
        if (gathered != null) {
            val now = ReviewedState(reviewed.result.orEmpty(), gathered.fingerprint, gathered.text != null)
            val last = reviewed.reviews.lastOrNull()
            // Only a state seen by an earlier round counts (this round may be tried again after a wait).
            val before = reviewedStates[reviewed.id]?.takeIf { it.first < reviewed.reviews.size }?.second
            if (last?.decision == ReviewDecision.REVISE && before != null && ReviewProgress.unchanged(before, now, last.issues + last.summary)) {
                return usedWithConcerns(rt, review, reviewed, last, "nothing changed after the last review asked for changes")
            }
            reviewedStates[reviewed.id] = reviewed.reviews.size to now
        }

        val ready = when (val choice = chooseReviewer(review, reviewed, kind)) {
            is Readiness.Ready -> choice
            is Readiness.NotReady -> {
                if (choice.transient) {
                    ctx.waitForProvider(rt, review, ProviderWaits.named(choice.provider, "The provider"), null, setOf(TaskStatus.QUEUED, TaskStatus.RUNNING))
                    return
                }
                // Local-only mode stops the reviewer's cloud model: the objective pauses and says so once, using no attempt.
                if (choice.localOnly) {
                    ctx.pauseForLocalOnly(rt, "Nobody could review \"${reviewed.title}\": ${choice.reason}.")
                    return
                }
                return couldNotReview(rt, review, reviewed, kind, choice.reason)
            }
        }
        // Its provider asked the app to slow down for another step: this one waits with it (INT-1).
        if (ctx.waitIfHeld(rt, review, ready.provider, ready.providerName, setOf(TaskStatus.QUEUED, TaskStatus.RUNNING))) return
        // C4: said when the reviewer thinks with the same model as the author did.
        val same = if (kind == ReviewKind.REVIEW && sameModel(reviewed, ready)) WorkSteps.SAME_MODEL else ""
        val conversationId = review.conversationId ?: ctx.transcripts.open(ready.agent.id, "${kind.prefix.trim()} ${reviewed.title}")
        val now = ctx.clock.now()
        // A reviewer (or a deciding Director) on a model on this phone: no tools, the short brief, no time limit.
        val tools = StepRunner.offersTools(ready)
        val timeoutMs = ctx.taskTimeoutMs(ready, limits, settings)
        val started = ctx.change(rt, reviewId, setOf(TaskStatus.QUEUED, TaskStatus.RUNNING)) {
            it.copy(
                status = TaskStatus.RUNNING, assignee = ready.agent.id, conversationId = conversationId, startedAt = it.startedAt ?: now,
                deadlineAt = ObjectiveLimits.deadlineAfter(now, timeoutMs), retryAt = null, statusDetail = "${ready.agent.name} is reviewing$same, ${ready.destination}.",
            )
        } ?: return
        ctx.journal.taskChanged(started, if (kind == ReviewKind.REVIEW) "Review started" else "Arbitration started")
        val author = authorName(reviewed.assignee)
        val earlier = reviewed.reviews.map { it to authorName(it.reviewer) }
        val budget = ctx.steps.briefBudget(ready, tools = tools)
        val notes = work.notesFor(started, also = reviewed)
        val plan = ctx.tasks.getTree(reviewed.rootId).filter { it.kind == TaskKind.WORK && it.delegationChain.isEmpty() }.sortedBy { it.order }
        val content = if (kind == ReviewKind.REVIEW) {
            // What the author was given to work from, and the plan's other tasks, which are not this task's job.
            val inputs = reviewed.dependsOn.mapNotNull { id -> plan.firstOrNull { it.id == id } }.filter { it.status == TaskStatus.COMPLETED && !it.result.isNullOrBlank() }
                .map { SourceResult(it, authorName(it.assignee)) }
            val others = plan.filter { it.id != reviewed.id }.map { PlanMate(it.title, it.assignee?.let { id -> ctx.agents.get(id)?.name }) }
            // A small window gets a smaller excerpt of the same files.
            // Files the author only read go to a reviewer on the same model only: another provider never got them from the author.
            val withRead = same.isNotEmpty()
            val evidence = if (ready.onPhone || withRead) {
                ReviewEvidence.gather(ctx.workspace, reviewed, messages, if (ready.onPhone) ReviewEvidence.ON_PHONE_CHARS else ReviewEvidence.OFF_PHONE_CHARS, ran, withRead)
            } else gathered
            ReviewBrief(objective, reviewed, author, plan.indexOfFirst { it.id == reviewed.id } + 1, plan.size, earlier, notes, inputs, others, evidence?.text)
        } else null
        val brief = when (kind) {
            ReviewKind.REVIEW -> if (ready.onPhone) ctx.briefs.reviewOnPhone(content!!, budget) else ctx.briefs.review(content!!, budget)
            // Only the framework's own reason goes into the brief's text; what agents wrote is framed there.
            ReviewKind.ARBITRATION -> {
                val usedBy = plan.filter { reviewed.id in it.dependsOn }.map { PlanMate(it.title, it.assignee?.let { id -> ctx.agents.get(id)?.name }) }
                val content = ArbitrationBrief(objective, reviewed, author, earlier, arbitrationWhy(review), notes, usedBy)
                if (ready.onPhone) ctx.briefs.arbitrationOnPhone(content, budget) else ctx.briefs.arbitration(content, budget)
            }
        }
        ctx.runtimes.started(ready.agent.id, started.id)
        val result = try {
            ctx.steps.run(
                ready, started, conversationId, brief, json = true, limits = RunLimits(timeoutMs = timeoutMs),
                purpose = "a result of another agent for review", screens = objective.options?.screenActionsAllowed ?: true, tools = tools,
            )
        } finally {
            ctx.runtimes.ended(ready.agent.id, started.id)
        }
        ctx.account(rt, started.id) { it.copy(usage = it.usage + result.usage) }
        when (val trouble = Trouble.of(result)) {
            is Trouble.DailyLimit -> return run { ctx.pauseForDailyLimit(rt, trouble.sentence) }
            // Waits a few times at most; then, or for a used-up quota, it is an ordinary failed run (INT-1).
            is Trouble.Passing -> if (ctx.mayWait(rt, started.id, ready.provider, trouble.error)) {
                return run { ctx.waitForProvider(rt, started, ProviderWaits.named(ready.provider, ready.providerName), trouble.error, setOf(TaskStatus.RUNNING)) }
            }
            null -> ctx.providerAnswered(rt, started.id, ready.provider)
        }
        rt.waitsSoFar.remove(started.id)
        if (!result.ok) return runFailed(rt, started, reviewed, kind, result, limits.maxTaskAttempts)
        when (kind) {
            ReviewKind.REVIEW -> {
                // Every round is slow when the reviewer or the author works on a model on this phone: the owner's on-phone number holds.
                val phoneWork = ready.onPhone || ctx.onPhoneSide(settings).has(reviewed.assignee)
                val criteria = VerdictParser.review(result.text)
                // A result that states facts worth checking gets a second pass that checks only them (5 December 2026); only a
                // concrete mismatch it quotes sends the result back (6 December 2026).
                val checkable = "${reviewed.result.orEmpty()}\n${content!!.evidence.orEmpty()}"
                val reading = if (criteria is VerdictReading.Read && criteria.decision != ReviewDecision.REJECTED && FactCheck.worthChecking(checkable)) {
                    factChecked(rt, started, ready, conversationId, content, criteria, budget, timeoutMs, objective.options?.screenActionsAllowed ?: true, gathered?.privateText.orEmpty())
                } else criteria
                applyVerdict(rt, started, ready.agent, reading, ctx.revisionRounds(phoneWork, limits, settings), limits.maxTaskAttempts, limits.maxTasks, same)
            }
            ReviewKind.ARBITRATION -> applyArbitration(rt, started, ready.agent, VerdictParser.arbitration(result.text), withNote = ready.onPhone)
        }
    }

    /**
     * The fact-check pass over [content]'s result, by the same reviewer on the same model (on this phone: the checker, with
     * the thinking budget of a JSON call without tools). A pass that cannot be done leaves [criteria] to decide alone, and
     * says so; it is never a reason to hold the result back.
     */
    private suspend fun factChecked(
        rt: ObjectiveRuntime,
        review: TaskRecord,
        ready: Readiness.Ready,
        conversationId: com.aicontrolcenter.core.ConversationId,
        content: ReviewBrief,
        criteria: VerdictReading.Read,
        budget: Int,
        timeoutMs: Long,
        screens: Boolean,
        /** What came from the workspace: never search words ([FactLookup.publicOnly]). */
        privateText: String,
    ): VerdictReading.Read {
        if (ctx.tasks.get(review.id)?.status != TaskStatus.RUNNING) return criteria
        val lookedUp = lookedUp(rt, review, ready, conversationId, content, budget, timeoutMs, screens, privateText)
        if (ctx.tasks.get(review.id)?.status != TaskStatus.RUNNING) return criteria
        val brief = ctx.briefs.factCheck(content, budget, lookedUp)
        ctx.journal.taskChanged(review, "Fact check started")
        ctx.runtimes.started(ready.agent.id, review.id)
        val result = try {
            ctx.steps.run(
                ready, review, conversationId, brief, json = true, limits = RunLimits(timeoutMs = timeoutMs),
                purpose = "a result of another agent for a fact check", screens = screens, tools = false,
            )
        } finally {
            ctx.runtimes.ended(ready.agent.id, review.id)
        }
        ctx.account(rt, review.id) { it.copy(usage = it.usage + result.usage) }
        if (!result.ok) return criteria.copy(summary = "${criteria.summary} ${FactCheck.NOT_DONE}: ${result.failure ?: "no answer"}.")
        // The team's names are no evidence of a wrong fact (bench p11, run 3: "by Operator (Agent 2ca97aa8)").
        val agents = ctx.directory.snapshot().agents.mapTo(HashSet()) { it.profile.name }
        val reading = FactCheck.combine(criteria, FactCheck.read(result.text, content.work.result.orEmpty(), content.evidence.orEmpty(), agents))
        // Statements nobody could confirm are said in the summary; they are not a reason to revise (look-up rule).
        val notes = if (lookedUp != null) FactCheck.notes(result.text) else emptyList()
        return if (notes.isEmpty()) reading else reading.copy(summary = "${reading.summary} ${FactCheck.NOT_CONFIRMED} ${notes.joinToString("; ")}.")
    }

    /**
     * The look-up before the fact check ([FactLookup]), when the owner has it on, Phone operator is on, local-only mode is
     * off, the reviewer has the web search tool switched on, and the objective used none of the owner's private material
     * ([PrivateWork]; then the task says why it was not looked up): the checker
     * names what to search for in one JSON call without tools; the app keeps only checks whose words are public
     * ([FactLookup.publicOnly]: nothing from the workspace or the owner's notes that is not also in the objective or a web
     * page) and runs each search as the reviewer through the executor and the permission broker. What was found, as text
     * for the fact-check brief, or null when nothing was searched or found. Nothing that goes wrong here stops the review.
     */
    private suspend fun lookedUp(
        rt: ObjectiveRuntime,
        review: TaskRecord,
        ready: Readiness.Ready,
        conversationId: com.aicontrolcenter.core.ConversationId,
        content: ReviewBrief,
        budget: Int,
        timeoutMs: Long,
        screens: Boolean,
        privateText: String,
    ): String? {
        val settings = ctx.settings.get()
        // Local-only mode, or Phone operator off, would refuse every search: the call that names them is not made either.
        if (!settings.factLookup || settings.localOnlyMode || !settings.operatorEnabled) return null
        // The reviewer searches with its own tool, as the owner set it in the agent's settings: switched off, no look-up.
        if (FactLookup.SEARCH_TOOL !in (ctx.agents.get(ready.agent.id) ?: ready.agent).toolIds) return null
        // Search words come from the result: work that used the owner's private material is not looked up (no question asked).
        if (ctx.usedPrivateMaterial(review.rootId)) {
            val noted = ctx.change(rt, review.id, setOf(TaskStatus.RUNNING)) { it.copy(statusDetail = PrivateWork.SKIPPED) } ?: review
            ctx.journal.taskChanged(noted, "Fact look-up skipped")
            return null
        }
        ctx.runtimes.started(ready.agent.id, review.id)
        val result = try {
            ctx.steps.run(
                ready, review, conversationId, ctx.briefs.lookup(content, budget), json = true, limits = RunLimits(timeoutMs = timeoutMs),
                purpose = "statements of a result to look up before a fact check", screens = screens, tools = false,
            )
        } finally {
            ctx.runtimes.ended(ready.agent.id, review.id)
        }
        ctx.account(rt, review.id) { it.copy(usage = it.usage + result.usage) }
        if (!result.ok) return null
        val named = FactLookup.checks(result.text)
        // Only the public world is searched: the objective's words and web pages, never the owner's files or notes.
        val private = privateText + "\n" + ctx.ownerNotes(review.rootId).joinToString("\n") { it.body }
        val publicText = ctx.tasks.get(review.rootId)?.instructions.orEmpty() + "\n" + ctx.webText(review.rootId)
        val checks = FactLookup.publicOnly(named, publicText, private)
        if (checks.size < named.size) {
            ctx.journal.taskChanged(review, "Fact look-up: ${named.size - checks.size} of ${named.size} not searched (private words)")
        }
        if (checks.isEmpty()) return null
        ctx.journal.taskChanged(review, "Looking facts up on the web")
        val found = ArrayList<FactLookup.Found>()
        for ((i, check) in checks.withIndex()) {
            if (ctx.tasks.get(review.id)?.status != TaskStatus.RUNNING) return null
            val execution = ctx.steps.frameworkCall(ready, review, conversationId, FactLookup.call(check, i + 1))
            found += FactLookup.found(check, execution.outcome.ok, execution.outcome.content, execution.outcome.data)
        }
        ctx.account(rt, review.id) { it.copy(usage = it.usage + com.aicontrolcenter.core.tasks.TaskUsage(toolCalls = found.size)) }
        return FactLookup.text(found)
    }

    /**
     * The assigned reviewer when it can run, or waits for its provider (rule 25: never another agent then); otherwise the
     * best other reviewer (C4). An arbitration is the Director's.
     */
    private suspend fun chooseReviewer(review: TaskRecord, reviewed: TaskRecord, kind: ReviewKind): Readiness {
        val assigned = review.assignee?.let { ctx.prepareChecked(it) }
        if (assigned is Readiness.Ready || kind == ReviewKind.ARBITRATION) return assigned ?: Readiness.NotReady("the Director is not known")
        if (assigned is Readiness.NotReady && assigned.transient) return assigned
        val snapshot = ctx.directory.snapshot()
        val team = snapshot.agents.filter { it.profile.id != review.assignee }
        val tree = ctx.tasks.getTree(reviewed.rootId)
        val helpers = ctx.messages.listOfTypes(reviewed.rootId, setOf(MessageType.ASSISTANCE_RESPONSE), reviewed.id)
            .mapNotNull { (it.from as? Participant.Agent)?.agentId } + tree.filter { it.parentId == reviewed.id && it.kind == TaskKind.WORK }.mapNotNull { it.assignee }
        val authorModel = reviewed.assignee?.let { (ctx.steps.prepare(it) as? Readiness.Ready)?.modelId }
        val selection = ctx.selector.forReview(
            TaskNeeds(reviewed.title, reviewed.instructions), reviewed.assignee, team, ctx.runtimes.loads(),
            contributors = helpers.toSet(), previousReviewer = reviewed.reviews.lastOrNull()?.reviewer, authorModel = authorModel, models = snapshot.modelsById,
        )
        return when (selection) {
            is Selection.Chosen -> ctx.steps.prepare(selection.agent.id)
            is Selection.NoneSuitable -> (assigned as? Readiness.NotReady)?.takeIf { it.localOnly }?.let { Readiness.NotReady(it.reason, localOnly = true) }
                ?: Readiness.NotReady(selection.reason)
        }
    }

    /** The reviewer works on the model the author works on now (C4). */
    private suspend fun sameModel(reviewed: TaskRecord, reviewer: Readiness.Ready): Boolean =
        reviewed.assignee?.let { (ctx.steps.prepare(it) as? Readiness.Ready)?.modelId } == reviewer.modelId

    private suspend fun applyVerdict(
        rt: ObjectiveRuntime,
        review: TaskRecord,
        reviewer: AgentProfile,
        reading: VerdictReading,
        maxRounds: Int,
        maxAttempts: Int,
        maxTasks: Int,
        /** [WorkSteps.SAME_MODEL] when the reviewer works on the author's model, else empty. */
        same: String = "",
    ) {
        val now = ctx.clock.now()
        val unreadable = reading is VerdictReading.Unreadable
        val verdict = when (reading) {
            is VerdictReading.Read -> ReviewVerdict(reviewer.id, reading.decision, reading.summary, reading.issues, now, review.id)
            is VerdictReading.Unreadable -> ReviewVerdict(
                reviewer.id, ReviewDecision.REVISE, "${ReviewPolicy.UNREADABLE_PREFIX}: ${reading.why}.",
                listOf("Make the result meet every completion criterion explicitly, so that the next review can check each one."), now, review.id,
            )
        }
        var arbitrationLimit: String? = null
        val outcome = rt.lock.withLockNonCancellable {
            val current = ctx.tasks.get(review.id)?.takeIf { it.status == TaskStatus.RUNNING } ?: return@withLockNonCancellable null
            val reviewed = current.parentId?.let { ctx.tasks.get(it) }?.takeIf { it.status == TaskStatus.IN_REVIEW } ?: return@withLockNonCancellable null
            val step = ReviewPolicy.next(reviewed, verdict, unreadable, maxRounds, maxAttempts)
            val done = current.copy(
                status = TaskStatus.COMPLETED, result = verdictText(verdict), finishedAt = now, updatedAt = now,
                statusDetail = "${TaskStatusLines.VERDICT}${verdict.decision.name.lowercase()}.",
            )
            val judged = reviewed.copy(reviews = reviewed.reviews + verdict, updatedAt = now)
            var arbitration: TaskRecord? = null
            val next = when (step) {
                ReviewStep.Accept -> judged.copy(status = TaskStatus.COMPLETED, finishedAt = now, statusDetail = "Approved by ${reviewer.name}$same.")
                is ReviewStep.Revise -> judged.copy(status = TaskStatus.QUEUED, revisionRound = step.round, error = null, statusDetail = "${reviewer.name} asked for revision ${step.round}.")
                is ReviewStep.AcceptWithConcerns -> judged.copy(status = TaskStatus.COMPLETED, finishedAt = now, statusDetail = concerns(verdict))
                is ReviewStep.NewAttempt -> judged.copy(status = TaskStatus.QUEUED, attempt = step.attempt, revisionRound = 0, error = null, statusDetail = "${reviewer.name} rejected the result; attempt ${step.attempt + 1} follows.")
                is ReviewStep.Arbitrate -> {
                    val objective = ctx.tasks.get(reviewed.rootId)
                    val director = objective?.assignee?.let { ctx.agents.get(it) }
                    val count = ctx.committedTasks(ctx.tasks.getTree(reviewed.rootId))
                    if (director != null && count < maxTasks) {
                        arbitration = work.reviewTask(judged, director, ReviewKind.ARBITRATION, ARBITRATION_PREFIX + step.why, now)
                        judged.copy(statusDetail = "Waiting for the Director's decision: ${step.why}")
                    } else {
                        arbitrationLimit = if (director == null) "the Director is not available to settle the review" else "the objective has reached its limit of $maxTasks tasks"
                        judged.copy(status = TaskStatus.COMPLETED, finishedAt = now, statusDetail = "Used with the review's open issues: $arbitrationLimit.")
                    }
                }
            }
            ctx.tasks.upsertAll(listOfNotNull(done, next, arbitration))
            Triple(done, next, step)
        } ?: return
        val (done, reviewed, step) = outcome
        ctx.journal.taskChanged(done, "Review finished")
        ctx.journal.send(done.rootId, reviewed, Participant.Agent(reviewer.id), author(reviewed), MessageType.REVIEW_RESULT, verdictText(verdict))
        reviewed.assignee?.let { authorId ->
            ctx.journal.countStats(authorId) {
                when (verdict.decision) {
                    ReviewDecision.APPROVED -> it.copy(reviewsPassed = it.reviewsPassed + 1)
                    ReviewDecision.REVISE -> it.copy(revisionsRequested = it.revisionsRequested + 1)
                    ReviewDecision.REJECTED -> it.copy(reviewsRejected = it.reviewsRejected + 1)
                }
            }
        }
        arbitrationLimit?.let { ctx.journal.limitReached(done.rootId, reviewed, "\"${reviewed.title}\" was used with open review issues: $it.") }
        if (step is ReviewStep.AcceptWithConcerns) ctx.journal.taskChanged(reviewed, "Used with the reviewer's concerns: ${step.why}")
        when {
            reviewed.status == TaskStatus.COMPLETED -> completedAfterReview(reviewed)
            step is ReviewStep.Arbitrate -> ctx.journal.taskChanged(reviewed, "Sent to the Director")
            else -> ctx.journal.taskChanged(reviewed, if (step is ReviewStep.Revise) "Revision requested" else "New attempt requested")
        }
    }

    /**
     * [withNote]: the Director decided on a model on this phone, where a result goes on unless what uses it cannot work
     * with it: an accepted result then says that it goes on with the reviewer's open points ([WITH_NOTE]), and the
     * briefs of the tasks that build on it, and of the final document, show them.
     */
    private suspend fun applyArbitration(rt: ObjectiveRuntime, arbitration: TaskRecord, director: AgentProfile, reading: ArbitrationReading, withNote: Boolean = false) {
        val now = ctx.clock.now()
        val (decision, reason) = when (reading) {
            is ArbitrationReading.Read -> reading.decision to reading.reason
            is ArbitrationReading.Unreadable -> Arbitration.ACCEPT to "The Director's decision could not be read (${reading.why}); the result is used with the review's open issues."
        }
        val outcome = rt.lock.withLockNonCancellable {
            val current = ctx.tasks.get(arbitration.id)?.takeIf { it.status == TaskStatus.RUNNING } ?: return@withLockNonCancellable null
            val reviewed = current.parentId?.let { ctx.tasks.get(it) }?.takeIf { it.status == TaskStatus.IN_REVIEW } ?: return@withLockNonCancellable null
            val text = "Decision: ${if (decision == Arbitration.ACCEPT) "accept" else "fail"}. $reason"
            val done = current.copy(status = TaskStatus.COMPLETED, result = text, finishedAt = now, updatedAt = now, statusDetail = text.take(200))
            val decided = if (decision == Arbitration.ACCEPT) {
                val open = withNote && reviewed.reviews.lastOrNull()?.let { it.decision != ReviewDecision.APPROVED } == true
                reviewed.copy(
                    status = TaskStatus.COMPLETED, finishedAt = now, updatedAt = now,
                    statusDetail = if (open) "$WITH_NOTE: accepted by the Director. $reason" else "Accepted by the Director: $reason",
                )
            } else {
                reviewed.copy(status = TaskStatus.FAILED, finishedAt = now, updatedAt = now, error = "The Director decided not to use it: $reason", statusDetail = "Failed by the Director's decision.")
            }
            ctx.tasks.upsertAll(listOf(done, decided))
            done to decided
        } ?: return
        val (done, decided) = outcome
        ctx.journal.taskChanged(done, "Director decided")
        ctx.journal.send(done.rootId, decided, Participant.Agent(director.id), author(decided), MessageType.REVIEW_RESULT, done.result.orEmpty())
        if (decided.status == TaskStatus.COMPLETED) completedAfterReview(decided) else {
            ctx.journal.taskChanged(decided, "Task failed", Severity.WARNING)
            ctx.journal.send(decided.rootId, decided, Participant.Agent(director.id), Participant.Owner, MessageType.FAILURE, "${decided.title}: ${decided.error}")
            ctx.journal.countFinished(decided)
        }
    }

    private suspend fun runFailed(rt: ObjectiveRuntime, review: TaskRecord, reviewed: TaskRecord, kind: ReviewKind, result: StepResult, maxAttempts: Int) {
        val reason = result.failure ?: "The review did not produce an answer."
        // No count of attempts; the stuck guard stops a review that fails the same way several times in a row.
        val stuck = rt.failedTheSameWay(review.id, reason) >= WorkSteps.SAME_FAILURE_IN_A_ROW
        val retried = ctx.change(rt, review.id, setOf(TaskStatus.RUNNING)) {
            if (!stuck && it.attempt + 1 < maxAttempts) it.copy(status = TaskStatus.QUEUED, attempt = it.attempt + 1, error = reason, statusDetail = "Trying the review again. $reason")
            else it
        }
        if (retried != null && retried.status == TaskStatus.QUEUED) {
            ctx.journal.taskChanged(retried, "Review will be retried")
            return
        }
        couldNotReview(rt, review, reviewed, kind, reason)
    }

    /** The review cannot be done: it fails, and the result is used without it (or, for an arbitration, with the open issues). */
    private suspend fun couldNotReview(rt: ObjectiveRuntime, review: TaskRecord, reviewed: TaskRecord, kind: ReviewKind, reason: String) {
        val now = ctx.clock.now()
        val note = if (kind == ReviewKind.REVIEW) "Used without review: the review could not be done ($reason)." else "Used with the review's open issues: the Director could not decide ($reason)."
        val outcome = rt.lock.withLockNonCancellable {
            val current = ctx.tasks.get(review.id)?.takeIf { !it.status.isFinished } ?: return@withLockNonCancellable null
            val parent = ctx.tasks.get(reviewed.id)?.takeIf { it.status == TaskStatus.IN_REVIEW }
            val failed = current.copy(status = TaskStatus.FAILED, error = reason, statusDetail = reason, finishedAt = now, updatedAt = now)
            val used = parent?.copy(status = TaskStatus.COMPLETED, finishedAt = now, updatedAt = now, statusDetail = note)
            ctx.tasks.upsertAll(listOfNotNull(failed, used))
            failed to used
        } ?: return
        ctx.journal.taskChanged(outcome.first, if (kind == ReviewKind.REVIEW) "Review failed" else "Arbitration failed", Severity.WARNING)
        outcome.second?.let { completedAfterReview(it) }
    }

    /**
     * The review is not run again: nothing moved since [last] asked for changes ([ReviewProgress]). The review task ends
     * without a model call, and the result is used with [last]'s points ([STILL_CONCERNS]), which the tasks that build on
     * it and the final document are shown ([noteOn]).
     */
    private suspend fun usedWithConcerns(rt: ObjectiveRuntime, review: TaskRecord, reviewed: TaskRecord, last: ReviewVerdict, why: String) {
        val now = ctx.clock.now()
        val outcome = rt.lock.withLockNonCancellable {
            val current = ctx.tasks.get(review.id)?.takeIf { !it.status.isFinished } ?: return@withLockNonCancellable null
            val parent = ctx.tasks.get(reviewed.id)?.takeIf { it.status == TaskStatus.IN_REVIEW } ?: return@withLockNonCancellable null
            val done = current.copy(
                status = TaskStatus.COMPLETED, result = "Not reviewed again: $why.", finishedAt = now, updatedAt = now,
                statusDetail = "Not reviewed again: $why.",
            )
            val used = parent.copy(status = TaskStatus.COMPLETED, finishedAt = now, updatedAt = now, statusDetail = concerns(last))
            ctx.tasks.upsertAll(listOf(done, used))
            done to used
        } ?: return
        ctx.journal.taskChanged(outcome.first, "Review not repeated")
        ctx.journal.taskChanged(outcome.second, "Used with the reviewer's concerns: $why")
        completedAfterReview(outcome.second)
    }

    private suspend fun completedAfterReview(task: TaskRecord) {
        ctx.journal.taskChanged(task, "Task completed")
        task.assignee?.let { ctx.journal.send(task.rootId, task, Participant.Agent(it), ctx.assigner(task), MessageType.COMPLETION, WorkSteps.summaryBody("Completed", task)) }
        ctx.journal.countFinished(task)
    }

    private fun author(task: TaskRecord): Participant = task.assignee?.let { Participant.Agent(it) } ?: Participant.Owner

    private suspend fun authorName(id: AgentId?): String = id?.let { ctx.agents.get(it)?.name } ?: "a former team member"

    /** The framework's sentence on why the Director arbitrates; an arbitration stored before it was kept apart says it in general words. */
    private fun arbitrationWhy(review: TaskRecord): String =
        review.instructions.takeIf { it.startsWith(ARBITRATION_PREFIX) }?.removePrefix(ARBITRATION_PREFIX) ?: "the reviewer and the author did not agree."

    private fun verdictText(verdict: ReviewVerdict): String = buildString {
        append("Decision: ").append(verdict.decision.name.lowercase()).append(". ").append(verdict.summary)
        if (verdict.issues.isNotEmpty()) append('\n').append(verdict.issues.joinToString("\n") { "- $it" })
    }

    companion object {
        /** Opens the instructions of an arbitration; the framework's reason follows. */
        private const val ARBITRATION_PREFIX = "Settle the review that did not converge: "

        /**
         * Opens the status line of a result an on-phone Director let through with its reviewer's open points: the tasks
         * that build on it and the final document are shown those points with it ([noteOn]).
         */
        const val WITH_NOTE = "Used with the checker's note"

        /**
         * Opens the status line of a result used with its reviewer's open points because another round would not move
         * ([ReviewStep.AcceptWithConcerns], [usedWithConcerns]); like [WITH_NOTE], the points go along with it ([noteOn]).
         */
        const val STILL_CONCERNS = "Reviewer still had concerns"

        private const val MAX_CONCERNS = 300

        /** The status line of a result used with [verdict]'s points. */
        fun concerns(verdict: ReviewVerdict): String {
            val points = verdict.issues.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("; ").ifEmpty { verdict.summary.trim() }
            return "$STILL_CONCERNS: " + if (points.length <= MAX_CONCERNS) points else points.take(MAX_CONCERNS - 1).substringBeforeLast(' ') + "…"
        }

        /** The reviewer's open points that go along with [task]'s result, or null when it carries none. */
        fun noteOn(task: TaskRecord): ReviewVerdict? {
            val detail = task.statusDetail.orEmpty()
            return task.reviews.lastOrNull()?.takeIf { it.decision != ReviewDecision.APPROVED && (detail.startsWith(WITH_NOTE) || detail.startsWith(STILL_CONCERNS)) }
        }
    }
}
