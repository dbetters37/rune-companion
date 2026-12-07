package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.agents.AgentKind
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.tasks.TaskKind
import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskRequester
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.core.tools.ToolOutcome
import com.aicontrolcenter.framework.agents.AgentTemplates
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
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Objectives that finish honestly", the parts with no model: the change ledger, the proof check's reading of names and
 * claims, the app's Done / Not done block, which tasks get a recovery, the tool-aware selection and the plan texts.
 */
class HonestFinishUnitTest {
    private val ops = OperatorFixture()

    private fun exec(tool: String, vararg args: Pair<String, Any>, ok: Boolean = true, data: JsonObject? = null, end: ToolCallEnd = if (ok) ToolCallEnd.OK else ToolCallEnd.FAILED) =
        ToolExecution(
            ToolCallRequest("c", tool.replace('.', '_'), JsonObject(args.associate { (k, v) -> k to if (v is List<*>) JsonArray(v.map { JsonPrimitive(it as String) }) else JsonPrimitive(v as String) })),
            ops.tools.getValue(tool).spec, ToolOutcome(ok, if (ok) "Done." else "Error: no such file\nmore", data), end, 1,
        )

    private fun task(title: String, criteria: List<String> = emptyList(), status: TaskStatus = TaskStatus.RUNNING, error: String? = null, result: String? = null, instructions: String = "Do: $title") =
        TaskRecord(
            id = TaskId("tsk_" + title.hashCode().toUInt()), rootId = TaskId("obj"), parentId = TaskId("obj"), kind = TaskKind.WORK, title = title,
            instructions = instructions, completionCriteria = criteria, requestedBy = TaskRequester.Owner, status = status, error = error, result = result,
            createdAt = 1, updatedAt = 1,
        )

    // --- the change ledger ---

    @Test
    fun `the ledger records writes, edits, moves, trashes and runs from the tool calls, and nothing a refused call did`() {
        val ledger = ChangeLedger("t")
        ledger.record(exec("workspace.write", "path" to "./notes.md", "content" to "x"), 1)
        ledger.record(exec("workspace.write", "path" to "draft.md", "content" to "x"), 2)
        ledger.record(exec("workspace.move", "from" to "draft.md", "to" to "final.md"), 3)
        ledger.record(exec("workspace.write", "path" to "old.txt", "content" to "x"), 4)
        ledger.record(exec("workspace.trash", "paths" to listOf("old.txt")), 5)
        ledger.record(exec("workspace.write", "path" to "denied.md", "content" to "x", ok = false, end = ToolCallEnd.DENIED), 6)
        ledger.record(exec("workspace.list"), 7)
        assertEquals(listOf("notes.md", "final.md"), ledger.changedFiles())
        assertEquals(setOf("draft.md", "old.txt"), ledger.removed())
        assertTrue(ledger.wrote("notes.md") && !ledger.wrote("denied.md"))
        assertEquals(5, ledger.entries.size, "the listing and the refused call are not recorded")
        assertEquals("files: notes.md, final.md", ledger.summary())
    }

    @Test
    fun `a code run counts only when it worked and came after the last change to a code file`() {
        val ledger = ChangeLedger("t")
        assertFalse(ledger.ranAfterLastChange())
        ledger.record(exec("workspace.write", "path" to "count.js", "content" to "1"), 1)
        ledger.record(exec("scripts.run_js", "code" to "1"), 2)
        assertTrue(ledger.ranAfterLastChange())
        ledger.record(exec("workspace.replace_text", "path" to "count.js", "find" to "1", "replace" to "2"), 3)
        assertFalse(ledger.ranAfterLastChange(), "changed after it ran")
        ledger.record(exec("termux.run", "command" to "python x.py", data = JsonObject(mapOf("exitCode" to JsonPrimitive(1)))), 4)
        assertFalse(ledger.ranAfterLastChange(), "an exit code other than 0 is not a clean run")
        assertEquals("exit code 1", ledger.runs.last().error)
        ledger.record(exec("termux.run", "command" to "python x.py", data = JsonObject(mapOf("exitCode" to JsonPrimitive(0)))), 5)
        assertTrue(ledger.ranAfterLastChange())
        // Bench p10: "python x.py" ran a file this task did not save, so the saved count.js has no clean run of its own.
        assertEquals("files: count.js; ran code 3 times (last run OK); count.js did not run cleanly", ledger.summary())
    }

    // --- the proof check ---

