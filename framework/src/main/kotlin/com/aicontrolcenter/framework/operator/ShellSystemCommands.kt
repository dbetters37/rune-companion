package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.operator.CommandOutcome
import com.aicontrolcenter.core.tools.CodedRefusal
import com.aicontrolcenter.core.tools.ToolContext
import java.util.Locale

/**
 * Android's system commands, which an ordinary app's shell cannot use (owner's report of
 * 5 December 2026: `am start` failed at once with exit code 255, "Permission Denial … requires
 * android.permission.INTERACT_ACROSS_USERS_FULL", and the agent tried again and again).
 *
 * This app's shell runs as the app itself: an untrusted app's user id and SELinux domain, with
 * only the permissions the app was granted. Android's system commands talk to system services
 * as their caller, so they get only what this app may do:
 *
 *  - `am`, `cmd activity`, `monkey`: starting activities as "the current user" needs
 *    INTERACT_ACROSS_USERS_FULL, and starting from the background is blocked anyway. Opening apps
 *    and links has its own tools.
 *  - `pm`, `cmd package`: installing, removing, enabling or granting need system rights; even
 *    listing is cut down to the apps this app may see (package visibility, Android 11+), so it
 *    misleads. `apps_list` lists the apps the owner can open.
 *  - `input`, `uiautomator`: injecting touches and reading other apps' windows need
 *    INJECT_EVENTS or the shell user. The screen tools do this through the accessibility service.
 *  - `screencap`, `screenrecord`: need READ_FRAME_BUFFER or the shell user.
 *  - `settings`, `content`, `svc`, `wm`, `appops`, `device_config`, `dpm`, `locksettings`,
 *    `setprop`, `reboot`, `telecom`, `ime`, `bmgr`, `sm`, `service`, other `cmd` services:
 *    change system state or call system services directly; they need WRITE_SECURE_SETTINGS,
 *    system or shell rights, or are not reachable from an app's SELinux domain.
 *  - `dumpsys`: needs DUMP, which Android grants only to the system and the shell user.
 *  - `run-as`: works only for the shell user.
 *  - `app_process`: starts the Java code of the commands above (how `/system/bin/am` itself runs), with the same limits.
 *
 * Left allowed, because they work for an app (read-only, about this app or the phone in
 * general): `getprop` (most properties are readable), `logcat` (this app's own lines only),
 * `ps` and `top` (this app's own processes only), `id`, `uname`, `df` and the toybox file tools.
 *
 * A command whose program is one of [SYSTEM] (looked for in every program the command starts,
 * behind `cd …&&`, `;`, `|`, `env`, `nohup`, `toybox`/`busybox`, inside `sh -c`, `eval` and
 * `$(…)`, and in the scripts it runs: [ShellCommands.Reading.programs]) is refused before
 * anything runs and before anyone is asked, with the tool to use instead ([refusal]).
 */
internal object ShellSystemCommands {
    /** The refusal code of a system command (an owner screen may act on it, never on the words). */
    const val SYSTEM_COMMAND_CODE = "shell-system-command"

    /** The refusal code of a command that already failed in the same task ([FailedCommands]). */
    const val FAILED_BEFORE_CODE = "command-failed-before"

    private const val OPEN = "To open an app use apps_open; to open a link use apps_open_link (browser_open shows a web page to the owner)."
    private const val APPS = "To see the installed apps use apps_list; to install or remove an app use apps_install or apps_uninstall."
    private const val SCREEN = "To read, tap, type or scroll in another app use the screen tools: screen_read first, then screen_tap, " +
        "screen_type or screen_scroll."
    private const val PICTURE = "To take a picture of an app's screen use screen_screenshot."
    // Since 5 December 2026 the Settings app is operated like any app the owner authorised; its dangerous pages ask the owner.
    private const val SYSTEM_STATE = "To change one of Android's settings, open the Settings app with apps_open and use the screen tools " +
        "(screen_read, then screen_tap). Dangerous pages (reset, screen lock, accounts, special powers for apps) ask the owner first."
    private const val CALLS = "To call or text someone use apps_dial or apps_compose_sms."

