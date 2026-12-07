package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.operator.CommandOutcome
import com.aicontrolcenter.core.operator.TermuxAvailability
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
    fun `files are copied to Termux, the command runs there, and changed text files come back`() = runBlocking {
        f.put("proj/run.sh", "sed -i s/old/new/ data.txt\necho made > out/made.txt\ncat data.txt\n")
        f.put("proj/data.txt", "old value\n")
        File(f.root, "proj/out").mkdirs()
        val first = f.ok("termux.run", "command" to "mkdir -p out; bash run.sh", "project" to "proj")
        assertTrue("new value" in first.content, first.content)
        assertTrue("Copied to Termux: proj/data.txt, proj/run.sh." in first.content, first.content)
        assertTrue("Copied back to the workspace: proj/data.txt, proj/out/made.txt." in first.content, first.content)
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
    fun `links in Termux never lead a copy outside the project folder`() = runBlocking {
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
    fun `size caps hold both ways and binary files stay in Termux`() = runBlocking {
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
    fun `the top level mirrors its own files only`() = runBlocking {
        f.put("main.sh", "echo top\n")
        f.put("deep/inner.txt", "inner\n")
        val outcome = f.ok("termux.run", "command" to "bash main.sh > result.txt; mkdir -p sub; echo s > sub/x.txt", "project" to ".")
        assertTrue("Copied to Termux: main.sh." in outcome.content, outcome.content)
        assertEquals("top\n", f.file("result.txt").readText())
        assertFalse(f.file("sub/x.txt").exists(), "files in folders made in Termux's top-level copy stay there")
    }

    @Test
    fun `a failed run may run again once the workspace changed`() = runBlocking {
        f.put("proj/run.sh", "exit 3\n")
        val failed = f.fails("termux.run", "command" to "bash run.sh", "project" to "proj")
        assertTrue("Exit code 3" in failed.content, failed.content)
        assertTrue("neither the workspace nor anything in Termux changed" in f.rejected("termux.run", "command" to "bash run.sh", "project" to "proj"))
        f.ok("workspace.edit", "path" to "proj/run.sh", "edits" to listOf(mapOf("find" to "exit 3", "replace" to "echo fixed")))
        val fixed = f.ok("termux.run", "command" to "bash run.sh", "project" to "proj")
        assertTrue("fixed" in fixed.content, fixed.content)
    }

    @Test
    fun `a background job starts, is checked, and its files come back when it ended`() = runBlocking {
        f.put("proj/job.sh", "sleep 1\necho finished > done.txt\necho all done\n")
        val started = f.ok("termux.run", "command" to "bash job.sh", "project" to "proj", "background" to true)
        assertTrue("Started the background job \"j1\"" in started.content, started.content)
        assertTrue("background job needs" in f.rejected("termux.run", "command" to "sleep 1", "background" to true))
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
    }

    @Test
    fun `without Termux the tool explains the set-up in plain words`() = runBlocking {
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
    fun `a project folder that is not there is named, with similar ones`() = runBlocking {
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
}
