package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.activity.Severity
import com.aicontrolcenter.core.tasks.ObjectiveLimits
import com.aicontrolcenter.core.tasks.TaskKind
import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.agents.RunLimits

/**
 * The Director writes the final document from the completed results (as data) and a list of
 * what was not completed and why. One call is one attempt; failed attempts are retried up to
 * the attempt limit. When the Director cannot write it at all, [FinalDocument] assembles the
 * results mechanically instead, so finished work is never lost.
 *
 * Phase 6: today's limit reached pauses the objective (rule 6). While the objective has time
 * left, a Director whose provider is not answering, or asks the app to slow down, waits and is
 * tried again without using an attempt (R4; the driver waits until [TaskRecord.retryAt]); once
 * its time is up, such a failure counts as before, so the owner always gets a result.
 */
internal class SynthesisStep(
    private val ctx: OrchestrationContext,
    /** The app's record of what each task changed ([WorkSteps.ledger]): which files the team wrote, for their excerpts. */
    private val ledger: (TaskId) -> ChangeLedger? = { null },
) {

    suspend fun run(rt: ObjectiveRuntime, synthesisId: TaskId) {
        val synthesis = ctx.tasks.get(synthesisId) ?: return
        val objective = ctx.tasks.get(synthesis.rootId) ?: return
        val settings = ctx.settings.get()
        val limits = ctx.limits(objective, settings)
        val directorId = synthesis.assignee ?: objective.assignee ?: return fail(rt, synthesis, "No Director was set for this objective.", limits.maxTaskAttempts, retry = false)
        val ready = when (val readiness = ctx.prepareChecked(directorId)) {
            is Readiness.Ready -> readiness
            is Readiness.NotReady -> {
                if (readiness.transient && hasTime(objective)) {
                    ctx.waitForProvider(rt, synthesis, ProviderWaits.named(readiness.provider, "The provider"), null, setOf(TaskStatus.QUEUED))
                    return
                }
                // Local-only mode stops the Director's cloud model: the objective pauses and says so once, using no attempt.
                if (readiness.localOnly) {
                    ctx.pauseForLocalOnly(rt, "The Director cannot write the final result: ${readiness.reason}.")
                    return
                }
                return fail(rt, synthesis, "The Director cannot write the final result: ${readiness.reason}.", limits.maxTaskAttempts, retry = false)
            }
        }
        // The Director's provider asked the app to slow down for another step: the synthesis waits with it (INT-1).
        if (hasTime(objective) && ctx.waitIfHeld(rt, synthesis, ready.provider, ready.providerName, setOf(TaskStatus.QUEUED))) return
        val conversationId = synthesis.conversationId ?: ctx.transcripts.open(directorId, "Final result · ${objective.title}")
        val now = ctx.clock.now()
        // A Director on a model on this phone writes the document from the brief alone: no tools, no time limit.
        val tools = StepRunner.offersTools(ready)
        val timeoutMs = ctx.taskTimeoutMs(ready, limits, settings)
        val started = ctx.change(rt, synthesisId, setOf(TaskStatus.QUEUED)) {
            it.copy(
                status = TaskStatus.RUNNING, conversationId = conversationId, startedAt = it.startedAt ?: now, finishedAt = null,
                deadlineAt = ObjectiveLimits.deadlineAfter(now, timeoutMs), retryAt = null, statusDetail = "${ready.agent.name} is writing the final result, ${ready.destination}.",
            )
        } ?: return
        ctx.journal.taskChanged(started, "Synthesis started")
        val tree = ctx.tasks.getTree(objective.id)
        val planned = plannedWork(tree)
        val names = ctx.agents.getAll().associate { it.id to it.name }
        val completed = planned.filter { it.status == TaskStatus.COMPLETED }.map {
            // A limit made the objective use it without the changes its latest review asked for: the brief shows that review with it.
            val unaddressed = it.reviews.lastOrNull()?.takeIf { _ -> it.statusDetail.orEmpty().startsWith(ObjectiveDriver.UNREVISED) } ?: ReviewSteps.noteOn(it)
            SourceResult(it, it.assignee?.let(names::get) ?: "a former team member", unaddressed)
        }
        val missing = planned.filter { it.status != TaskStatus.COMPLETED }.map { it.title to FinalDocument.whyNot(it) }
        // Every note the owner wrote: the Director writes the final result for all of them.
        val notes = ctx.ownerNotes(objective.id).map { it.id.value to it.body }
        // The files the team wrote, short: a hand-in that only names a file must not become placeholder lines (bench p9b run 3).
        val workTasks = tree.filter { it.kind == TaskKind.WORK }.sortedWith(compareBy({ it.order }, { it.createdAt }))
        val written = WrittenFiles.paths(workTasks, ledger)
        val files = WrittenFiles.excerpts(ctx.workspace, written, if (ready.onPhone) WrittenFiles.ON_PHONE_CHARS else WrittenFiles.OFF_PHONE_CHARS)
        // Saved programs and how they ran, from the app's record (bench p10: answers invented commands to run a program).
        val programs = WrittenFiles.programs(workTasks, ledger)
        val brief = ctx.briefs.synthesis(SynthesisBrief(objective, started, completed, missing, notes, files, programs), ctx.steps.briefBudget(ready, tools = tools))
        ctx.runtimes.started(directorId, started.id)
        val result = try {
            ctx.steps.run(
                ready, started, conversationId, brief, limits = RunLimits(timeoutMs = timeoutMs),
                label = "Task: Final result · ${objective.title}", purpose = "the team's results for the final document",
                screens = objective.options?.screenActionsAllowed ?: true, tools = tools,
            )
        } finally {
            ctx.runtimes.ended(directorId, started.id)
        }
        ctx.account(rt, started.id) { it.copy(usage = it.usage + result.usage) }
        when (val trouble = Trouble.of(result)) {
            is Trouble.DailyLimit -> return run { ctx.pauseForDailyLimit(rt, trouble.sentence) }
            // Waits a few times at most while the objective has time; then, or for a used-up quota, it is a failed run (INT-1).
            is Trouble.Passing -> if (hasTime(objective) && ctx.mayWait(rt, started.id, ready.provider, trouble.error)) {
                ctx.waitForProvider(rt, started, ProviderWaits.named(ready.provider, ready.providerName), trouble.error, setOf(TaskStatus.RUNNING))
                return
            }
            null -> ctx.providerAnswered(rt, started.id, ready.provider)
        }
        rt.waitsSoFar.remove(started.id)
        if (!result.ok) return fail(rt, started, result.failure ?: "The final result could not be written.", limits.maxTaskAttempts, retry = true)
        // Bench p11, run 9: "Execution Command: `scripts_run_js --file primes.js`" despite the app's record; replaced, no model call.
        // Bench p12, run 2: "node temp_converter.js" for a program that runs in the app's sandbox: replaced too.
        val text = if (programs != null) InventedRuns.clean(result.text, WrittenFiles.sandboxPrograms(workTasks, ledger)) else result.text
        val done = ctx.change(rt, synthesisId, setOf(TaskStatus.RUNNING)) {
            it.copy(status = TaskStatus.COMPLETED, result = text, error = null, finishedAt = ctx.clock.now(), statusDetail = "Written by ${ready.agent.name}.")
        } ?: return
        ctx.journal.taskChanged(done, "Synthesis completed")
    }

    /** The objective's time is not up: its synthesis may still wait for a provider. */
    private suspend fun hasTime(objective: TaskRecord): Boolean =
        (ctx.tasks.get(objective.id)?.deadlineAt ?: objective.deadlineAt)?.let { ctx.clock.now() < it } ?: true

    private suspend fun fail(rt: ObjectiveRuntime, synthesis: TaskRecord, reason: String, maxAttempts: Int, retry: Boolean) {
        // No count of attempts; the stuck guard stops a synthesis that fails the same way several times in a row.
        val stuck = retry && rt.failedTheSameWay(synthesis.id, reason) >= WorkSteps.SAME_FAILURE_IN_A_ROW
        val stored = ctx.change(rt, synthesis.id, setOf(TaskStatus.QUEUED, TaskStatus.RUNNING)) {
            if (retry && !stuck && it.attempt + 1 < maxAttempts) it.copy(status = TaskStatus.QUEUED, attempt = it.attempt + 1, error = reason, statusDetail = "Trying again. $reason")
            else it.copy(status = TaskStatus.FAILED, error = reason, statusDetail = reason, finishedAt = ctx.clock.now())
        } ?: return
        ctx.journal.taskChanged(stored, if (stored.status == TaskStatus.FAILED) "Synthesis failed" else "Synthesis will be retried", Severity.WARNING)
    }

    companion object {
        /** The plan's own WORK tasks, in plan order: delegated work reaches the result through the task that delegated it. */
        fun plannedWork(tree: List<TaskRecord>): List<TaskRecord> =
            tree.filter { it.kind == TaskKind.WORK && it.delegationChain.isEmpty() }.sortedWith(compareBy({ it.order }, { it.createdAt }))
    }
}

