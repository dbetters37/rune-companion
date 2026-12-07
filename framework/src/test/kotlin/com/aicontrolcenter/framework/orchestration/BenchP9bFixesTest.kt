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
import com.aicontrolcenter.framework.operator.OperatorFixture
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.planJson
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.task
import com.aicontrolcenter.framework.tools.ToolCallEnd
import com.aicontrolcenter.framework.tools.ToolExecution
import com.aicontrolcenter.testkit.ScriptStep
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The three problems the preview9 bench re-run left (p9b): the final answer's placeholder bullets (P9b-1), the work brief's
 * false "The workspace is empty." (P9b-2), and no app block for work that only made folders and moved files (P9b-3).
 */
class BenchP9bFixesTest {

    private lateinit var ops: OperatorFixture

    private suspend fun team(test: kotlinx.coroutines.test.TestScope): TeamFixture {
        ops = OperatorFixture(io = kotlin.coroutines.EmptyCoroutineContext)
        // The Director reads the same workspace the agents write to, as in the app.
        val team = TeamFixture(test, ops.workspace) { this }.setUp()
        ops.tools.values.forEach(team.world.toolRegistry::register)
        team.world.settings.update { it.copy(operatorEnabled = true) }
        val filer = team.agent("Filer", AgentKind.SPECIALIST, setOf("writing", "file-management"), "Saves documents as files.")
        team.world.agents.upsert(filer.copy(toolIds = filer.toolIds + listOf("workspace.write", "workspace.list", "workspace.read").map(::ToolId)))
        return team
    }

    private fun write(path: String, content: String) =
        ScriptStep.Calls(listOf(ToolCallRequest("w_$path", "workspace_write", JsonObject(mapOf("path" to JsonPrimitive(path), "content" to JsonPrimitive(content))))))

    // --- P9b-1: the final answer gets the files' text ---

    @Test
    fun `the final result's brief holds short excerpts of the files the team wrote and forbids placeholders`() = runTest {
        val team = team(this)
        ops.put("notes-dump.txt", "ok so random thoughts: call the dentist, renew passport, the cat is cute")
        team.script.plan = { _, _ ->
            ScriptStep.Reply(planJson(listOf(task("t", "Write the to-dos from notes-dump.txt to todo.txt", listOf("writing"), assignee = "Filer"))))
        }
        team.script.work = { s ->
            if (team.script.afterTools(s)) ScriptStep.Reply("Done. Created todo.txt with 2 actionable items.")
            else write("todo.txt", "- Call the dentist\n- Renew the passport")
        }
        val objective = team.start("Turn notes-dump.txt into a to-do list in todo.txt and show it to me")
        team.settle()
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
        val brief = team.script.seenBy(OrchestrationProtocol.SYNTHESIS).single().brief
        assertTrue(BriefWriter.H_WRITTEN_FILES in brief, brief)
        val files = brief.substringAfter(BriefWriter.H_WRITTEN_FILES)
        assertTrue("--- todo.txt (" in files && "Call the dentist" in files && "Renew the passport" in files, brief)
        assertFalse("random thoughts" in brief, "a file the team only read is not shown: $brief")
        assertTrue(BriefWriter.NO_PLACEHOLDERS_RULE in brief, brief)
        val section = BriefWriter.H_WRITTEN_FILES + files.substringBefore("\n\n## ")
        println("Synthesis files section for one 39-byte file, estimated tokens: ${com.aicontrolcenter.framework.llm.TokenEstimator.tokens(section)}")
    }

