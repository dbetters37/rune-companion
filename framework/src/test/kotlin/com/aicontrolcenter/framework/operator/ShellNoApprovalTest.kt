package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.GrantId
import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.activity.ActivityType
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.operator.CommandLimits
import com.aicontrolcenter.core.operator.CommandOutcome
import com.aicontrolcenter.core.operator.GrantScope
import com.aicontrolcenter.core.operator.OperatorGate
import com.aicontrolcenter.core.operator.OwnerRequestKind
import com.aicontrolcenter.core.operator.PermissionGrant
import com.aicontrolcenter.core.operator.ShellRunner
import com.aicontrolcenter.core.operator.WorkspaceFile
import com.aicontrolcenter.core.tools.CapabilityConstraint
import com.aicontrolcenter.core.tools.RiskLevel
import com.aicontrolcenter.framework.operator.BrokerFixture.Companion.MINUTE
import com.aicontrolcenter.framework.operator.BrokerFixture.Companion.START
import com.aicontrolcenter.framework.operator.OperatorFixture.Companion.json
import com.aicontrolcenter.framework.tools.DefaultToolRegistry
import com.aicontrolcenter.framework.tools.ToolCallEnd
import com.aicontrolcenter.framework.tools.ToolExecution
import com.aicontrolcenter.framework.tools.ToolExecutor
import com.aicontrolcenter.testkit.FakeWorkspaceRoot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The owner's decision of 5 December 2026 ("make it so it doesnt need approval") and the owner's
 * screenshot of that day: an agent ran `am start`, which failed at once with "Permission Denial",
 * and the owner was asked four more times for the same command.
 *
 *  - A shell command runs without a question to the owner, unless the owner turned "Ask me before
 *    each shell command" on; every other protection holds (permission, local-only mode, the master
 *    switch, one command at a time, Stop, the activity log).
 *  - Android's system commands are refused before anything runs and before anyone is asked, with
 *    the tool to use instead, wherever the command starts them.
 *  - After "Permission Denial" the agent is told that retrying will not help, and the same command
 *    text that already failed in the task is refused the next time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ShellNoApprovalTest {
    private class World(val b: BrokerFixture, val workspace: LocalWorkspace, val executor: ToolExecutor, val runs: MutableList<String>) {
        private var calls = 0

        @Volatile var respond: (String) -> CommandOutcome = { CommandOutcome.Finished(0, "ran: $it", "", false, 10) }

        suspend fun shell(command: String, task: String = "tsk_a"): ToolExecution =
            executor.execute(ToolCallRequest("c${++calls}", "scripts_run_shell", json("command" to command)), b.context(task = task))
    }

    /** One agent that holds the shell permission (always), the real broker and executor, and a shell whose "sleep N" takes N virtual seconds. */
    private suspend fun TestScope.world(): World {
        val b = BrokerFixture(this).setUp()
        val f = OperatorFixture()
        val id = ToolId("scripts.run_shell")
        val agent = b.agent.copy(toolIds = b.agent.toolIds + id)
        b.agents.upsert(agent)
        b.agent = agent
        val runs = CopyOnWriteArrayList<String>()
        lateinit var world: World
        val shell = object : ShellRunner {
            override suspend fun run(command: String, workingDirectory: WorkspaceFile, limits: CommandLimits): CommandOutcome {
                runs += command
                Regex("sleep (\\d+)").find(command)?.groupValues?.get(1)?.toLong()?.let { delay(it * 1_000) }
                return world.respond(command)
            }
        }
        val base = f.dependencies
        val workspace = LocalWorkspace(FakeWorkspaceRoot(f.root), b.clock, io = EmptyCoroutineContext)
        val d = OperatorToolDependencies(
            workspace = workspace, sharedFolders = base.sharedFolders, folders = base.folders, media = base.media, apps = base.apps, web = base.web,
            screen = base.screen, authorisedApps = base.authorisedApps, settings = { b.settings.get() }, protectedPackages = base.protectedPackages,
            shell = shell, termux = base.termux, clock = b.clock, ownPackage = base.ownPackage, limits = base.limits, egress = OperatorEgress.logTo(b.activity),
        )
        val tool = OperatorToolset.create(d).single { it.spec.id == id }
        val registry = DefaultToolRegistry().also { it.register(tool) }
        b.grants.insert(PermissionGrant(GrantId("grt_shell"), agent.id, tool.spec.capability, CapabilityConstraint.None, GrantScope.ALWAYS, grantedAt = 1))
        for (task in listOf("tsk_a", "tsk_b")) b.runningTask(task, deadlineAt = START + 15 * MINUTE)
        world = World(b, workspace, ToolExecutor(registry, b.broker, b.activity, b.clock, timeSource = testTimeSource, tasks = b.tasks), runs)
        return world
    }

    @Test
    fun `a shell command runs without asking the owner, and is in the activity log with what it ran`() = runTest {
        val w = world()
        val done = w.shell("ls -la && wc -l notes.md")
        assertEquals(ToolCallEnd.OK, done.end, done.outcome.content)
        assertEquals(listOf("ls -la && wc -l notes.md"), w.runs.toList())
        assertTrue(w.b.allRequests().isEmpty(), "nobody was asked")
        val logged = w.b.log.all.single { it.type == ActivityType.TOOL_CALL }
        assertTrue("ls -la && wc -l notes.md" in logged.detail, logged.detail)
        assertEquals(RiskLevel.MODIFYING.name, logged.data!!["risk"].toString().trim('"'))
        // What may have left the phone is logged as before, now without saying the owner approved it.
        val egress = w.b.log.all.single { it.title.startsWith("Shell command run") }
        assertTrue("A shell command ran" in egress.detail && "ls -la" in egress.detail, egress.detail)
        assertFalse("approved" in egress.detail, egress.detail)
    }

    @Test
    fun `with asking turned on, each command waits for the owner's yes again`() = runTest {
        val w = world()
        w.b.settings.update { it.copy(askBeforeEachShellCommand = true) }
        val call = async { w.shell("echo hi") }
        runCurrent()
        val request = w.b.pending()
        assertEquals(OwnerRequestKind.APPROVAL, request.kind)
        assertTrue("echo hi" in request.summary, request.summary)
        assertTrue(w.runs.isEmpty(), "nothing runs before the owner answers")
        w.b.owner.approve(request.id)
        advanceTimeBy(1_000)
        assertEquals(ToolCallEnd.OK, call.await().end)
        assertEquals(listOf("echo hi"), w.runs.toList())
    }

    @Test
    fun `local-only mode and Phone operator off still stop a command, and no permission is needed`() = runTest {
        val w = world()
        w.b.settings.update { it.copy(localOnlyMode = true) }
        val local = w.shell("echo one")
        assertEquals(ToolCallEnd.DENIED, local.end)
        w.b.settings.update { it.copy(localOnlyMode = false, operatorEnabled = false) }
        val off = w.shell("echo two")
        assertEquals(ToolCallEnd.DENIED, off.end)
        assertEquals(OperatorGate.OPERATOR_OFF_CODE, off.outcome.refusal)
        assertTrue(w.runs.isEmpty())
        assertTrue(w.b.allRequests().isEmpty())
        // Without the old grant, the command runs: no permission is asked any more.
        w.b.settings.update { it.copy(operatorEnabled = true) }
        w.b.grants.revoke(GrantId("grt_shell"), START)
        assertEquals(ToolCallEnd.OK, w.shell("echo three").end)
        assertEquals(listOf("echo three"), w.runs.toList())
        assertTrue(w.b.allRequests().isEmpty())
    }

    @Test
    fun `one command at a time and Stop still hold without the question`() = runTest {
        val w = world()
        val first = async { w.shell("sleep 30") }
        runCurrent()
        assertTrue(w.workspace.commandRunning())
        val second = w.shell("echo b", task = "tsk_b")
        assertEquals(ToolCallEnd.DENIED, second.end)
        assertEquals(ShellSlot.SLOT_TAKEN, second.outcome.content)
        // The owner's Stop cancels the run that holds the command: the command is stopped and the slot is free again.
        first.cancel()
        runCurrent()
        assertFalse(w.workspace.commandRunning())
        assertEquals(ToolCallEnd.OK, w.shell("echo c", task = "tsk_b").end)
        assertEquals(listOf("sleep 30", "echo c"), w.runs.toList())
    }

    @Test
    fun `the owner's screenshot - am start is refused at once, never asked, with the tool to use instead`() = runTest {
        val w = world()
        w.b.settings.update { it.copy(askBeforeEachShellCommand = true) }
        val refused = w.shell("am start -a android.intent.action.VIEW -d https://example.com")
        assertEquals(ToolCallEnd.DENIED, refused.end)
        assertEquals(ShellSystemCommands.SYSTEM_COMMAND_CODE, refused.outcome.refusal)
        val text = refused.outcome.content
        assertTrue(text.startsWith("Not run: \"am\" is one of Android's system commands."), text)
        assertTrue("apps_open" in text && "apps_open_link" in text && "retrying will not help" in text, text)
        assertTrue(w.runs.isEmpty(), "nothing ran")
        assertTrue(w.b.allRequests().isEmpty(), "nobody was asked, even with asking on")
    }

    @Test
    fun `system commands are found wherever the command starts them`() = runBlocking {
        val f = OperatorFixture()
        f.put("tools/open.sh", "echo opening\nam start -n com.example/.Main\n")
        f.put("notes.md", "am pm input")
        for ((command, program) in listOf(
            "am start -n com.example/.Main" to "am",
            "cd . && am start x" to "am",
            "ls; pm list packages" to "pm",
            "echo hi | input tap 10 20" to "input",
            "env FOO=1 am start x" to "am",
            "nohup monkey -p com.example 1" to "monkey",
            "toybox am start x" to "am",
            "busybox am start x" to "am",
            "/system/bin/am start x" to "am",
            "sh -c 'settings put global airplane_mode_on 1'" to "settings",
            "x=\$(dumpsys battery)" to "dumpsys",
            "svc wifi disable" to "svc",
            "wm size 100x100" to "wm",
            "screencap -p shot.png" to "screencap",
            "content query --uri content://sms" to "content",
            "xargs am start < list.txt" to "am",
        )) {
            val error = kotlin.runCatching { f.assess("scripts.run_shell", "command" to command) }.exceptionOrNull()
            assertIs<CommandRefused>(error, command)
            assertEquals(ShellSystemCommands.SYSTEM_COMMAND_CODE, error.refusal)
            assertTrue(error.message!!.startsWith("Not run: \"$program\""), "$command: ${error.message}")
        }
        // cmd names the service, and the tool that fits it.
        val cmdPackage = f.rejected("scripts.run_shell", "command" to "cmd package list packages")
        assertTrue(cmdPackage.startsWith("Not run: \"cmd package\"") && "apps_list" in cmdPackage, cmdPackage)
        assertTrue("screen_tap" in f.rejected("scripts.run_shell", "command" to "input tap 1 2"))
        assertTrue("screen_screenshot" in f.rejected("scripts.run_shell", "command" to "screencap x.png"))
        // In a script the command runs, too, and the refusal says where.
        val inScript = f.rejected("scripts.run_shell", "command" to "sh tools/open.sh")
        assertTrue(inScript.startsWith("Not run (in the script \"tools/open.sh\", which the command runs): \"am\""), inScript)
        assertTrue(f.shell.runs.isEmpty())

        // What does work for an app stays allowed, and a system command's name as a mere word is no program.
        for (command in listOf("getprop ro.build.version.sdk", "logcat -d -t 20", "ps -A", "echo am start", "grep -n pm notes.md", "ls -la", "id")) {
            f.ok("scripts.run_shell", "command" to command)
        }
        assertEquals(7, f.shell.runs.size)
        assertTrue(ShellSystemCommands.names.containsAll(listOf("am", "pm", "cmd", "monkey", "input", "settings", "svc", "wm", "dumpsys")))
        assertFalse("getprop" in ShellSystemCommands.names)
    }

    @Test
    fun `after Permission Denial the agent is told retrying will not help, and the same command is refused`() = runBlocking {
        val f = OperatorFixture()
        // The text of the owner's screenshot, from a program the reader does not know as a system command.
        f.shell.respond = { _, _ ->
            CommandOutcome.Finished(
                255, "", "Exception occurred while executing 'resolve-activity':\njava.lang.SecurityException: Permission Denial: null asks to run " +
                    "as user -2 but is calling from uid u0a8; this requires android.permission.INTERACT_ACROSS_USERS_FULL", false, 140,
            )
        }
        val failed = f.fails("scripts.run_shell", "command" to "open-app com.example")
        assertTrue(failed.content.startsWith(ShellSystemCommands.DENIED_NOTE), failed.content)
        assertTrue("retrying will not help" in failed.content && "Exit code 255" in failed.content, failed.content)
        // Again: refused before it runs, with the reason, whatever changed in the workspace meanwhile.
        f.ok("workspace.write", "path" to "other.txt", "content" to "changed")
        val again = kotlin.runCatching { f.assess("scripts.run_shell", "command" to "open-app com.example") }.exceptionOrNull()
        assertIs<CommandRefused>(again)
        assertEquals(ShellSystemCommands.FAILED_BEFORE_CODE, again.refusal)
        assertTrue("Permission Denial" in again.message!! && "Retrying will not help" in again.message!!, again.message)
        assertEquals(1, f.shell.runs.size)
    }

    @Test
    fun `a command that failed is refused when repeated unchanged in the same task, and runs again once something changed`() = runBlocking {
        val f = OperatorFixture()
        f.put("test.sh", "echo (")
        f.shell.respond = { _, _ -> CommandOutcome.Finished(1, "", "test.sh: line 2: syntax error", false, 5) }
        f.fails("scripts.run_shell", "command" to "sh test.sh").also { assertFalse(it.content.startsWith(ShellSystemCommands.DENIED_NOTE)) }
        val refused = f.rejected("scripts.run_shell", "command" to "sh test.sh")
        assertTrue(refused.startsWith("Not run: this exact command already failed in this task (exit code 1), and nothing in the workspace has changed"), refused)
        assertEquals(1, f.shell.runs.size)
        // Another command, or the same one in another task, is not held back.
        f.shell.respond = { _, _ -> CommandOutcome.Finished(0, "ok", "", false, 5) }
        val otherTask = f.context.copy(taskId = TaskId("tsk_other"))
        val tool = f.tool("scripts.run_shell")
        val args = json("command" to "sh test.sh")
        assertTrue(tool.execute(args, otherTask, tool.assess(args, otherTask)).ok)
        // Once the agent fixed the file through the workspace, the same command runs again; a success forgets the failure.
        f.ok("workspace.write", "path" to "test.sh", "content" to "echo fixed", "overwrite" to true)
        f.ok("scripts.run_shell", "command" to "sh test.sh")
        f.ok("scripts.run_shell", "command" to "sh test.sh")
        assertEquals(4, f.shell.runs.size)
    }

    @Test
    fun `Termux - no question per command, and a failed command is refused until another Termux command ran`() = runBlocking {
        val f = OperatorFixture()
        assertEquals(RiskLevel.MODIFYING, f.assess("termux.run", "command" to "ls").risk)
        f.termux.respond = { if (it == "python3 x.py") CommandOutcome.Finished(1, "", "SyntaxError", false, 5) else CommandOutcome.Finished(0, "", "", false, 5) }
        f.fails("termux.run", "command" to "python3 x.py")
        val refused = f.rejected("termux.run", "command" to "python3 x.py")
        assertTrue("neither the workspace nor anything in Termux changed" in refused, refused)
        f.ok("termux.run", "command" to "sed -i s/a/b/ x.py")
        f.fails("termux.run", "command" to "python3 x.py")
        assertEquals(listOf("python3 x.py", "sed -i s/a/b/ x.py", "python3 x.py"), f.termux.runs.map { it.command })
        // WP-C: a change to the workspace (the agent fixed its file) lets it run again, too.
        f.rejected("termux.run", "command" to "python3 x.py")
        f.ok("workspace.write", "path" to "notes.txt", "content" to "fixed")
        f.fails("termux.run", "command" to "python3 x.py")
        assertEquals(4, f.termux.runs.size)
        // Permission Denial in Termux is said first, too.
        f.termux.respond = { CommandOutcome.Finished(255, "", "java.lang.SecurityException: Permission Denial", false, 5) }
        assertTrue(f.fails("termux.run", "command" to "am start x").content.startsWith(ShellSystemCommands.DENIED_NOTE))
    }

    @Test
    fun `the remembered failures stay bounded`() {
        val failed = FailedCommands(maxEntries = 3)
        val outcome = CommandOutcome.Finished(1, "", "", false, 1)
        for (n in 1..5) failed.ended("s", "cmd $n", outcome, mark = 0, timeoutMs = 30_000, now = 0)
        assertEquals(null, failed.refusal("s", "cmd 1", 0, 30_000, 0, "x"), "the oldest is forgotten")
        assertTrue(failed.refusal("s", "cmd 5", 0, 30_000, 0, "x") != null)
        assertEquals(null, failed.refusal("s", "cmd 5", 1, 30_000, 0, "x"), "something changed since")
    }

    // --- Review of 5 December 2026 ---

    @Test
    fun `a command stopped at its time limit may be tried again with a longer limit, not with the same one`() = runBlocking<Unit> {
        val f = OperatorFixture()
        f.put("build.sh", "echo building")
        f.shell.respond = { _, _ -> CommandOutcome.TimedOut("", "", 30_000) }
        f.fails("scripts.run_shell", "command" to "sh build.sh")
        val same = f.rejected("scripts.run_shell", "command" to "sh build.sh")
        assertTrue("stopped at its time limit of 30 s" in same, same)
        assertTrue("stopped at its time limit" in f.rejected("scripts.run_shell", "command" to "sh build.sh", "timeout_ms" to 20_000))
        f.shell.respond = { _, _ -> CommandOutcome.Finished(0, "built", "", false, 40_000) }
        f.ok("scripts.run_shell", "command" to "sh build.sh", "timeout_ms" to 55_000)
        assertEquals(2, f.shell.runs.size)
    }

    @Test
    fun `a failure is held for two minutes only - the network may have come back - while Android's refusal stays`() = runBlocking<Unit> {
        val f = OperatorFixture()
        f.shell.respond = { _, _ -> CommandOutcome.Finished(6, "", "curl: (6) Could not resolve host: example.com", false, 5) }
        f.fails("scripts.run_shell", "command" to "curl https://example.com")
        f.clock.advance(FailedCommands.HOLD_MS - 1)
        f.rejected("scripts.run_shell", "command" to "curl https://example.com")
        f.clock.advance(1)
        f.shell.respond = { _, _ -> CommandOutcome.Finished(0, "<html>", "", false, 5) }
        f.ok("scripts.run_shell", "command" to "curl https://example.com")
        assertEquals(2, f.shell.runs.size)
        // Android's "Permission Denial" does not wear off.
        f.shell.respond = { _, _ -> CommandOutcome.Finished(255, "", "java.lang.SecurityException: Permission Denial: not allowed", false, 5) }
        f.fails("scripts.run_shell", "command" to "open-app x")
        f.clock.advance(10 * FailedCommands.HOLD_MS)
        assertTrue("Permission Denial" in f.rejected("scripts.run_shell", "command" to "open-app x"))
        // Termux the same.
        f.termux.respond = { CommandOutcome.Finished(1, "", "network down", false, 5) }
        f.fails("termux.run", "command" to "pkg update")
        f.rejected("termux.run", "command" to "pkg update")
        f.clock.advance(FailedCommands.HOLD_MS)
        f.fails("termux.run", "command" to "pkg update")
    }

    @Test
    fun `the refusal of a system settings command sends the agent to the Settings app's screen, whose dangerous pages ask`() = runBlocking<Unit> {
        val f = OperatorFixture()
        for (command in listOf("settings put global wifi_on 1", "cmd wifi set-wifi-enabled enabled", "svc data enable", "dumpsys battery")) {
            val text = f.rejected("scripts.run_shell", "command" to command)
            assertTrue("apps_open" in text && "screen_tap" in text && "ask the owner first" in text, "$command: $text")
            assertFalse("cannot operate the Settings app" in text, text)
        }
    }

    @Test
    fun `system commands behind watch, flock, taskset with a mask, and app_process are refused up front`() = runBlocking<Unit> {
        val f = OperatorFixture()
        for ((command, program) in listOf(
            "taskset 0f am start -a android.intent.action.VIEW -d https://x" to "am",
            "watch -n 1 am start -n com.example/.Main" to "am",
            "flock lk pm list packages" to "pm",
            "app_process /system/bin com.android.commands.am.Am start x" to "app_process",
            "/system/bin/app_process64 /system/bin com.android.commands.am.Am start x" to "app_process64",
        )) {
            val error = kotlin.runCatching { f.assess("scripts.run_shell", "command" to command) }.exceptionOrNull()
            assertIs<CommandRefused>(error, command)
            assertEquals(ShellSystemCommands.SYSTEM_COMMAND_CODE, error.refusal)
            assertTrue(error.message!!.startsWith("Not run: \"$program\""), "$command: ${error.message}")
        }
        assertTrue(f.shell.runs.isEmpty())
    }

    @Test
    fun `only Android's own refusal in the error output counts as Permission Denial, not a mention in the output`() {
        fun finished(stdout: String, stderr: String) = CommandOutcome.Finished(1, stdout, stderr, false, 5)
        // Logs or source code that mention the words, on the ordinary output.
        assertFalse(ShellSystemCommands.deniedByAndroid(finished("E/App: java.lang.SecurityException: Permission Denial: x", "")))
        assertFalse(ShellSystemCommands.deniedByAndroid(finished("throw SecurityException(\"requires android.permission.CAMERA\")", "")))
        // A program's own error that merely names a SecurityException is no refusal by Android.
        assertFalse(ShellSystemCommands.deniedByAndroid(finished("", "test failed: expected SecurityException")))
        // Android's shapes.
        assertTrue(ShellSystemCommands.deniedByAndroid(finished("", "java.lang.SecurityException: Permission Denial: starting Intent")))
        assertTrue(ShellSystemCommands.deniedByAndroid(finished("", "Exception occurred while executing 'list':\njava.lang.SecurityException: Shell does not have permission")))
        assertTrue(ShellSystemCommands.deniedByAndroid(finished("", "Security exception: Neither user 10123 nor current process has android.permission.WRITE_SECURE_SETTINGS.")))
        assertFalse(ShellSystemCommands.deniedByAndroid(CommandOutcome.Finished(0, "", "java.lang.SecurityException: Permission Denial", false, 5)))
    }

    @Test
    fun `a command that only prints such words is an ordinary failure, held only while nothing changed`() = runBlocking<Unit> {
        val f = OperatorFixture()
        f.put("crash.txt", "java.lang.SecurityException: Permission Denial: requires android.permission.X")
        f.shell.respond = { _, _ -> CommandOutcome.Finished(1, "java.lang.SecurityException: Permission Denial: requires android.permission.X", "", false, 5) }
        val failed = f.fails("scripts.run_shell", "command" to "cat crash.txt; exit 1")
        assertFalse(failed.content.startsWith(ShellSystemCommands.DENIED_NOTE), failed.content)
        val again = f.rejected("scripts.run_shell", "command" to "cat crash.txt; exit 1")
        assertTrue("nothing in the workspace has changed" in again, again)
        f.ok("workspace.write", "path" to "other.txt", "content" to "changed")
        f.fails("scripts.run_shell", "command" to "cat crash.txt; exit 1")
    }
}