/**
 * The app's tools written as command lines in a final answer ("`scripts_run_js --file primes.js`", "termux_run --project
 * primes"): no such command exists for the owner to type. When the app's record says how a saved program ran (the Done
 * block and [WrittenFiles.programs]), each is replaced by what happened: "run in the app with scripts.run_js". No model
 * call, no prompt text.
 */
internal object InventedRuns {
    private val COMMAND = Regex("`?\\b(scripts[._]run_js|termux[._]run)\\b((?:[ \\t]+--?[\\w-]+(?:[ \\t=](?!-)[^\\s`]+)?)+)`?")

    /** Programs that run a script file outside the app: a command line naming a sandbox program with one is invented. */
    private const val RUNNERS = "(?:node|nodejs|deno(?:[ \\t]+run)?|bun(?:[ \\t]+run)?|python3?|py)"

    /** Said in place of an invented command for a program the app ran in its sandbox. */
    const val IN_SANDBOX = "run in the app with scripts.run_js"

    /**
     * [text] with the invented commands replaced. [sandboxPrograms]: the saved programs that run in the app's JavaScript
     * sandbox ([WrittenFiles.sandboxPrograms]); a "node x.js" (deno, bun, python) line, inline command or code block that
     * only runs one of them is replaced as well (bench p12, run 2). Commands for other files are left as they are.
     */
    fun clean(text: String, sandboxPrograms: Collection<String> = emptyList()): String {
        val cleaned = COMMAND.replace(text) { m -> "run in the app with ${m.groupValues[1].replace('_', '.').replace("run.js", "run_js")}" }
        val names = sandboxPrograms.flatMap { listOf(it, it.substringAfterLast('/')) }.filter { it.isNotBlank() }.distinct()
        if (names.isEmpty()) return cleaned
        val name = names.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        val command = "(?:\\$[ \\t]*)?$RUNNERS[ \\t]+(?:\\./)?(?:$name)"
        // A code block holding nothing but such commands, then one in backticks (with its arguments), then a bare one.
        val block = Regex("```[\\w-]*[ \\t]*\\n(?:[ \\t]*$command(?:[ \\t]+[^\\s`]+)*[ \\t]*\\n)+[ \\t]*```", RegexOption.IGNORE_CASE)
        val quoted = Regex("`$command(?:[ \\t]+[^\\s`]+)*`", RegexOption.IGNORE_CASE)
        val bare = Regex("(?<![\\w./$-])$command(?![\\w./-])", RegexOption.IGNORE_CASE)
        return listOf(block, quoted, bare).fold(cleaned) { acc, r -> r.replace(acc, IN_SANDBOX) }
    }
}