    @Test
    fun `the proof check reads file names from the criteria and from what the result says it saved, not from denials`() {
        assertEquals(setOf("notes/todo.md", "plan.txt"), ProofCheck.namedFiles("Save notes/todo.md and plan.txt; see https://x.org/a.html"))
        assertEquals(setOf("list.md"), ProofCheck.claimedFiles("I saved the list as list.md. I could not create other.md. I read input.csv."))
        assertTrue(WorkNeeds.files("Save the list") && WorkNeeds.files("Put it in a.md") && !WorkNeeds.files("Compare the apps"))
        assertTrue(WorkNeeds.code("Write a Python script that counts words") && WorkNeeds.code("Fix count.py") && !WorkNeeds.code("Write a poem"))
    }

    @Test
    fun `a named or claimed file that is missing or empty is a problem, one this task trashed is not`() = runBlocking {
        val ledger = ChangeLedger("t")
        ledger.record(exec("workspace.trash", "paths" to listOf("gone.md")), 1)
        val states = mapOf("here.md" to FileState.PRESENT, "empty.md" to FileState.EMPTY)
        val t = task("Files", criteria = listOf("here.md, empty.md and absent.md exist", "gone.md is removed"))
        val problems = ProofCheck.missing(t, "Saved here.md.", ledger, canRunCode = false) { states[it] ?: FileState.MISSING }
        assertEquals(listOf("\"empty.md\" is empty.", "\"absent.md\" does not exist."), problems)
        // When the app cannot look, a claimed file must be in the task's own record.
        val blind = ProofCheck.missing(task("Blind"), "I saved report.md.", ledger, canRunCode = false) { FileState.UNKNOWN }
        assertEquals(listOf("\"report.md\" was not saved by this task."), blind)
    }

    @Test
    fun `a call refused before it ran is no code run, and the Done line counts only the runs`() {
        // Bench p9, run 1: "ran code 3 times" when a call with both "code" and "file" was refused and the code ran twice.
        val ledger = ChangeLedger("t")
        ledger.record(exec("scripts.run_js", "code" to "1", "file" to "a.js", ok = false, end = ToolCallEnd.REJECTED), 1)
        ledger.record(exec("scripts.run_js", "file" to "a.js", ok = false), 2)
        ledger.record(exec("scripts.run_js", "file" to "a.js"), 3)
        assertEquals("ran code 2 times (last run OK)", ledger.summary())
    }

    @Test
    fun `a result that says files or folders were changed needs a task that changed some`() = runBlocking {
        // Bench p9, run 7: after the stuck guard the hand-in claimed 4 new folders and merged files; every change had failed.
        val claim = "## Result\n**Notes folder organized into 4 categories:**\n- `tasks.txt` - Pick up dry cleaning\n**Changes made:**\n" +
            "- Merged duplicate pancake recipe files (untitled1.txt + untitled1 copy.txt → recipes.txt)\n- Created 4 logical category folders"
        assertTrue(ProofCheck.claimsChanges(claim))
        assertTrue(ProofCheck.claimsChanges("Moved the old files to archive/."))
        assertFalse(ProofCheck.claimsChanges("A summary of the files: 3 notes about recipes."))
        assertFalse(ProofCheck.claimsChanges("I could not create the folders: no tool can make them."))
        assertFalse(ProofCheck.claimsChanges("Here is a plan for organizing the files into folders."))

        val t = task("Sort out the notes folder")
        val present: suspend (String) -> FileState = { FileState.PRESENT }
        val ledger = ChangeLedger("t")
        ledger.record(exec("folders.make_folder", "folder" to "notes", "path" to "Recipes", ok = false), 1)
        assertEquals(listOf(ProofCheck.CHANGED_NOTHING), ProofCheck.missing(t, claim, ledger, canRunCode = false, probe = present))
        assertEquals(emptyList(), ProofCheck.missing(t, claim, ledger, canRunCode = false, probe = present, othersChanged = true), "another task may have done it")
        assertEquals(emptyList(), ProofCheck.missing(t, "Read the 5 notes; nothing needed changing.", ledger, canRunCode = false, probe = present))
        ledger.record(exec("workspace.make_folder", "path" to "Recipes"), 2)
        assertEquals(emptyList(), ProofCheck.missing(t, "Created 1 category folder.", ledger, canRunCode = false, probe = present))
        assertEquals(emptyList(), ledger.changedFiles(), "a folder is no file")
    }

