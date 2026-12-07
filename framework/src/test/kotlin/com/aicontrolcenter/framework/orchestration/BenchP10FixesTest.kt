package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.operator.HeadTail
import com.aicontrolcenter.core.tasks.TaskKind
import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskRequester
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.core.tools.ToolOutcome
import com.aicontrolcenter.framework.llm.TokenEstimator
import com.aicontrolcenter.framework.operator.OperatorFixture
import com.aicontrolcenter.framework.tools.ToolCallEnd
import com.aicontrolcenter.framework.tools.ToolExecution
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the preview10 bench left (p10-bench.md): the reviewer's folder listing read as files in the top folder (P10-1),
 * trashed files missing from the reviewer's change line (P10-2), "last run OK" for a saved program that never ran
 * cleanly (P10-3), a head-and-tail cut that joined two days of a plan (P10-4), and a bare title in the Done list (P10-5).
 */
class BenchP10FixesTest {
    private val ops = OperatorFixture()

    private fun exec(tool: String, vararg args: Pair<String, Any>, ok: Boolean = true, data: JsonObject? = null) =
        ToolExecution(
            ToolCallRequest("c", tool.replace('.', '_'), JsonObject(args.associate { (k, v) -> k to if (v is List<*>) JsonArray(v.map { JsonPrimitive(it as String) }) else JsonPrimitive(v as String) })),
            ops.tools.getValue(tool).spec, ToolOutcome(ok, if (ok) "Done." else "ReferenceError: \"require\" is not defined", data), if (ok) ToolCallEnd.OK else ToolCallEnd.FAILED, 1,
        )

    private fun call(id: String, name: String, vararg a: Pair<String, Any>) =
        ToolCallRequest(id, name, JsonObject(a.associate { (k, v) -> k to if (v is List<*>) JsonArray(v.map { JsonPrimitive(it as String) }) else JsonPrimitive(v as String) }))

    private fun task(title: String, status: TaskStatus = TaskStatus.RUNNING, result: String? = null, instructions: String = "Do: $title") =
        TaskRecord(
            id = TaskId("tsk_" + title.hashCode().toUInt()), rootId = TaskId("obj"), parentId = TaskId("obj"), kind = TaskKind.WORK, title = title,
            instructions = instructions, requestedBy = TaskRequester.Owner, status = status, result = result, createdAt = 1, updatedAt = 1,
        )

    // --- P10-1 and P10-2: the reviewer's evidence for folder work ---