    /** Each system command and the tool to use instead. */
    private val SYSTEM: Map<String, String> = mapOf(
        // app_process is how /system/bin/am and the other system commands themselves start their Java code.
        "am" to OPEN, "monkey" to OPEN, "app_process" to OPEN, "app_process32" to OPEN, "app_process64" to OPEN,
        "pm" to APPS,
        "input" to SCREEN, "uiautomator" to SCREEN,
        "screencap" to PICTURE, "screenrecord" to PICTURE,
        "telecom" to CALLS,
        "cmd" to SYSTEM_STATE, "settings" to SYSTEM_STATE, "content" to SYSTEM_STATE, "svc" to SYSTEM_STATE, "wm" to SYSTEM_STATE,
        "appops" to SYSTEM_STATE, "device_config" to SYSTEM_STATE, "dpm" to SYSTEM_STATE, "locksettings" to SYSTEM_STATE,
        "setprop" to SYSTEM_STATE, "reboot" to SYSTEM_STATE, "ime" to SYSTEM_STATE, "bmgr" to SYSTEM_STATE, "sm" to SYSTEM_STATE,
        "service" to SYSTEM_STATE, "dumpsys" to SYSTEM_STATE, "run-as" to SYSTEM_STATE,
    )

    /** `cmd <service>`: the service decides which tool fits. */
    private val CMD_SERVICES: Map<String, String> = mapOf(
        "activity" to OPEN, "package" to APPS, "input" to SCREEN, "statusbar" to SYSTEM_STATE, "telecom" to CALLS,
    )

    /** The system commands, for the tool's description and the tests. */
    val names: Set<String> get() = SYSTEM.keys

    /** The first system command among [programs], or null when there is none. */
    fun find(programs: List<ShellCommands.Program>): ShellCommands.Program? = programs.firstOrNull { it.name in SYSTEM }

    /** What the model is told when [program] is refused: plain, with the tool that fits first. */
    fun refusal(program: ShellCommands.Program): String {
        val service = if (program.name == "cmd") program.args.firstOrNull { it != null && !it.startsWith("-") }?.lowercase(Locale.ROOT) else null
        val instead = service?.let { CMD_SERVICES[it] } ?: SYSTEM.getValue(program.name)
        val what = if (service != null) "cmd $service" else program.name
        return "Not run: \"$what\" is one of Android's system commands. Android lets only the system use it, not an ordinary app " +
            "such as this one, so it fails with \"Permission Denial\"; retrying will not help. $instead Nothing was asked and nothing was run."
    }

    /**
     * True when [outcome] failed because Android refused the app a right: in the error output (never the ordinary output, which
     * may print logs or source code that mention such words), in the shape Android's system commands write it, e.g.
     * "Exception occurred while executing …" or "Security exception: …", or "java.lang.SecurityException: Permission Denial".
     */
    fun deniedByAndroid(outcome: CommandOutcome): Boolean {
        val errors = when (outcome) {
            is CommandOutcome.Finished -> if (outcome.exitCode == 0) return false else outcome.stderr
            is CommandOutcome.TimedOut -> outcome.stderr
            is CommandOutcome.Failed -> outcome.reason
            is CommandOutcome.Unavailable -> return false
        }
        if (errors.contains(PERMISSION_DENIAL_EXCEPTION, ignoreCase = true)) return true
        val lines = errors.lineSequence().map { it.trimStart() }
        return lines.any { line -> DENIAL_LINE_STARTS.any { line.startsWith(it, ignoreCase = true) } } &&
            DENIAL_MARKS.any { errors.contains(it, ignoreCase = true) }
    }

    private const val PERMISSION_DENIAL_EXCEPTION = "java.lang.SecurityException: Permission Denial"
    private val DENIAL_LINE_STARTS = listOf("Exception occurred", "Security exception:")
    private val DENIAL_MARKS = listOf("Permission Denial", "SecurityException", "Security exception", "requires android.permission.")

    /** Put before the output of a command [deniedByAndroid]: what the model must know first. */
    const val DENIED_NOTE = "Android refused this: the command asked for something Android lets only the system do (\"Permission Denial\"). " +
        "An ordinary app cannot get that right, so retrying will not help, and this exact command will be refused if tried again in this task. " +
        "$OPEN $SCREEN"
}