    @Test
    fun `code work by an agent that can run code must have run cleanly after its last change`() = runBlocking {
        val code = task("Write a script that counts words", instructions = "Write count.js and run it.")
        val ledger = ChangeLedger("t")
        val present: suspend (String) -> FileState = { FileState.PRESENT }
        assertEquals(listOf("No code was run."), ProofCheck.missing(code, "Done.", ledger, canRunCode = true, probe = present))
        assertEquals(emptyList(), ProofCheck.missing(code, "Done.", ledger, canRunCode = false, probe = present), "no follow-up an agent cannot act on")
        ledger.record(exec("workspace.write", "path" to "count.js", "content" to "1"), 1)
        ledger.record(exec("scripts.run_js", "code" to "1"), 2)
        ledger.record(exec("workspace.write", "path" to "count.js", "content" to "2"), 3)
        assertEquals(listOf("\"count.js\" changed after the code last ran; run it again."), ProofCheck.missing(code, "Done.", ledger, true, probe = present))
        ledger.record(exec("scripts.run_js", "code" to "1"), 4)
        // Bench p10, run 2: inline code that worked is no proof of the saved count.js.
        assertEquals(listOf(ProofCheck.notRunAsFile("count.js")), ProofCheck.missing(code, "Done.", ledger, true, probe = present))
        ledger.record(exec("scripts.run_js", "file" to "count.js"), 5)
        assertEquals(emptyList(), ProofCheck.missing(code, "Done.", ledger, true, probe = present))
        assertEquals("its code was not run: this agent cannot run code.", ProofCheck.unrunCode(ledger, canRunCode = false))
    }

    @Test
    fun `file and code work are read from what the task asks, not from a word used in another sense`() {
        // Review of 7 December 2026: each of these named no file or code work, yet the selection kept only file or code agents.
        assertFalse(WorkNeeds.code("Write a video script about our product launch"))
        assertFalse(WorkNeeds.code("Plan a 4-week training program for a 10k run"))
        assertFalse(WorkNeeds.files("Find which plan saves the most money"))
        assertFalse(WorkNeeds.files("Explain the changes in Node.js 22"))
        assertFalse(WorkNeeds.files("Summarise section 2.c of the contract"))
        assertTrue(WorkNeeds.files("Save the report as summary.md") && WorkNeeds.files("Save it to my notes") && WorkNeeds.files("Tidy the workspace"))
        assertTrue(WorkNeeds.code("Write a Python script that counts words") && WorkNeeds.code("Run a script to resize the photos"))
        assertTrue(WorkNeeds.code("Debug the scraper") && WorkNeeds.code("Write a program that computes prime numbers"))
        assertEquals(emptySet(), ProofCheck.namedFiles("Explain what Node.js and Vue.js add over section 2.c"))
    }

    @Test
    fun `only files the criteria ask to exist are required, a bare name is found where it was written, and a move is no code change`() = runBlocking {
        val ledger = ChangeLedger("t")
        ledger.record(exec("workspace.write", "path" to "reports/Summary.md", "content" to "x"), 1)
        ledger.record(exec("workspace.move", "from" to "scratch.py", "to" to "old/scratch.py"), 2)
        val looked = mutableListOf<String>()
        val t = task("Summarise", criteria = listOf("Uses the numbers from input.csv. summary.md is saved"))
        val problems = ProofCheck.missing(t, "Done.", ledger, canRunCode = false) { looked += it; FileState.PRESENT }
        assertEquals(emptyList(), problems)
        assertEquals(listOf("reports/Summary.md"), looked, "the input file is not required; the bare name is looked up where it was written")
        assertEquals("old/scratch.py", ledger.writtenAs("scratch.py"))
        assertNull(ledger.lastCodeChange(), "moving a code file is not code work")
        val tidy = task("Tidy the folders", instructions = "Move old files into old/.")
        assertEquals(emptyList(), ProofCheck.missing(tidy, "Done.", ledger, canRunCode = true) { FileState.PRESENT }, "moving scratch.py asks for no run")
    }

    @Test
    fun `a shell run is no proof that code ran, and the follow-up says where code runs`() {
        val ledger = ChangeLedger("t")
        ledger.record(exec("workspace.write", "path" to "count.py", "content" to "1"), 1)
        ledger.record(exec("scripts.run_shell", "command" to "python3 count.py"), 2)
        assertFalse(ledger.ranAfterLastChange(), "scripts.run_shell runs with the app's own access; it is not a code run")
        assertTrue(ProofCheck.RUN_WHERE in ProofCheck.followUp(listOf("No code was run.")))
        assertFalse(ProofCheck.RUN_WHERE in ProofCheck.followUp(listOf("\"a.md\" does not exist.")))
    }