    @Test
    fun `the reviewer sees one line per folder with full paths, and the trashed duplicate`() = runBlocking {
        ops.put("notes/contacts/stuff.txt", "Dana 555-0100\n")
        ops.put("notes/meetings/New Note (2).txt", "Monday standup\n")
        ops.put("notes/recipes/untitled1.txt", "Pancakes\n")
        ops.put("notes/tasks/todo!!.txt", "Pick up dry cleaning\n")
        val messages = listOf(
            ChatMessage.assistant("", listOf(call("1", "workspace_make_folder", "path" to "notes/contacts"), call("2", "workspace_move", "from" to "notes/stuff.txt", "to" to "notes/contacts/stuff.txt"))),
            ChatMessage.toolResult("1", "workspace_make_folder", "ok"),
            ChatMessage.toolResult("2", "workspace_move", "ok"),
            ChatMessage.assistant("", listOf(call("3", "workspace_trash", "paths" to listOf("notes/recipes/untitled1 copy.txt")))),
            ChatMessage.toolResult("3", "workspace_trash", "ok"),
        )
        val sorted = task("Sort the notes", result = "Sorted the notes into 4 folders and removed the duplicate.")
        val text = ReviewEvidence.gather(ops.workspace, sorted, messages, ReviewEvidence.OFF_PHONE_CHARS).text!!
        assertTrue("notes/: no files directly in it\n" in text, text)
        assertTrue("notes/contacts/: stuff.txt (14 bytes)\n" in text, text)
        assertTrue("notes/meetings/: New Note (2).txt (15 bytes)\n" in text, text)
        assertFalse("notes/: contacts/" in text, "no two-level names after the top folder: $text")
        // P10-2: the tool takes "paths", a list.
        assertTrue("moved notes/recipes/untitled1 copy.txt to the trash" in text, text)
        assertEquals("moved a.txt, b/c.txt to the trash", ReviewEvidence.actions(listOf(ChatMessage.assistant("", listOf(call("t", "workspace_trash", "paths" to listOf("a.txt", "./b/c.txt")))))))
        assertTrue(ReviewEvidence.touched(messages).any { it.path == "notes/recipes" && it.folder }, "the trashed file's folder is touched")

        // A file left in the top folder is said to be there; an empty subfolder is named in its parent's line.
        val lines = listOf("left.txt  (3 bytes)", "contacts/stuff.txt  (15 bytes)", "empty/", "meetings/sub/")
        assertEquals("notes/: left.txt (3 bytes), empty/\nnotes/contacts/: stuff.txt (15 bytes)\nnotes/meetings/: sub/", ReviewEvidence.byFolder("notes", lines))

        // Token impact (MEASURED with the estimator): the old one-line form against the new one for run 7's four folders.
        val runSeven = listOf("contacts/stuff.txt  (73 bytes)", "meetings/New Note (2).txt  (70 bytes)", "recipes/untitled1.txt  (84 bytes)", "tasks/todo!!.txt  (48 bytes)")
        val before = "notes/: " + runSeven.joinToString(", ")
        val after = ReviewEvidence.byFolder("notes", runSeven)
        println("P10-1 folder listing, run 7: before ${TokenEstimator.tokens(before)} tokens, after ${TokenEstimator.tokens(after)} tokens")
        println("P10-2 trash line: ${TokenEstimator.tokens("; moved notes/recipes/untitled1 copy.txt to the trash")} tokens when one file was trashed")
    }

    @Test
    fun `the ledger and the reviewer read trashed paths with the same parser`() {
        val ledger = ChangeLedger("t")
        ledger.record(exec("workspace.write", "path" to "a.txt", "content" to "x"), 1)
        ledger.record(exec("workspace.trash", "paths" to listOf("./a.txt", "b.txt")), 2)
        assertEquals(setOf("a.txt", "b.txt"), ledger.removed())
        assertEquals(listOf("a.txt", "b.txt"), ChangeLedger.trashedPaths(JsonObject(mapOf("paths" to JsonArray(listOf(JsonPrimitive("a.txt"), JsonPrimitive("/b.txt")))))))
        assertEquals(emptyList(), ChangeLedger.trashedPaths(JsonObject(mapOf("path" to JsonPrimitive("a.txt")))), "the tool takes no \"path\"")
    }

    // --- P10-3: the saved program must be the code that ran cleanly ---