    @Test
    fun `with no file written the final result's brief has no files section, only the rule`() = runTest {
        val team = team(this)
        team.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("t", "Say hello", listOf("writing"), assignee = "Filer")))) }
        team.script.work = { ScriptStep.Reply("Hello.") }
        team.start("Say hello")
        team.settle()
        val brief = team.script.seenBy(OrchestrationProtocol.SYNTHESIS).single().brief
        assertFalse(BriefWriter.H_WRITTEN_FILES in brief, brief)
        assertTrue(BriefWriter.NO_PLACEHOLDERS_RULE in brief, brief)
    }

    @Test
    fun `excerpts keep each file's head and tail within a small budget, documents first, smaller on the phone`() = runBlocking {
        val f = OperatorFixture()
        val long = (1..200).joinToString("\n") { "line $it of the plan" }
        f.put("plan.md", long)
        f.put("todo.txt", "- a\n- b")
        f.put("count.js", "console.log(1)")
        val ledger = ChangeLedger("t")
        ledger.record(exec(f, "workspace.write", "path" to "count.js"), 1)
        ledger.record(exec(f, "workspace.write", "path" to "plan.md"), 2)
        ledger.record(exec(f, "workspace.write", "path" to "todo.txt"), 3)
        ledger.record(exec(f, "folders.write", "folder" to "Notes", "path" to "shared.txt"), 4)
        val task = work("t")
        val paths = WrittenFiles.paths(listOf(task), { if (it == task.id) ledger else null })
        assertEquals(listOf("plan.md", "todo.txt", "count.js"), paths, "documents first, code last, no shared-folder file")

        val off = WrittenFiles.excerpts(f.workspace, paths, WrittenFiles.OFF_PHONE_CHARS)!!
        assertTrue("line 1 of the plan" in off && "line 200 of the plan" in off && "middle of file left out" in off, off)
        assertTrue("--- todo.txt (7 bytes) ---\n- a\n- b" in off && "console.log(1)" in off, off)
        val plan = off.substringAfter("--- plan.md").substringBefore("--- todo.txt")
        // Bench p11 (P11-5): the share the two small files do not use goes to plan.md, within the budget.
        assertTrue(plan.length > WrittenFiles.FILE_CHARS && plan.length <= WrittenFiles.OFF_PHONE_CHARS, "plan.md takes what the small files leave: ${plan.length}")
        assertTrue(off.length <= WrittenFiles.OFF_PHONE_CHARS, "${off.length}")

        val on = WrittenFiles.excerpts(f.workspace, paths, WrittenFiles.ON_PHONE_CHARS)!!
        assertTrue(on.length <= WrittenFiles.ON_PHONE_CHARS && on.length < off.length, "${on.length} vs ${off.length}")
        assertTrue("middle of file left out" in on, on)

        for ((name, text) in listOf("off the phone" to off, "on the phone" to on)) {
            val framed = BriefWriter.H_WRITTEN_FILES + "\n" + DataBlock.frame(text, BriefWriter.WRITTEN_FILES_LABEL)
            println("Synthesis files section, three files filling the budget $name, estimated tokens: ${com.aicontrolcenter.framework.llm.TokenEstimator.tokens(framed)}")
        }
        assertNull(WrittenFiles.excerpts(f.workspace, listOf("gone.txt"), WrittenFiles.OFF_PHONE_CHARS), "a file that is gone is left out")
        assertNull(WrittenFiles.excerpts(null, paths, WrittenFiles.OFF_PHONE_CHARS))
    }

    // --- P9b-2: no false "empty" ---

    @Test
    fun `a task that names its files is not told the workspace is empty`() = runTest {
        val team = team(this)
        ops.put("notes-dump.txt", "call the dentist")
        team.script.plan = { _, _ ->
            ScriptStep.Reply(planJson(listOf(task("t", "Read notes-dump.txt and write the to-dos to todo.txt", listOf("writing"), assignee = "Filer"))))
        }
        team.script.work = { ScriptStep.Reply("Nothing to do.") }
        team.start("Turn notes-dump.txt into a to-do list")
        team.settle()
        val named = team.script.seenBy(OrchestrationProtocol.TASK).first().brief
        assertFalse("The workspace is empty." in named, named)
        assertFalse(PlanTexts.H_FILES + "\n" in named, "the listing was skipped and nothing else was written: no section: $named")
    }

    @Test
    fun `a listing that ran and found nothing still says the workspace is empty`() = runTest {
        val empty = team(this)
        empty.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("t", "Tidy the workspace files", listOf("writing"), assignee = "Filer")))) }
        empty.script.work = { ScriptStep.Reply("It is tidy.") }
        empty.start("Tidy the workspace files")
        empty.settle()
        val listed = empty.script.seenBy(OrchestrationProtocol.TASK).first().brief
        assertTrue("- The workspace is empty." in listed, "the listing ran and found nothing: $listed")
    }

    // --- P9b-3: folders made and files moved are facts too ---

    @Test
    fun `folders made and the owner's files moved go into the app's block`() {
        val f = OperatorFixture()
        val ledger = ChangeLedger("Sort the notes")
        listOf("notes/meetings", "notes/recipes", "notes/meetings").forEachIndexed { i, p -> ledger.record(exec(f, "workspace.make_folder", "path" to p), i.toLong()) }
        ledger.record(exec(f, "workspace.move", "from" to "notes/a.txt", "to" to "notes/meetings/a.txt"), 5)
        ledger.record(exec(f, "workspace.move", "from" to "notes/b.txt", "to" to "notes/recipes/b.txt"), 6)
        ledger.record(exec(f, "workspace.move", "from" to "notes/c.txt", "to" to "notes/x/c.txt", ok = false), 7)
        assertEquals("made 2 folders, moved 2 files", ledger.summary())
        assertEquals(emptyList(), ledger.changedFiles())
        // A file the task wrote and then moved is under "files", not counted again as a move.
        ledger.record(exec(f, "workspace.write", "path" to "notes/index.md"), 8)
        ledger.record(exec(f, "workspace.move", "from" to "notes/index.md", "to" to "notes/meetings/index.md"), 9)
        ledger.record(exec(f, "workspace.make_folder", "path" to "notes/x", ok = false), 10)
        assertEquals("files: notes/meetings/index.md; made 2 folders, moved 2 files", ledger.summary())

        val one = ChangeLedger("One")
        one.record(exec(f, "workspace.make_folder", "path" to "a"), 1)
        one.record(exec(f, "workspace.move", "from" to "b.txt", "to" to "a/b.txt"), 2)
        assertEquals("made 1 folder, moved 1 file", one.summary())

        val sorted = work("Sort the notes", TaskStatus.COMPLETED)
        val block = DoneBlock.render(listOf(sorted), { ledger }, emptyMap())
        assertTrue(block.startsWith(DoneBlock.HEADER + "\nDone:\n- \"Sort the notes\": files: notes/meetings/index.md; made 2 folders, moved 2 files"), block)
        val onlyMoves = ChangeLedger("Sort")
        onlyMoves.record(exec(f, "workspace.move", "from" to "a.txt", "to" to "b/a.txt"), 1)
        assertEquals(DoneBlock.HEADER + "\nDone:\n- \"Sort\": moved 1 file", DoneBlock.render(listOf(work("Sort", TaskStatus.COMPLETED)), { onlyMoves }, emptyMap()))
    }

    // --- counting people ---

    @Test
    fun `the plan rule says who is counted`() {
        assertTrue("\"4 friends\" stays \"4 friends\"" in PlanTexts.OWNER_FACTS_RULE)
        assertTrue("the owner + 4 friends = 5 people" in PlanTexts.OWNER_FACTS_RULE)
    }

    private fun exec(f: OperatorFixture, tool: String, vararg args: Pair<String, String>, ok: Boolean = true) =
        ToolExecution(
            ToolCallRequest("c", tool.replace('.', '_'), JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v) })),
            f.tools.getValue(tool).spec, ToolOutcome(ok, if (ok) "Done." else "Error: no such file", null), if (ok) ToolCallEnd.OK else ToolCallEnd.FAILED, 1,
        )

    private fun work(title: String, status: TaskStatus = TaskStatus.RUNNING) =
        TaskRecord(
            id = TaskId("tsk_" + title.hashCode().toUInt()), rootId = TaskId("obj"), parentId = TaskId("obj"), kind = TaskKind.WORK, title = title,
            instructions = "Do: $title", requestedBy = TaskRequester.Owner, status = status, result = if (status == TaskStatus.COMPLETED) "Done." else null,
            createdAt = 1, updatedAt = 1,
        )
}
