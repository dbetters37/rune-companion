package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.operator.CommandOutcome
import com.aicontrolcenter.core.operator.RelativePath
import com.aicontrolcenter.core.operator.TermuxAvailability
import com.aicontrolcenter.core.tools.OwnerAsk
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The project mirror of `termux.run` (WP-C), against real bash: every script the app sends Termux runs here with `bash -s`
 * in a temporary home, as Termux's RUN_COMMAND runs it there. What a real phone's Termux does is not measured here.
 */
class TermuxProjectMirrorTest {
    private val f = OperatorFixture()
    private val home: File = Files.createTempDirectory("aicc-termux-home").toFile()
    private val outside: File = Files.createTempDirectory("aicc-outside").toFile()
    private val folder = File(home, "aicc/agent_agt_operator")

    /** The objective of the fixture's calls (no task: the agent's scope). */
    private val scope = "agent:agt_operator"

    /** Marks workspace folders as made by this objective: everything in them is its own ([TaskFiles]). */
    private fun ownFolder(vararg paths: String) = paths.forEach { f.dependencies.taskFiles.madeFolder(scope, RelativePath.of(it)) }

    private fun own(vararg paths: String) = paths.forEach { f.dependencies.taskFiles.wrote(scope, RelativePath.of(it)) }

    init {
        assumeTrue("bash, base64 and sha256sum are needed", File("/bin/bash").exists() && File("/usr/bin/sha256sum").exists())
        f.termux.respond = ::bash
    }

