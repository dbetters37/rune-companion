package com.aicontrolcenter.framework.operator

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

/** termux.run */
internal class TermuxRun(private val d: OperatorToolDependencies) : OperatorTool(
    "termux.run", "Run a Termux command",
    "Runs one command in the Termux app (bash, in Termux's home folder) and returns its output. Needs Termux installed and set up " +
        "by the owner. It runs without asking the owner, unless the owner turned asking on or it sends a text, calls or emails " +
        "(termux-sms-send, termux-telephony-call, mail programs): that waits for the owner's yes. The command can use the internet, so it " +
        "is blocked in local-only mode. A command that failed is refused if repeated unchanged in the same task.",
    objectSchema("command") {
        stringProp("command", "The command, e.g. \"python3 --version\".")
        intProp("timeout_ms", "How long to wait for the result. Default 30000.", 1_000, 55_000)
    },
), com.aicontrolcenter.framework.tools.ToolReadiness {
    /** Termux is installed and this app may run commands in it (read by the planning brief). */
    override suspend fun readyHere(): Boolean = d.termux.availability() == TermuxAvailability.READY

    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val args = Args(arguments)
        val command = args.text("command", 8_000)!!
        ScriptTools.requireExact("command", command)
        val limits = ScriptTools.limits(d, args)
        // Owner's report of 5 December 2026: the same failing command is not run again while no other Termux command ran in the task.
        val task = FailedCommands.taskOf(context)
        val failedScope = "termux|$task"
        d.failedCommands.refusal(failedScope, command, d.failedCommands.runCount(failedScope), limits.timeoutMs, d.clock.now(), "no other Termux command has run")
            ?.let { throw CommandRefused(it, ShellSystemCommands.FAILED_BEFORE_CODE) }
        // The owner's decision of 5 December 2026: no question per command, unless the owner turned "Ask me before each shell command" on,
        // or the command sends a text, places a call or sends an email (Termux:API helpers, mail programs): those always ask.
        val ownerAsks = d.settings().askBeforeEachShellCommand
        val programs = runCatching { ShellCommands.read(command, ShellCommands.Places(emptyList(), RelativePath.ROOT), everyWord = false).programs.map { it.name } }
            .getOrDefault(emptyList())
        val message = OwnerAskRules.forCommand(programs, command)
        val ask = message?.ask ?: if (ownerAsks) OwnerAsk.OWNER_SETTING else null
        val risk = if (ask != null) RiskLevel.CONSEQUENTIAL else spec.risk
        val summary = "Run the command ${q(command)} in Termux"
        val details = listOf(
            "Command: ${q(command)}",
            "Time limit: ${limits.timeoutMs / 1000} s. This app stops waiting then, but Termux keeps running the command, and anything it " +
                "started in the background, until they end.",
            "It runs with everything Termux can reach: its own files, its installed programs, and shared storage if you allowed Termux that.",
            "It can use the internet: whatever it can read, it can send anywhere.",
        ) + listOfNotNull(message?.let { "Asked because ${it.reason}." })
        val availability = d.termux.availability()
        val problem = when (availability) {
            TermuxAvailability.NOT_INSTALLED -> "Termux is not installed."
            TermuxAvailability.PERMISSION_MISSING -> "This app may not run commands in Termux yet; the owner allows it in Android's app permissions."
            TermuxAvailability.READY -> null
        }
        if (problem != null) return assessment(summary, failing(problem), details, dataGoesTo = GOES_TO)
        return assessment(
            summary,
            risk = risk,
            ask = ask,
            prepared = prepared(check = { if (d.termux.availability() == TermuxAvailability.READY) null else "Termux is no longer available" }) { ctx ->
                d.egress.handedOver(
                    ctx, "Command handed to Termux (it can use the internet)",
                    "A Termux command ran, which can reach the internet: ${q(command.take(300))}",
                    OperatorEgress.toApp(TERMUX_PACKAGE, "a command run in Termux, which can use the network"),
                )
                val outcome = d.termux.run(command, limits)
                d.failedCommands.ended(failedScope, command, outcome, d.failedCommands.countRun(failedScope), limits.timeoutMs, d.clock.now())
                ScriptTools.deniedFirst(outcome, ScriptTools.answer(outcome))
            },
            details = details,
            dataGoesTo = GOES_TO,
        )
    }

    private companion object {
        const val TERMUX_PACKAGE = "com.termux"

        /** Shown as the destination: Termux, and through it the network. */
        const val GOES_TO = "the Termux app, and any address its command connects to (it can use the internet)"
    }
}