    @Test
    fun `the follow-up says what is missing once, and a result used unverified says so where the app can read it back`() {
        val brief = ProofCheck.followUp(listOf("\"a.md\" does not exist."))
        assertEquals(OrchestrationProtocol.TASK, OrchestrationProtocol.markerIn(brief))
        assertTrue("- \"a.md\" does not exist." in brief && "Do it now with your tools" in brief, brief)
        val marked = ProofCheck.marked("Saved a.md.", listOf("\"a.md\" does not exist."))
        assertEquals("Saved a.md.\n\n[${ProofCheck.NOT_VERIFIED} \"a.md\" does not exist.]", marked)
        assertEquals("\"a.md\" does not exist.", ProofCheck.notVerified(task("x", result = marked, status = TaskStatus.COMPLETED)))
        assertNull(ProofCheck.notVerified(task("x", result = "Fine.", status = TaskStatus.COMPLETED)))
    }

    // --- the Done / Not done block ---

    @Test
    fun `the app's block lists what was done with its facts and what was not with why, and is empty when all went well`() {
        val ledger = ChangeLedger("Save")
        ledger.record(exec("workspace.write", "path" to "list.md", "content" to "x"), 1)
        val saved = task("Save the list", status = TaskStatus.COMPLETED, result = "Saved.")
        val unverified = task("Write the plan", status = TaskStatus.COMPLETED, result = ProofCheck.marked("Wrote plan.md.", listOf("\"plan.md\" does not exist.")))
        val failed = task("Find apps", status = TaskStatus.FAILED, error = "Researcher returned an empty answer.")
        val again = task("Find apps another way", status = TaskStatus.COMPLETED, result = "Found.")
        val block = DoneBlock.render(listOf(saved, unverified, failed, again), { if (it.id == saved.id) ledger else null }, mapOf(failed.id.value to listOf(again)))
        assertEquals(
            listOf(
                DoneBlock.HEADER,
                "Done:",
                "- \"Save the list\": files: list.md",
                "- \"Write the plan\". Not verified: \"plan.md\" does not exist.",
                "- \"Find apps another way\"",
                "Not done:",
                "- \"Find apps\" failed: Researcher returned an empty answer; replaced by \"Find apps another way\".",
            ),
            block.lines(),
        )
        assertEquals("", DoneBlock.render(listOf(task("a", status = TaskStatus.COMPLETED, result = "ok")), { null }, emptyMap()))
    }

    // --- recovery ---

    @Test
    fun `only a task that failed at the work itself is done another way`() {
        assertTrue(PlanningStep.recoverable(task("a", status = TaskStatus.FAILED, error = "Researcher returned an empty answer.")))
        assertTrue(PlanningStep.recoverable(task("a", status = TaskStatus.FAILED, error = "The answer was cut off.")))
        for (error in listOf(
            "The Director decided not to use it: wrong.", "Writer could not work: refused.", "An error inside the app stopped this task (X).",
            "No agent could take this task: none.", "The run was stopped.",
        )) assertFalse(PlanningStep.recoverable(task("a", status = TaskStatus.FAILED, error = error)), error)
        assertFalse(PlanningStep.recoverable(task("a", status = TaskStatus.TIMED_OUT, error = "The task ran out of time.")))
        assertFalse(PlanningStep.recoverable(task("a", status = TaskStatus.CANCELLED, error = "Cancelled by the owner.")))
        assertEquals(TaskId("t1"), PlanningStep.replaced(PlanningStep.replacementId(TaskId("t1"), 2)))
        assertNull(PlanningStep.replaced(TaskId("t1")))
    }

    @Test
    fun `a recovery answer may plan no task, a plan may not`() {
        val empty = """{"tasks": []}"""
        assertIs<PlanReading.Invalid>(PlanParser.read(empty, 10, true))
        val valid = assertIs<PlanReading.Valid>(PlanParser.read(empty, 10, true, maxPlanned = PlanTexts.MAX_REPLACEMENTS, allowEmpty = true))
        assertTrue(valid.plan.tasks.isEmpty())
    }

    // --- tool-aware selection and the plan texts ---

    private fun withTools(name: String, vararg tools: String) =
        TaskSamples.entry(name, skills = setOf("writing", "research")).let { it.copy(profile = it.profile.copy(toolIds = tools.map(::ToolId).toSet())) }