    private fun bash(script: String): CommandOutcome {
        val out = File.createTempFile("out", ".txt")
        val err = File.createTempFile("err", ".txt")
        val started = System.currentTimeMillis()
        val process = ProcessBuilder("bash", "-s").directory(home).redirectOutput(out).redirectError(err)
            .apply { environment()["HOME"] = home.absolutePath }.start()
        process.outputStream.use { it.write(script.toByteArray()) }
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return CommandOutcome.TimedOut(out.readText(), err.readText(), 60_000)
        }
        return CommandOutcome.Finished(process.exitValue(), out.readText(), err.readText(), false, System.currentTimeMillis() - started)
    }

    @Test
    fun `files are copied to Termux, the command runs there, and changed text files come back`() = runBlocking<Unit> {
        ownFolder("proj")
        f.put("proj/run.sh", "sed -i s/old/new/ data.txt\necho made > out/made.txt\ncat data.txt\n")
        f.put("proj/data.txt", "old value\n")
        File(f.root, "proj/out").mkdirs()
        val first = f.ok("termux.run", "command" to "mkdir -p out; bash run.sh", "project" to "proj")
        assertTrue("new value" in first.content, first.content)
        assertTrue("Copied to Termux: proj/data.txt, proj/run.sh." in first.content, first.content)
        assertTrue("Copied back to the workspace: proj/data.txt, proj/out/made.txt." in first.content, first.content)
        // For the task's record (bench p12, P12-4): the files the run wrote, in the answer's data, not in the model's text.
        assertEquals(
            listOf("proj/data.txt", "proj/out/made.txt"),
            ((first.data as kotlinx.serialization.json.JsonObject)[ScriptTools.WRITTEN] as kotlinx.serialization.json.JsonArray).map { (it as kotlinx.serialization.json.JsonPrimitive).content },
        )
        assertEquals("new value\n", f.file("proj/data.txt").readText())
        assertEquals("made\n", f.file("proj/out/made.txt").readText())
        assertTrue(File(folder, "proj/run.sh").isFile, "the copy lives in Termux's home, in the objective's folder")

        // Nothing changed: nothing is copied either way, and the answer says so.
        val second = f.ok("termux.run", "command" to "cat data.txt", "project" to "proj")
        assertFalse("Copied to Termux" in second.content, second.content)
        assertTrue("No file changed in Termux." in second.content, second.content)
        // A file removed from the workspace is removed from the copy too.
        f.file("proj/out/made.txt").delete()
        f.ok("termux.run", "command" to "true", "project" to "proj")
        assertFalse(File(folder, "proj/out/made.txt").exists())
    }

    @Test
    fun `links in Termux never lead a copy outside the project folder`() = runBlocking<Unit> {
        ownFolder("proj", "linked")
        val secret = File(outside, "secret.txt").apply { writeText("outside") }
        File(folder, "proj").mkdirs()
        Files.createSymbolicLink(File(folder, "proj/data.txt").toPath(), secret.toPath())
        Files.createSymbolicLink(File(folder, "linked").toPath(), outside.toPath())
        f.put("proj/data.txt", "workspace text\n")
        f.put("linked/a.txt", "a\n")

        f.ok("termux.run", "command" to "ln -s ${outside.absolutePath}/secret.txt leak.txt; ln -s ${outside.absolutePath} dir; cat data.txt", "project" to "proj")
        assertEquals("outside", secret.readText(), "a link where a file goes is replaced, not written through")
        assertEquals("workspace text\n", File(folder, "proj/data.txt").readText())
        assertFalse(f.file("proj/leak.txt").exists(), "a link made in Termux is not copied back")
        assertFalse(f.file("proj/dir").exists())

        f.ok("termux.run", "command" to "ls", "project" to "linked")
        assertFalse(Files.isSymbolicLink(File(folder, "linked").toPath()), "a linked project folder is replaced by a real one")
        assertEquals(listOf("secret.txt"), outside.list()!!.toList(), "nothing was written outside")
    }

    @Test
    fun `size caps hold both ways and binary files stay in Termux`() = runBlocking<Unit> {
        ownFolder("proj")
        f.put("proj/big.txt", "x".repeat(600 * 1024))
        f.put("proj/small.txt", "s")
        val outcome = f.ok(
            "termux.run", "project" to "proj",
            "command" to "head -c 300000 /dev/zero | tr '\\0' a > big_out.txt; printf 'A\\000B' > bin.dat; echo ok > fine.txt",
        )
        assertTrue("Not copied to Termux: proj/big.txt (" in outcome.content, outcome.content)
        assertFalse(File(folder, "proj/big.txt").exists())
        assertTrue("proj/big_out.txt (" in outcome.content && "proj/bin.dat (not text)" in outcome.content, outcome.content)
        assertFalse(f.file("proj/big_out.txt").exists())
        assertFalse(f.file("proj/bin.dat").exists())
        assertEquals("ok\n", f.file("proj/fine.txt").readText())
    }

    @Test
    fun `the top level mirrors its own files only`() = runBlocking<Unit> {
        f.put("main.sh", "echo top\n")
        own("main.sh")
        f.put("deep/inner.txt", "inner\n")
        val outcome = f.ok("termux.run", "command" to "bash main.sh > result.txt; mkdir -p sub; echo s > sub/x.txt", "project" to ".")
        assertTrue("Copied to Termux: main.sh." in outcome.content, outcome.content)
        assertEquals("top\n", f.file("result.txt").readText())
        assertFalse(f.file("sub/x.txt").exists(), "files in folders made in Termux's top-level copy stay there")
    }

    @Test
    fun `a failed run may run again once the workspace changed`() = runBlocking<Unit> {
        ownFolder("proj")
        f.put("proj/run.sh", "exit 3\n")
        val failed = f.fails("termux.run", "command" to "bash run.sh", "project" to "proj")
        assertTrue("Exit code 3" in failed.content, failed.content)
        assertTrue("neither the workspace nor anything in Termux changed" in f.rejected("termux.run", "command" to "bash run.sh", "project" to "proj"))
        f.ok("workspace.edit", "path" to "proj/run.sh", "edits" to listOf(mapOf("find" to "exit 3", "replace" to "echo fixed")))
        val fixed = f.ok("termux.run", "command" to "bash run.sh", "project" to "proj")
        assertTrue("fixed" in fixed.content, fixed.content)
    }

    @Test
    fun `a background job starts, is checked, and its files come back when it ended`() = runBlocking<Unit> {
        ownFolder("proj")
        f.put("proj/job.sh", "sleep 1\necho finished > done.txt\necho all done\n")
        val started = f.ok("termux.run", "command" to "bash job.sh", "project" to "proj", "background" to true)
        assertTrue("Started the background job \"j1\"" in started.content, started.content)
        var answer = f.run("termux.run", "job" to "j1").second
        val until = System.currentTimeMillis() + 15_000
        while ("still running" in answer.content && System.currentTimeMillis() < until) {
            Thread.sleep(300)
            answer = f.run("termux.run", "job" to "j1").second
        }
        assertTrue(answer.ok && "all done" in answer.content, answer.content)
        assertEquals("finished\n", f.file("proj/done.txt").readText())
        assertTrue("There is no job" in f.fails("termux.run", "job" to "j1").content, "an ended job is forgotten")
        assertTrue("There is no job" in f.fails("termux.run", "job" to "j9").content)
        // An install needs no project (review of 7 December 2026): it runs in the objective's own folder, with no copies.
        val install = f.ok("termux.run", "command" to "echo installed", "background" to true)
        assertTrue("Started the background job \"j2\"" in install.content && "_jobs" in install.content, install.content)
        assertTrue("installed" in f.ok("termux.run", "job" to "j2", "timeout_ms" to 10_000).content)
    }

    @Test
    fun `a job check waits for news in Termux, and a job that runs on is not the same answer twice`() = runBlocking<Unit> {
        ownFolder("proj")
        f.put("proj/slow.sh", "sleep 2\necho finished\n")
        f.ok("termux.run", "command" to "bash slow.sh", "project" to "proj", "background" to true)
        // One check waits until the job has ended, instead of answering "still running" at once.
        val ended = f.ok("termux.run", "job" to "j1", "timeout_ms" to 20_000)
        assertTrue("finished" in ended.content && "still running" !in ended.content, ended.content)

        f.put("proj/quiet.sh", "sleep 30\n")
        f.ok("termux.run", "command" to "bash quiet.sh", "project" to "proj", "background" to true)
        val started = System.currentTimeMillis()
        val first = f.ok("termux.run", "job" to "j2", "timeout_ms" to 2_000).content
        assertTrue(System.currentTimeMillis() - started >= 1_500, "the check waited in Termux for the job to end or write more")
        f.clock.advance(2_000)
        val second = f.ok("termux.run", "job" to "j2", "timeout_ms" to 2_000).content
        assertTrue("still running (for" in first, first)
        assertTrue(first != second, "the stuck-loop guard keys on the answer: a job that runs on answers with how long it ran")
        f.run("termux.run", "job" to "j2", "stop" to true)
    }

    @Test
    fun `only the objective's own files go to Termux, and the owner's files never come back replaced`() = runBlocking<Unit> {
        f.put("notes-dump.txt", "the owner's private notes\n")
        f.put("budget.md", "owner budget\n")
        f.put("tool.sh", "echo ran > budget.md; echo made > out.txt; ls\n")
        own("tool.sh")
        val outcome = f.ok("termux.run", "command" to "bash tool.sh", "project" to ".")
        assertFalse(File(folder, "_top/notes-dump.txt").exists(), "the owner's notes are not copied into Termux")
        assertFalse("notes-dump.txt" in outcome.content, outcome.content)
        assertTrue("Not copied to Termux: 2 files this objective did not write" in outcome.content, outcome.content)
        assertEquals("owner budget\n", f.file("budget.md").readText(), "a file the objective did not write is not replaced from Termux")
        assertTrue("budget.md (the workspace file of that name was not written by this objective" in outcome.content, outcome.content)
        assertEquals("made\n", f.file("out.txt").readText())
        assertTrue(f.dependencies.taskFiles.owns(scope, RelativePath.of("out.txt")))
        assertFalse(f.dependencies.taskFiles.owns(scope, RelativePath.of("budget.md")))
        val details = f.assess("termux.run", "command" to "bash tool.sh", "project" to ".").details.joinToString("\n")
        assertTrue("that this objective wrote" in details && "2 other files there (yours, or another objective's) are not copied" in details, details)
    }

    @Test
    fun `the first copy in this process starts from a clean folder, so a file deleted meanwhile does not come back`() = runBlocking<Unit> {
        // A copy left in Termux by an earlier run of the app: old.py was trashed from the workspace since.
        File(folder, "tool").mkdirs()
        File(folder, "tool/old.py").writeText("print('old')\n")
        File(folder, "tool/node_modules").mkdirs()
        File(folder, "tool/node_modules/kept.js").writeText("cache")
        ownFolder("tool")
        f.put("tool/main.py", "print('new')\n")
        val outcome = f.ok("termux.run", "command" to "ls", "project" to "tool")
        assertFalse(f.file("tool/old.py").exists(), "a stale copy is not written back: " + outcome.content)
        assertFalse(File(folder, "tool/old.py").exists())
        assertTrue(File(folder, "tool/node_modules/kept.js").exists(), "tool caches stay")
    }

    @Test
    fun `a program file that sends email asks the owner, as the same command typed directly does`() = runBlocking<Unit> {
        ownFolder("tools")
        f.put("tools/notify.sh", "printf 'Subject: done\\n\\nresults' | msmtp someone@example.com\n")
        assertEquals(OwnerAsk.MESSAGE, f.assess("termux.run", "command" to "bash notify.sh", "project" to "tools").ask)
        f.put("tools/notify.sh", "echo \"\$REPORT\" | mail -s done someone@example.com\n")
        assertEquals(OwnerAsk.MESSAGE, f.assess("termux.run", "command" to "bash notify.sh", "project" to "tools").ask)
        f.put("tools/notify.sh", "import smtplib\n")
        assertEquals(OwnerAsk.MESSAGE, f.assess("termux.run", "command" to "python3 notify.sh", "project" to "tools").ask)
        f.put("tools/notify.sh", "# check the mail settings later\necho hello\n")
        assertEquals(null, f.assess("termux.run", "command" to "bash notify.sh", "project" to "tools").ask)
        assertEquals(OwnerAsk.MESSAGE, f.assess("termux.run", "command" to "cat > s.sh <<'E'\nmsmtp a@b.c\nE\nbash s.sh").ask)
    }

    @Test
    fun `stopping an objective stops its jobs in Termux, and its end removes its folder`() = runBlocking<Unit> {
        ownFolder("proj")
        f.put("proj/crawl.sh", "sleep 60\n")
        f.ok("termux.run", "command" to "bash crawl.sh", "project" to "proj", "background" to true)
        val pid = File(folder, "proj/.aicc/j1.pid").readText().trim().toLong()
        assertTrue(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
        val leftovers = f.dependencies.termuxLeftovers
        assertTrue(leftovers.stopped(scope, ended = false, termux = f.termux))
        val until = System.currentTimeMillis() + 5_000
        while (ProcessHandle.of(pid).map { it.isAlive }.orElse(false) && System.currentTimeMillis() < until) Thread.sleep(100)
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "the job was stopped")
        assertEquals("143", File(folder, "proj/.aicc/j1.exit").readText().trim())
        assertTrue(folder.exists(), "a paused objective keeps its folder")
        assertTrue(leftovers.stopped(scope, ended = true, termux = f.termux))
        assertFalse(folder.exists(), "an ended objective's folder is removed")
        assertFalse(leftovers.stopped("task:never-used", ended = true, termux = f.termux), "nothing is sent for an objective that did not use Termux")
    }

    @Test
    fun `a large file goes to Termux and back in parts, each call under the runner's limit`() = runBlocking<Unit> {
        ownFolder("data")
        val big = (1..12_000).joinToString("\n") { "row $it,${it * 7}" } // about 140 KB
        f.put("data/rows.csv", big)
        val outcome = f.ok("termux.run", "command" to "sha256sum rows.csv > sum.txt; cp rows.csv copy.csv; echo x >> copy.csv", "project" to "data")
        assertTrue(f.termux.runs.all { it.command.length < 64_000 }, "every script stays under TermuxCommandRunner.MAX_COMMAND_CHARS")
        assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(big.toByteArray()).joinToString("") { "%02x".format(it) },
            f.file("data/sum.txt").readText().substringBefore(' '), "the file arrived whole")
        assertEquals(big + "x\n", f.file("data/copy.csv").readText(), "a large file came back whole: " + outcome.content)
    }

    @Test
    fun `without Termux the tool explains the set-up in plain words`() = runBlocking<Unit> {
        f.termux.availability = TermuxAvailability.NOT_INSTALLED
        val missing = f.fails("termux.run", "command" to "python3 main.py", "project" to ".")
        assertTrue("Termux is not installed" in missing.content && "scripts_run_js" in missing.content, missing.content)
        f.termux.availability = TermuxAvailability.PERMISSION_MISSING
        val denied = f.fails("termux.run", "command" to "python3 main.py")
        assertTrue("Allow Termux commands" in denied.content && "allow-external-apps" in denied.content, denied.content)
        assertTrue(f.termux.runs.isEmpty())
        val ready = f.tool("termux.run") as com.aicontrolcenter.framework.tools.ToolReadiness
        assertFalse(ready.readyHere())
        f.termux.availability = TermuxAvailability.READY
        assertTrue(ready.readyHere())
    }

    @Test
    fun `a project folder that is not there is named, with similar ones`() = runBlocking<Unit> {
        f.put("primes/main.sh", "echo 2\n")
        val outcome = f.fails("termux.run", "command" to "bash main.sh", "project" to "prime")
        assertTrue("There is no workspace folder \"prime\"" in outcome.content && "primes" in outcome.content, outcome.content)
    }

    @Test
    fun `the scripts quote every path and keep payloads out of the shell`() {
        val name = "it's \$(rm -rf ~).txt"
        val script = TermuxScripts.push("aicc/s/p", listOf(name to "x".toByteArray()), emptyList())
        assertTrue(TermuxScripts.sq(name) in script, script)
        assertEquals("'a'\\''b'", TermuxScripts.sq("a'b"))
        val manifest = TermuxScripts.readManifest("F ${"a".repeat(64)} 3 ${java.util.Base64.getEncoder().encodeToString("x/y.txt".toByteArray())}\nEND\n")!!
        assertEquals(listOf(TermuxScripts.Entry("x/y.txt", 3, "a".repeat(64))), manifest.entries)
        assertEquals(null, TermuxScripts.readManifest("F - 3 eA==\n"), "a cut-off listing is not trusted")
    }

    @Test
    fun `adding to or editing the owner's file does not make it the objective's own, a file or folder it made does`() = runBlocking<Unit> {
        // Review of 7 December 2026: an append, replace or edit of the owner's file made it count as written by the task.
        val files = f.dependencies.taskFiles
        f.put("journal.md", "owner text\n")
        f.ok("workspace.append", "path" to "journal.md", "content" to "\nmore")
        f.ok("workspace.edit", "path" to "journal.md", "edits" to listOf(mapOf("find" to "more", "replace" to "less")))
        assertFalse(files.owns(scope, RelativePath.of("journal.md")))
        f.ok("workspace.append", "path" to "log.md", "content" to "first line")
        assertTrue(files.owns(scope, RelativePath.of("log.md")), "a file the append created is its own")
        f.ok("workspace.write", "path" to "made/deep/a.txt", "content" to "x")
        f.put("made/deep/b.txt", "written by a program the task ran")
        assertTrue(files.owns(scope, RelativePath.of("made/deep/b.txt")), "a folder it made holds its own files")
        f.ok("workspace.make_folder", "path" to "empty")
        assertTrue(files.owns(scope, RelativePath.of("empty/x.txt")))
        assertFalse(files.owns(scope, RelativePath.of("madeup.txt")))
        assertFalse(files.owns("task:other", RelativePath.of("log.md")), "another objective does not own it")
    }
}