/** A refusal of a shell or Termux command before it runs, with its code, so the model gets all of it. */
internal class CommandRefused(message: String, override val refusal: String) : ToolCallRejected(message), CodedRefusal

/**
 * The commands that failed, per task (owner's report of 5 December 2026: an agent repeated the
 * same failing command). A command text that already failed in the same task is refused the next
 * time, for every model, unless something changed since that could make it work:
 *  - the call's mark moved (the workspace's change counter for a shell command, the number of
 *    Termux commands the task ran for Termux);
 *  - a command stopped at its time limit is tried with a longer limit;
 *  - [HOLD_MS] passed since it failed (the phone's network, another app or the owner may have
 *    changed something this app cannot see; a chat counts as one task and never ends).
 * A command Android refused ([ShellSystemCommands.deniedByAndroid]) is refused again whatever
 * changed. In memory only, bounded, and forgotten when the app stops.
 */
class FailedCommands(private val maxEntries: Int = 500) {
    private class Failure(val deniedByAndroid: Boolean, val mark: Long, val how: String, val timedOutAtMs: Long?, val at: Long)

    private val failures = object : LinkedHashMap<String, Failure>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Failure>?): Boolean = size > maxEntries
    }

    private val runs = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > maxEntries
    }

    /**
     * Why [command] in [scope] is refused now, or null to let it run. [timeoutMs] is the new call's time limit, [now] the time
     * in epoch milliseconds. [unchanged] says what did not change, for the model.
     */
    @Synchronized
    fun refusal(scope: String, command: String, mark: Long, timeoutMs: Long, now: Long, unchanged: String): String? {
        val failure = failures[key(scope, command)] ?: return null
        return when {
            failure.deniedByAndroid ->
                "Not run: this exact command already failed in this task because Android does not let this app do that " +
                    "(\"Permission Denial\"). Retrying will not help. Use another tool or tell the owner what you could not do."
            failure.timedOutAtMs != null && timeoutMs > failure.timedOutAtMs -> null
            now - failure.at >= HOLD_MS || now < failure.at -> null
            failure.mark == mark ->
                "Not run: this exact command already failed in this task (${failure.how}), and $unchanged since, so it would fail " +
                    "the same way. Do not repeat it: read the error it gave, change the command or what it uses, or tell the owner what is blocking you."
            else -> null
        }
    }

    /** Notes how [command] in [scope] ended, run with the time limit [timeoutMs]; [mark] as it is now that it has ended, at [now]. */
    @Synchronized
    fun ended(scope: String, command: String, outcome: CommandOutcome, mark: Long, timeoutMs: Long, now: Long) {
        val key = key(scope, command)
        val how = when (outcome) {
            is CommandOutcome.Finished -> if (outcome.exitCode == 0) null else "exit code ${outcome.exitCode}"
            is CommandOutcome.TimedOut -> "it was stopped at its time limit of ${timeoutMs / 1000} s"
            is CommandOutcome.Failed -> "it could not run"
            // Not available (Termux missing, no permission yet): the owner can change that, so it is not held against the command.
            is CommandOutcome.Unavailable -> null
        }
        if (how == null) {
            failures.remove(key)
        } else {
            val timedOut = if (outcome is CommandOutcome.TimedOut) timeoutMs else null
            failures[key] = Failure(ShellSystemCommands.deniedByAndroid(outcome), mark, how, timedOut, now)
        }
    }

    /** Counts one more command run in [scope]; returns the new count. */
    @Synchronized
    fun countRun(scope: String): Long = ((runs[scope] ?: 0L) + 1).also { runs[scope] = it }

    /** How many commands [scope] ran ([countRun]). */
    @Synchronized
    fun runCount(scope: String): Long = runs[scope] ?: 0L

    private fun key(scope: String, command: String) = scope + "\u0000" + command

    companion object {
        /** How long a failure (other than Android's refusal) is held against the same command text: long enough to stop a loop. */
        const val HOLD_MS: Long = 2 * 60_000L

        /** The task a call belongs to; a chat's calls, or an agent's outside both, count together. */
        fun taskOf(context: ToolContext): String =
            context.taskId?.let { "task:" + it.value } ?: context.conversationId?.let { "chat:" + it.value } ?: ("agent:" + context.agent.id.value)
    }
}