    @Test
    fun `file work goes only to an agent with file tools, code work only to one that runs code, and the plan's pick is overridden with a reason`() {
        val selector = AgentSelector()
        val writer = withTools("Writer")
        val filer = withTools("Filer", "workspace.write", "workspace.read")
        val coder = withTools("Coder", "workspace.write", "scripts.run_js")
        val shell = withTools("Sheller", "workspace.write", "scripts.run_shell")
        val team = listOf(TaskSamples.entry("Director", AgentKind.DIRECTOR, director = true), writer, filer, coder, shell)

        val file = assertIs<Selection.Chosen>(selector.forWork(TaskNeeds("Save the list as list.md", "Write it and save it.", named = "Writer"), team, emptyMap()))
        assertEquals("Filer", file.agent.name, "the only one that can read and save files")
        assertTrue(file.overrode!!.startsWith("The plan named Writer for \"Save the list as list.md\""), file.overrode)
        assertTrue(file.why.endsWith("it can read and save files"), file.why)

        val code = assertIs<Selection.Chosen>(selector.forWork(TaskNeeds("Write a script that counts words", "Write count.py, run it, save it."), team, emptyMap()))
        assertEquals("Coder", code.agent.name, "the app's own shell is not a place for agent code")

        val plain = assertIs<Selection.Chosen>(selector.forWork(TaskNeeds("Write a poem", "Four lines.", named = "Writer"), team, emptyMap()))
        assertEquals("Writer", plain.agent.name)
        assertNull(plain.overrode)

        // Nobody can save files: the work still goes to someone, as before.
        val nobody = assertIs<Selection.Chosen>(selector.forWork(TaskNeeds("Save the list", "Save it."), listOf(writer), emptyMap()))
        assertEquals("Writer", nobody.agent.name)

        assertEquals(listOf("save files", "run code"), AgentSelector.abilities(coder.profile), "it cannot read files")
        assertEquals(listOf("files"), AgentSelector.abilities(filer.profile))
        assertEquals(emptyList(), AgentSelector.abilities(shell.profile).filter { it == "run code" })
    }

    @Test
    fun `a write-only agent is not offered for work that reads files, and says it can only save them`() {
        // Bench p9, run 3: a Writer with only workspace_write and workspace_append was planned onto notes-dump.txt, could not
        // read it, and wrote it empty.
        val selector = AgentSelector()
        val saver = withTools("Writer", "workspace.write", "workspace.append")
        val reader = withTools("Operator", "workspace.list", "workspace.read", "workspace.write")
        val team = listOf(TaskSamples.entry("Director", AgentKind.DIRECTOR, director = true), saver, reader)
        val needs = TaskNeeds("Clean up notes-dump.txt", "Read notes-dump.txt and write the actionable items to todo.txt.", named = "Writer")
        val chosen = assertIs<Selection.Chosen>(selector.forWork(needs, team, emptyMap()))
        assertEquals("Operator", chosen.agent.name)
        assertTrue(chosen.overrode!!.endsWith("which cannot read and save files; another agent takes it."), chosen.overrode)
        assertEquals(listOf("save files"), AgentSelector.abilities(saver.profile))

        // With nobody who can read, a write-only agent still beats one that cannot save at all.
        val plain = withTools("Analyst")
        val fallback = assertIs<Selection.Chosen>(selector.forWork(needs.copy(named = null), listOf(plain, saver), emptyMap()))
        assertEquals("Writer", fallback.agent.name)

        // The starter Writer reads the files it works from.
        val writer = AgentTemplates.byId(AgentTemplates.WRITER)!!.draft
        assertTrue(writer.toolIds.containsAll(listOf("workspace.list", "workspace.read").map(::ToolId)), writer.toolIds.toString())
        assertEquals(listOf("files"), AgentSelector.abilities(TaskSamples.entry("W").profile.copy(toolIds = writer.toolIds)))
    }

    @Test
    fun `the code line says which code can run, from what is set up`() {
        assertEquals("Nobody on the team can run code.", PlanTexts.codeLine(js = false, termux = false))
        val js = PlanTexts.codeLine(js = true, termux = false)
        assertTrue(js.startsWith("Code runs only as JavaScript (scripts_run_js), not Python, Node or shell."), js)
        assertTrue("Termux" in PlanTexts.codeLine(js = true, termux = true) && "Python" in PlanTexts.codeLine(js = false, termux = true))
        assertTrue("\"4 friends\" stays \"4 friends\"" in PlanTexts.OWNER_FACTS_RULE)
    }
}
