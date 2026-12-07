package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.operator.CommandOutcome
import com.aicontrolcenter.core.operator.DocResult
import com.aicontrolcenter.core.operator.OwnerAskRules
import com.aicontrolcenter.core.operator.RelativePath
import com.aicontrolcenter.core.operator.TermuxAvailability
import com.aicontrolcenter.core.tools.ActionAssessment
import com.aicontrolcenter.core.tools.OwnerAsk
import com.aicontrolcenter.core.tools.RiskLevel
import com.aicontrolcenter.core.tools.ToolContext
import com.aicontrolcenter.core.tools.ToolOutcome
import com.aicontrolcenter.framework.operator.OperatorText.q
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** termux.run */
internal class TermuxRun(private val d: OperatorToolDependencies) : OperatorTool(
    "termux.run", "Run a Termux command",
    "Runs a bash command in the Termux app and returns its output: for Python, Node or shell. With \"project\" (a workspace " +
        "folder; \".\" = top-level files) the files are copied into Termux, the command runs there and changed text files are " +
        "copied back (only files this objective wrote); without it, it runs in Termux's home. \"background\": true starts a long " +
        "job and returns its id; pass \"job\" later: it waits up to timeout_ms for news. Needs Termux set up by the owner. Texts, calls and email (termux-sms-send, " +
        "termux-telephony-call, mail programs) wait for the owner's yes. Blocked in local-only mode (it can use the internet). " +
        "A failed command is refused if repeated while nothing changed.",
    objectSchema {
        stringProp("command", "The command, e.g. \"python3 main.py\".")
        stringProp("project", "Workspace folder to run in, e.g. \"primes\".")
        boolProp("background", "True to start a long job and get its id. Default false.")
        stringProp("job", "A background job's id, to see its output.")
        boolProp("stop", "With \"job\": stop that job.")
        intProp("timeout_ms", "How long to wait for the result. Default 30000.", 1_000, 55_000)
    },
), com.aicontrolcenter.framework.tools.ToolReadiness {
    private val projects = TermuxProjects(d)

    /** Termux is installed and this app may run commands in it (read by the planning brief). */
    override suspend fun readyHere(): Boolean = d.termux.availability() == TermuxAvailability.READY

    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val args = Args(arguments)
        val scope = TaskFiles.scopeOf(context)
        args.string("job")?.trim()?.takeIf { it.isNotEmpty() }?.let { job ->
            if (args.has("command")) throw ToolCallRejected("Pass \"job\" alone to look at a job, or \"command\" to run one; not both.")
            return assessJob(job, args.bool("stop", false), scope, args)
        }
        val command = args.text("command", 8_000) ?: throw ToolCallRejected("\"command\" is required.")
        ScriptTools.requireExact("command", command)
        val limits = ScriptTools.limits(d, args)
        val project = if (args.has("project")) args.path("project") else null
        val background = args.bool("background", false)
        // Owner's report of 5 December 2026: the same failing command is not run again while nothing changed: no other Termux
        // command ran in the task and nothing changed the workspace (an edit to the program lifts it, WP-C).
        val task = FailedCommands.taskOf(context)
        val failedScope = "termux|$task"
        val key = if (project != null) "[${project.value}] $command" else command
        d.failedCommands.refusal(failedScope, key, mark(failedScope), limits.timeoutMs, d.clock.now(), "neither the workspace nor anything in Termux changed")
            ?.let { throw CommandRefused(it, ShellSystemCommands.FAILED_BEFORE_CODE) }
        val summary = "Run the command ${q(command)} in Termux" + (project?.let { " on a copy of ${OperatorText.path(it)}" } ?: "") +
            if (background) " as a background job" else ""
        setUpProblem()?.let { return assessment(summary, failing(it), dataGoesTo = GOES_TO) }
        val files = if (project != null) {
            val state = WorkspaceStates.of(d.workspace, project)
            if (!project.isRoot && (!state.exists || !state.isFolder)) {
                val hint = WorkspaceHints.similarNames(d.workspace, project, DocResult.NotFound(project.value))
                return assessment(summary, failing("There is no workspace folder ${q(project.value)}.$hint Write the files there first, or pass \".\" for the top level."), dataGoesTo = GOES_TO)
            }
            projects.localFiles(scope, project)
        } else {
            null
        }
        // The owner's decision of 5 December 2026: no question per command, unless the owner turned "Ask me before each shell command" on,
        // or the command (or, with a project, a file it runs from) sends a text, places a call or sends an email: those always ask.
        val ownerAsks = d.settings().askBeforeEachShellCommand
        val programs = runCatching { ShellCommands.read(command, ShellCommands.Places(emptyList(), RelativePath.ROOT), everyWord = false).programs.map { it.name } }
            .getOrDefault(emptyList())
        val message = OwnerAskRules.forCommand(programs, command)
            ?: OwnerAskRules.forFile(command)?.let { it.copy(reason = "the command ${it.reason}") }
            ?: files?.let { projects.askFor(it.files) }
        val ask = message?.ask ?: if (ownerAsks) OwnerAsk.OWNER_SETTING else null
        val risk = if (ask != null) RiskLevel.CONSEQUENTIAL else spec.risk
        val fingerprint = files?.let { projects.fingerprint(it.files) }
        val details = listOfNotNull(
            "Command: ${q(command)}",
            project?.let {
                "Files: ${OperatorText.count(files!!.files.size, "file")} of ${OperatorText.path(it)} that this objective wrote are copied into a folder of " +
                    "Termux's own home first, and new or changed small text files are copied back into ${OperatorText.path(it)} after it ran" +
                    (if (files.notOwned > 0) "; ${OperatorText.count(files.notOwned, "other file")} there (yours, or another objective's) are not copied." else ".")
            },
            if (background) "It runs in the background until it ends; this app does not wait for it."
            else "Time limit: ${limits.timeoutMs / 1000} s. This app stops waiting then" +
                (if (project != null) ", and the command is stopped." else ", but Termux keeps running the command, and anything it started in the background, until they end."),
            "It runs with everything Termux can reach: its own files, its installed programs, and shared storage if you allowed Termux that. " +
                "It cannot read this app's own data, only the copies named here.",
            "It can use the internet: whatever it can read, it can send anywhere.",
        ) + listOfNotNull(message?.let { "Asked because ${it.reason}." })
        return assessment(
            summary,
            risk = risk,
            ask = ask,
            prepared = prepared(check = {
                when {
                    d.termux.availability() != TermuxAvailability.READY -> "Termux is no longer available"
                    project != null && projects.fingerprint(projects.localFiles(scope, project).files) != fingerprint -> "the files of ${OperatorText.path(project)} changed"
                    else -> null
                }
            }) { ctx ->
                d.egress.handedOver(
                    ctx, "Command handed to Termux (it can use the internet)",
                    "A Termux command ran, which can reach the internet: ${q(command.take(300))}" +
                        (project?.let { ", with a copy of ${OperatorText.path(it)}" } ?: ""),
                    OperatorEgress.toApp(TERMUX_PACKAGE, "a command run in Termux, which can use the network"),
                )
                if (project == null && !background) {
                    val outcome = d.termux.run(command, limits)
                    d.failedCommands.ended(failedScope, key, outcome, countAndMark(failedScope), limits.timeoutMs, d.clock.now())
                    ScriptTools.deniedFirst(outcome, withHint(ScriptTools.answer(outcome), outcome, project = false))
                } else {
                    val report = projects.run(scope, project, command, limits, background)
                    report.outcome?.let { d.failedCommands.ended(failedScope, key, it, countAndMark(failedScope), limits.timeoutMs, d.clock.now()) }
                    answer(report, project, limits.timeoutMs)
                }
            },
            details = details,
            dataGoesTo = GOES_TO,
        )
    }

    private suspend fun assessJob(job: String, stop: Boolean, scope: String, args: Args): ActionAssessment {
        val limits = ScriptTools.limits(d, args)
        val summary = (if (stop) "Stop" else "Look at") + " the Termux job ${q(job)}"
        setUpProblem()?.let { return assessment(summary, failing(it), dataGoesTo = GOES_TO) }
        return assessment(
            summary,
            prepared {
                answer(projects.check(scope, job, stop, limits), null, limits.timeoutMs)
            },
            listOf("Job: ${q(job)}") + listOfNotNull(if (stop) "The job and what it started are stopped." else null),
            dataGoesTo = GOES_TO,
        )
    }

    /** Why nothing can run in Termux now, in words for the model (and so for the owner), or null when it can. */
    private suspend fun setUpProblem(): String? = when (d.termux.availability()) {
        TermuxAvailability.NOT_INSTALLED -> NOT_INSTALLED
        TermuxAvailability.PERMISSION_MISSING -> PERMISSION_MISSING
        TermuxAvailability.READY -> null
    }

    /** The failed-command mark: it moves when another Termux command runs or anything changes the workspace. */
    private fun mark(scope: String): Long = d.failedCommands.runCount(scope) + d.workspace.changeCount()

    private fun countAndMark(scope: String): Long {
        d.failedCommands.countRun(scope)
        return mark(scope)
    }

    /**
     * [answer] with the app's hint for a missing program (or, without a project, a missing file) after the program's own
     * output, under [NOTE]: the no-progress guard reads the program's output, not the app's hint ([com.aicontrolcenter.framework.agents.NoProgress]).
     */
    private fun withHint(answer: ToolOutcome, outcome: CommandOutcome, project: Boolean): ToolOutcome {
        if (outcome !is CommandOutcome.Finished || outcome.exitCode == 0) return answer
        val said = outcome.stderr + "\n" + outcome.stdout
        val hint = when {
            said.contains("command not found", ignoreCase = true) -> NOT_INSTALLED_HINT
            !project && NO_FILE.any { said.contains(it, ignoreCase = true) } -> NO_PROJECT_HINT
            else -> return answer
        }
        return answer.copy(content = answer.content + "\n" + NOTE + "\n" + hint)
    }

    private fun answer(report: TermuxProjects.Report, project: RelativePath?, timeoutMs: Long): ToolOutcome {
        val where = project?.let { "Ran in Termux's copy of ${OperatorText.path(it)} (~/${report.folder})." }
        report.jobId?.let { id ->
            when (report.jobRunning) {
                true -> {
                    val log = report.jobLog
                    val text = if (log == null) {
                        "Started the background job ${q(id)} in Termux (~/${report.folder}). It runs on when this app stops waiting. " +
                            "See its output with termux_run {\"job\": \"$id\"}."
                    } else {
                        // How long it has run: a job that runs on is not the same answer again (the stuck-loop guard).
                        val ran = report.jobElapsedMs?.let { " (for ${it / 1000} s; this check waited up to ${timeoutMs.coerceAtMost(TermuxProjects.MAX_JOB_WAIT_MS) / 1000} s for news)" }.orEmpty()
                        "The job ${q(id)} is still running$ran.\n--- output so far (the end) ---\n${log.ifEmpty { "(none)" }}"
                    }
                    return ScriptTools.withWritten(ToolOutcome.success(text + copied(report), buildJsonObject { put("job", id); put("running", true) }), report.pulled)
                }
                false -> Unit
                null -> return ToolOutcome.failure(report.problem ?: "The job could not be looked at.")
            }
        }
        val outcome = report.outcome ?: return ScriptTools.withWritten(ToolOutcome.failure((report.problem ?: "Nothing ran.") + copied(report)), report.pulled)
        val base = ScriptTools.deniedFirst(outcome, ScriptTools.answer(outcome))
        val stopped = if (outcome is CommandOutcome.Finished && outcome.exitCode == 124 && report.jobId == null) {
            "\nExit code 124: the command was stopped at its time limit of ${timeoutMs / 1000} s. For long work start it with \"background\": true."
        } else {
            ""
        }
        val text = base.content + stopped + "\n--- files ---\n" + listOfNotNull(where, report.problem).joinToString(" ") + copied(report)
        // The files copied back into the workspace are this run's output: the task's record lists them (bench p12, P12-4).
        return ScriptTools.withWritten(withHint(base.copy(content = text.trimEnd()), outcome, project = true), report.pulled)
    }

    private fun copied(report: TermuxProjects.Report): String = buildString {
        if (report.pushed.isNotEmpty()) append("\nCopied to Termux: ").append(names(report.pushed)).append('.')
        if (report.notPushed.isNotEmpty()) append("\nNot copied to Termux: ").append(report.notPushed.take(10).joinToString("; ")).append('.')
        if (report.pulled.isNotEmpty()) append("\nCopied back to the workspace: ").append(names(report.pulled)).append('.')
        if (report.notPulled.isNotEmpty()) append("\nNot copied back: ").append(report.notPulled.take(10).joinToString("; ")).append('.')
        if (report.notOwned > 0) {
            append("\nNot copied to Termux: ").append(OperatorText.count(report.notOwned, "file")).append(" this objective did not write ")
                .append("(write a copy into the project folder if the program needs one).")
        }
        if (report.outcome != null && report.pulled.isEmpty() && report.notPulled.isEmpty() && report.problem == null) append("\nNo file changed in Termux.")
    }

    private fun names(list: List<String>): String = if (list.size <= 10) list.joinToString(", ") else list.take(10).joinToString(", ") + " and ${list.size - 10} more"

    private companion object {
        const val TERMUX_PACKAGE = "com.termux"

        /** Shown as the destination: Termux, and through it the network. */
        const val GOES_TO = "the Termux app, and any address its command connects to (it can use the internet)"

        const val NOT_INSTALLED = "Termux is not installed on this phone, so Python, Node and shell programs cannot run here. " +
            "Use scripts_run_js (JavaScript) instead. To run other languages the owner can install Termux from F-Droid, " +
            "then check it in Tools, Scripts."

        const val PERMISSION_MISSING = "Termux is installed, but this app may not run commands in it yet, so Python, Node and shell " +
            "programs cannot run here. Use scripts_run_js (JavaScript) instead. The owner can allow it in Tools, Scripts " +
            "(\"Allow Termux commands\"), and set allow-external-apps=true in Termux."

        val NO_FILE = listOf("No such file", "can't open file", "cannot open file")

        /** Opens the app's own hint after a command's output. */
        const val NOTE = "--- note ---"

        const val NOT_INSTALLED_HINT = "A program is missing in Termux. Install it once, e.g. termux_run {\"command\": \"pkg install -y python\", " +
            "\"background\": true} (nodejs for Node), then check that job until it ended."

        const val NO_PROJECT_HINT = "Termux does not see the workspace: pass \"project\" (the workspace folder with the files, " +
            "\".\" for the top level) to run on a copy of it."
    }
}