    @Test
    fun `an inline run that worked is no proof of a saved program that failed, and the follow-up says to save and run the file`() = runBlocking {
        // Bench p10, run 2, step by step.
        val ledger = ChangeLedger("Convert temperatures")
        ledger.record(exec("workspace.write", "path" to "convert_temps.js", "content" to "const fs = require('fs')"), 1)
        ledger.record(exec("scripts.run_js", "file" to "convert_temps.js", ok = false), 2)
        ledger.record(exec("scripts.run_js", "code" to "print(1)", ok = false), 3)
        ledger.record(exec("scripts.run_js", "code" to "print(2)"), 4)
        ledger.record(exec("workspace.write", "path" to "celsius.txt", "content" to "0"), 5)
        assertTrue(ledger.ranAfterLastChange(), "code did run cleanly after the last code change")
        assertEquals("convert_temps.js", ledger.unprovenProgram())
        assertEquals("files: convert_temps.js, celsius.txt; ran code 3 times (last run OK); convert_temps.js did not run cleanly", ledger.summary())
        val line = ledger.runLine()!!
        assertTrue("the last run (scripts.run_js, inline code) ended with exit code 0" in line && line.endsWith("; convert_temps.js did not run cleanly"), line)

        val coding = task("Convert temperatures", instructions = "Write convert_temps.js that converts temps.txt to celsius.txt and run it.")
        val present: suspend (String) -> FileState = { FileState.PRESENT }
        val problems = ProofCheck.missing(coding, "Saved convert_temps.js and celsius.txt.", ledger, canRunCode = true, probe = present)
        assertEquals(listOf(ProofCheck.notRunAsFile("convert_temps.js")), problems)
        val followUp = ProofCheck.followUp(problems)
        assertTrue("Save the code that worked as convert_temps.js and run the file." in followUp && ProofCheck.RUN_WHERE in followUp, followUp)
        println("P10-3 follow-up problem line: ${TokenEstimator.tokens(problems.single())} tokens, only when it fires")
        assertEquals(emptyList(), ProofCheck.missing(coding, "Done.", ledger, canRunCode = false, probe = present), "no follow-up an agent cannot act on")

        // The worker saves the code that worked and runs the file: proven, and the Done line names the file.
        ledger.record(exec("workspace.write", "path" to "convert_temps.js", "content" to "print(2)"), 6)
        ledger.record(exec("scripts.run_js", "file" to "convert_temps.js"), 7)
        assertNull(ledger.unprovenProgram())
        assertEquals(emptyList(), ProofCheck.missing(coding, "Saved convert_temps.js.", ledger, canRunCode = true, probe = present))
        assertTrue(ledger.summary().endsWith("ran code 4 times (last run OK); convert_temps.js ran cleanly with scripts.run_js"), ledger.summary())
        assertTrue("(scripts.run_js, file convert_temps.js) ended with exit code 0" in ledger.runLine()!!, ledger.runLine())

        // The file changes after its clean run and only inline code runs after that: not proven again.
        ledger.record(exec("workspace.replace_text", "path" to "convert_temps.js", "find" to "2", "replace" to "3"), 8)
        ledger.record(exec("scripts.run_js", "code" to "print(3)"), 9)
        assertEquals("convert_temps.js", ledger.unprovenProgram())
    }

    @Test
    fun `no saved program needs no file run, and a Termux run of the project proves its files`() = runBlocking {
        // Bench p10, run 1: the script ran inline and no program was saved: nothing to ask.
        val inlineOnly = ChangeLedger("Savings")
        inlineOnly.record(exec("scripts.run_js", "code" to "print(449.88)"), 1)
        inlineOnly.record(exec("workspace.write", "path" to "savings.txt", "content" to "449.88"), 2)
        assertNull(inlineOnly.unprovenProgram())
        assertEquals("files: savings.txt; ran code 1 time (last run OK)", inlineOnly.summary())

        val termux = ChangeLedger("Python")
        termux.record(exec("workspace.write", "path" to "main.py", "content" to "import utils"), 1)
        termux.record(exec("workspace.write", "path" to "utils.py", "content" to "x = 1"), 2)
        termux.record(exec("termux.run", "command" to "python3 main.py", data = JsonObject(mapOf("exitCode" to JsonPrimitive(0)))), 3)
        assertNull(termux.unprovenProgram(), "running main.py runs the project")
        assertTrue(termux.summary().endsWith("main.py ran cleanly with termux.run"), termux.summary())
        val tests = ChangeLedger("Tests")
        tests.record(exec("workspace.write", "path" to "app.js", "content" to "x"), 1)
        tests.record(exec("termux.run", "command" to "npm test", data = JsonObject(mapOf("exitCode" to JsonPrimitive(0)))), 2)
        assertNull(tests.unprovenProgram(), "a project command that names no code file runs the project")
    }