/**
 * The objective's document when the Director could not write one: the completed results under
 * their titles, then what was not completed and why. Plain, and labelled as assembled.
 */
internal object FinalDocument {
    /**
     * At most [maxBytes] of UTF-8 (by default [StoredText.MAX_DOCUMENT_BYTES], well below what
     * the task store holds): every result gets a share, and one cut says where its whole text is.
     */
    fun assemble(
        objective: TaskRecord,
        planned: List<TaskRecord>,
        names: Map<com.aicontrolcenter.core.AgentId, String>,
        why: String,
        maxBytes: Int = StoredText.MAX_DOCUMENT_BYTES,
    ): String {
        val completed = planned.filter { it.status == TaskStatus.COMPLETED }
        val missing = planned.filter { it.status != TaskStatus.COMPLETED }
        fun render(results: List<String>) = buildString {
            append("# ").append(objective.title).append("\n\n")
            append("> The Director could not write the final document ($why). The results are shown as the team produced them.\n")
            completed.forEachIndexed { index, task ->
                append("\n## ").append(task.title).append('\n')
                task.assignee?.let { names[it] }?.let { append("*By ").append(it).append("*\n\n") }
                append(results[index]).append('\n')
            }
            if (missing.isNotEmpty()) {
                append("\n## Not completed\n")
                missing.forEach { append("- ").append(it.title).append(": ").append(whyNot(it)).append('\n') }
            }
        }.trimEnd()
        val results = completed.map { it.result.orEmpty().trim() }
        val whole = render(results)
        if (StoredText.utf8Bytes(whole) <= maxBytes) return whole
        // Too large to store: each result gets a share of what the rest of the document leaves.
        val fixed = StoredText.utf8Bytes(render(results.map { "" })) + completed.size * CUT_NOTE_BYTES
        val shares = TextBudget.allocate(results.map { StoredText.utf8Bytes(it).toDouble() }, (maxBytes - fixed).toDouble().coerceAtLeast(0.0))
        val cut = results.mapIndexed { index, text ->
            StoredText.capBytes(text, shares[index].toInt().coerceAtLeast(0) + CUT_NOTE_BYTES) { n ->
                "[cut: $n characters omitted; the whole result is on the task \"${completed[index].title}\"]"
            }
        }
        return StoredText.capBytes(render(cut), maxBytes) { n -> "[cut: $n characters omitted; see the objective's tasks for every result]" }
    }

    private const val CUT_NOTE_BYTES = 200

    /** Why a task did not complete, in one sentence. */
    fun whyNot(task: TaskRecord): String {
        val reason = (task.error ?: task.statusDetail)?.trim()?.trimEnd('.')
        val state = when (task.status) {
            TaskStatus.FAILED -> "failed"
            TaskStatus.TIMED_OUT -> "ran out of time"
            TaskStatus.CANCELLED -> "was cancelled"
            TaskStatus.QUEUED -> "was not started"
            else -> "did not finish"
        }
        return if (reason.isNullOrEmpty()) "$state." else "$state: $reason."
    }
}