    @Test
    fun `the final answer's brief says how the saved programs ran, only when the team saved one`() {
        val coder = task("Primes", status = TaskStatus.COMPLETED, result = "Saved primes.js.")
        val ledger = ChangeLedger("Primes")
        ledger.record(exec("workspace.write", "path" to "primes.js", "content" to "print(2)"), 1)
        ledger.record(exec("scripts.run_js", "file" to "primes.js"), 2)
        val programs = WrittenFiles.programs(listOf(coder), { if (it == coder.id) ledger else null })
        assertEquals("primes.js ran cleanly with scripts.run_js", programs)
        val objective = TaskSamples.objective("List the primes below 50 with a program")
        val synthesis = task("Final").copy(kind = TaskKind.SYNTHESIS, instructions = "Combine.")
        val sources = listOf(SourceResult(coder, "Coder"))
        val with = BriefWriter().synthesis(SynthesisBrief(objective, synthesis, sources, emptyList(), programs = programs))
        val line = "${BriefWriter.PROGRAMS_LINE} primes.js ran cleanly with scripts.run_js. ${BriefWriter.PROGRAMS_RULE}"
        assertTrue(line in with, with)
        val without = BriefWriter().synthesis(SynthesisBrief(objective, synthesis, sources, emptyList()))
        assertFalse(BriefWriter.PROGRAMS_LINE in without || BriefWriter.PROGRAMS_RULE in without, without)
        assertNull(WrittenFiles.programs(listOf(coder), { null }))
        println("P10-3 synthesis programs line: ${TokenEstimator.tokens(line)} tokens (rule alone ${TokenEstimator.tokens(BriefWriter.PROGRAMS_RULE)}), only when the team saved a program")
    }

    // --- P10-4: a cut document says that its middle is left out, and which headings were in it ---

    @Test
    fun `a cut plan names the headings left out, so its tail is not read as the end of day 1`() = runBlocking {
        val plan = "# Mountain trip\n## Day 1\n" + (8..21).joinToString("\n") { "- $it:00 Day 1 activity number $it with a walk" } +
            "\n## Day 2\n" + (7..20).joinToString("\n") { "- $it:00 Day 2 activity number $it with a walk" } + "\n- 20:00 End of trip"
        val cut = HeadTail.cutFile(plan, 600, 0.6)
        assertTrue(cut.length <= 600, "${cut.length}")
        assertTrue(cut.startsWith("# Mountain trip\n## Day 1") && cut.endsWith("End of trip"), cut)
        assertTrue("\n… [middle of file left out: " in cut && "headings in it: Day 2] …\n" in cut, cut)
        assertFalse("characters cut from the middle" in cut, "command output keeps its own marker; a file gets the file marker")
        assertTrue(HeadTail.fileMarker("x".repeat(99_999) + "\n# " + "h".repeat(500)).length <= HeadTail.FILE_MARKER_MAX)

        ops.put("plan.md", plan)
        val excerpt = WrittenFiles.excerpts(ops.workspace, listOf("plan.md"), WrittenFiles.ON_PHONE_CHARS)!!
        assertTrue("middle of file left out" in excerpt && "Day 2" in excerpt.substringAfter("middle of file left out").substringBefore("] …"), excerpt)
        assertTrue("headings in it" in ReviewEvidence.excerpt(plan, 600))
        assertEquals("short", HeadTail.cutFile("short", 600, 0.6))
        val old = HeadTail.cut(plan, 600, 0.6)
        val marker = cut.substringAfter(cut.substringBefore("\n…")).substringBefore("\n- ")
        println("P10-4 marker: old ${TokenEstimator.tokens(HeadTail.marker(1255))} tokens, new ${TokenEstimator.tokens(marker)} tokens (with one heading); old cut ${old.length} chars")
    }

    // --- P10-5: a done task that changed nothing says so ---

    @Test
    fun `a done task that changed nothing says no files changed in the app's block`() {
        val wrote = task("Create report.txt", status = TaskStatus.COMPLETED, result = "Saved report.txt.")
        val read = task("Calculate total and create report.txt", status = TaskStatus.COMPLETED, result = "Total 4540.")
        val written = ChangeLedger("a").also { it.record(exec("workspace.write", "path" to "report.txt", "content" to "4540"), 1) }
        val nothing = ChangeLedger("b")
        val block = DoneBlock.render(listOf(wrote, read), { if (it.id == wrote.id) written else nothing }, emptyMap())
        assertTrue(block.endsWith("- \"Calculate total and create report.txt\": ${DoneBlock.NOTHING_CHANGED}"), block)
        assertEquals("", DoneBlock.render(listOf(read), { nothing }, emptyMap()), "a block only of \"no files changed\" tells nothing")
        assertTrue(DoneBlock.render(listOf(wrote, read), { if (it.id == wrote.id) written else null }, emptyMap()).endsWith("- \"Calculate total and create report.txt\""), "no record (after a restart): no claim")
    }
}
