package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.activity.ActivityRecorder
import com.aicontrolcenter.core.agents.AgentKind
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.operator.DocResult
import com.aicontrolcenter.core.operator.TermuxAvailability
import com.aicontrolcenter.core.tasks.TaskKind
import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskRequester
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.core.tools.Authorization
import com.aicontrolcenter.core.tools.ToolAuthorizer
import com.aicontrolcenter.core.tools.ToolContext
import com.aicontrolcenter.core.tools.ToolOutcome
import com.aicontrolcenter.framework.agents.AgentTemplates
import com.aicontrolcenter.framework.agents.ToolMenu
import com.aicontrolcenter.framework.llm.TokenEstimator
import com.aicontrolcenter.framework.operator.OperatorFixture
import com.aicontrolcenter.framework.operator.ScriptTools
import com.aicontrolcenter.framework.operator.WorkspaceWrite
import com.aicontrolcenter.framework.tools.DefaultToolRegistry
import com.aicontrolcenter.framework.tools.OwnerOnlyTools
import com.aicontrolcenter.framework.tools.ToolCallEnd
import com.aicontrolcenter.framework.tools.ToolExecution
import com.aicontrolcenter.framework.tools.ToolExecutor
import com.aicontrolcenter.core.operator.HeadTail
import com.aicontrolcenter.testkit.InMemoryActivityLog
import com.aicontrolcenter.testkit.ScriptStep
import com.aicontrolcenter.testkit.SequentialIdGenerator
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the preview12 bench found (p12-bench.md): the proof check demanded the owner's misnamed input file (P12-1, run 4),
 * a rewrite with the same text said "Replaced" each time (P12-2, run 1), "node x.js" stayed in the final answer (P12-3,
 * run 2), files a script wrote were not in the app's record (P12-4, run 2), an agent emptied the trash (P12-5, run 7), and
 * a lone large file was cut to two fifths of the final brief's budget (P11-5 remainder, runs 5 and 9).
 */
class BenchP12FixesTest {
    private val ops = OperatorFixture()

    private fun exec(tool: String, args: JsonObject, outcome: ToolOutcome) =
        ToolExecution(ToolCallRequest("c", tool.replace('.', '_'), args), ops.tools.getValue(tool).spec, outcome, if (outcome.ok) ToolCallEnd.OK else ToolCallEnd.FAILED, 1)

    private fun args(vararg a: Pair<String, Any>) =
        JsonObject(a.associate { (k, v) -> k to if (v is List<*>) JsonArray(v.map { JsonPrimitive(it as String) }) else JsonPrimitive(v as String) })

    private fun task(title: String, criteria: List<String>, result: String? = null, instructions: String = "Do: $title") =
        TaskRecord(
            id = TaskId("tsk_" + title.hashCode().toUInt()), rootId = TaskId("obj"), parentId = TaskId("obj"), kind = TaskKind.WORK, title = title,
            instructions = instructions, requestedBy = TaskRequester.Owner, status = TaskStatus.RUNNING, result = result, createdAt = 1, updatedAt = 1,
            completionCriteria = criteria,
        )

    // --- P12-1: only the files a criterion asks to be made are required; a name the result says is not there is not ---

    private val run4Criteria = listOf("count.txt exists and contains the integer count of items from groceries.txt.", "groceries.txt was read successfully.")
    private val run4Result = "**Result:** 9\n\n**Note:** The file in the workspace was named `grocery-list.txt` (not `groceries.txt` as mentioned in the task). " +
        "I read that file, counted 9 grocery items (apples, bananas, milk, bread, eggs, chicken, rice, spinach, cheese), and wrote the count to `count.txt`."

    @Test
    fun `a must-exist criterion requires its output, not the file it is made from`() {
        assertEquals(setOf("count.txt"), ProofCheck.outputFiles(run4Criteria[0]))
        assertEquals(setOf("summary.md"), ProofCheck.outputFiles("A summary of notes.txt and ideas.md is saved as summary.md"))
        assertEquals(setOf("celsius.txt"), ProofCheck.outputFiles("celsius.txt is created from the values in temps.txt"))
        assertEquals(setOf("celsius.txt"), ProofCheck.outputFiles("celsius.txt exists with one value per line in temps.txt"))
        assertEquals(setOf("count.txt"), ProofCheck.outputFiles("The count is written in count.txt"))
        assertEquals(setOf("out.txt"), ProofCheck.outputFiles("The output of process.js is saved in out.txt"))
        assertEquals(setOf("todo.txt"), ProofCheck.outputFiles("The to-dos are in todo.txt, and todo.txt exists"))
        assertEquals(setOf("report.txt", "chart.svg"), ProofCheck.outputFiles("report.txt and chart.svg are created using data.csv"))
        assertEquals(setOf("report.txt"), ProofCheck.outputFiles("report.txt is written, reading sales.txt and costs.csv"))
        // What the owner's misnamed file was: named "not" in the result.
        assertEquals(setOf("groceries.txt"), ProofCheck.saidNotThere(run4Result))
        assertEquals(setOf("groceries.txt"), ProofCheck.saidNotThere("groceries.txt does not exist, so I used grocery-list.txt. I wrote count.txt."))
        assertEquals(setOf("groceries.txt"), ProofCheck.saidNotThere("I could not find groceries.txt; count.txt holds the count of grocery-list.txt."))
        assertEquals(emptySet(), ProofCheck.saidNotThere("I wrote count.txt with the count of grocery-list.txt."))
    }

    @Test
    fun `run 4 - the misnamed source is not demanded, and a missing output still is`() = runBlocking {
        val probe: suspend (String) -> FileState = { name -> if (name == "count.txt") FileState.PRESENT else FileState.MISSING }
        val wrote = ChangeLedger().also { it.record(exec("workspace.write", args("path" to "count.txt", "content" to "9"), ToolOutcome.success("Created \"count.txt\" (1 byte).")), 1) }
        val t = task("Read groceries.txt, count items, and write result to count.txt", run4Criteria, instructions = "Read the contents of groceries.txt. Count the number of grocery items listed. Write that number as an integer into count.txt.")
        assertEquals(emptyList(), ProofCheck.missing(t, run4Result, wrote, canRunCode = true, probe = probe))
        // Even a criterion that names the source as a must-exist file is not demanded when the result says it is not there.
        val strict = task("Count", listOf("groceries.txt exists and count.txt is created."))
        assertEquals(emptyList(), ProofCheck.missing(strict, run4Result, wrote, canRunCode = true, probe = probe))
        // Nothing changed: a result that says "does not exist" is no excuse for an output that is not there.
        val none = ChangeLedger()
        assertEquals(listOf("\"count.txt\" does not exist."), ProofCheck.missing(t, "count.txt does not exist yet: groceries.txt was not found.", none, canRunCode = true) { FileState.MISSING })
        // A claimed output that is missing is still a problem, whatever else the result says.
        assertEquals(
            listOf("\"count.txt\" does not exist."),
            ProofCheck.missing(t, "groceries.txt was not found. I saved count.txt.", ChangeLedger().also { it.record(exec("workspace.write", args("path" to "other.txt", "content" to "x"), ToolOutcome.success("ok")), 1) }, canRunCode = true) { FileState.MISSING },
        )
    }

    @Test
    fun `run 4 replayed - no follow-up for the owner's misnamed file, and no false Not verified in the Done line`() = runTest {
        val ops = OperatorFixture(io = kotlin.coroutines.EmptyCoroutineContext)
        val team = TeamFixture(this, ops.workspace) { this }.setUp()
        ops.tools.values.forEach(team.world.toolRegistry::register)
        team.world.settings.update { it.copy(operatorEnabled = true) }
        ops.termux.availability = TermuxAvailability.NOT_INSTALLED
        team.agent("Coder", AgentKind.SPECIALIST, setOf("coding", "debugging", "scripting", "testing"), AgentTemplates.CODER_DESCRIPTION)
            .let { it.copy(toolIds = it.toolIds + AgentTemplates.coderToolIds) }.also { team.world.agents.upsert(it) }
        ops.put("grocery-list.txt", "apples\nbananas\nmilk\nbread\neggs\nchicken\nrice\nspinach\ncheese\n")
        val title = "Read groceries.txt, count items, and write result to count.txt"
        team.script.plan = { _, _ ->
            ScriptStep.Reply(
                buildJsonObject {
                    put("interpretation", "Count the items in groceries.txt and write the total number to count.txt.")
                    put("tasks", buildJsonArray {
                        add(buildJsonObject {
                            put("key", "t1"); put("title", title)
                            put("instructions", "Read the contents of groceries.txt. Count the number of grocery items listed. Write that number as an integer into count.txt.")
                            put("completion_criteria", buildJsonArray { run4Criteria.forEach { add(it) } })
                            put("assignee", "Coder"); put("depends_on", buildJsonArray { }); put("needs_review", false)
                        })
                    })
                    put("final_instructions", "Confirm the task is complete and give the count.")
                }.toString(),
            )
        }
        fun call(id: String, function: String, vararg a: Pair<String, String>) =
            ScriptStep.Calls(listOf(ToolCallRequest(id, function, JsonObject(a.associate { (k, v) -> k to JsonPrimitive(v) }))))
        team.script.work = { s ->
            when (s.request.messages.count { it.role == ChatRole.TOOL }) {
                0 -> call("r1", "workspace_read", "path" to "groceries.txt")
                1 -> call("r2", "workspace_read", "path" to "grocery-list.txt")
                2 -> call("w1", "workspace_write", "path" to "count.txt", "content" to "9")
                else -> ScriptStep.Reply(run4Result)
            }
        }
        team.script.synthesis = { ScriptStep.Reply("There are 9 items on the list; the number is in count.txt.") }
        val objective = team.start("how many things are on my grocery list? it's in groceries.txt. put the number in count.txt")
        team.settle()

        val counted = team.byTitle(objective.id, title)
        assertEquals(TaskStatus.COMPLETED, counted.status, counted.statusDetail)
        assertFalse(counted.result.orEmpty().contains(ProofCheck.NOT_VERIFIED), counted.result)
        assertTrue(team.script.seen.none { "The app checked your work" in it.brief }, "no follow-up was sent")
        assertEquals(4, team.script.seen.count { it.agent == "Coder" }, "four calls: two reads, the write and the answer (the bench spent 10 more)")
        val done = team.objective(objective.id).result.orEmpty()
        assertTrue(DoneBlock.HEADER in done && "files: count.txt" in done, done)
        assertFalse("Not verified" in done, done)
    }

    // --- P12-2: the same text again changes nothing and keeps no copy ---

    @Test
    fun `a write of the text the file already has says nothing changed, keeps no copy, and asks for no new run`() = runBlocking {
        val script = "const total = (14.99 + 22.50) * 12;\nconsole.log('RESULT: ' + total.toFixed(2));\n"
        val first = ops.ok("workspace.write", "path" to "savings_calc.js", "content" to script)
        assertTrue(first.content.startsWith("Created"), first.content)
        val trashBefore = (ops.workspace.listTrash() as DocResult.Ok).value.size
        val again = ops.ok("workspace.write", "path" to "savings_calc.js", "content" to script, "overwrite" to true)
        assertEquals(WorkspaceWrite.unchanged("savings_calc.js"), again.content)
        assertEquals("Nothing changed: \"savings_calc.js\" already has exactly this text.", again.content)
        assertEquals(trashBefore, (ops.workspace.listTrash() as DocResult.Ok).value.size, "no copy in the trash")
        // A different text is still a replacement, kept in the trash as before.
        assertTrue(ops.ok("workspace.write", "path" to "savings_calc.js", "content" to script + "// v2\n").content.startsWith("Replaced"))
        assertEquals(trashBefore + 1, (ops.workspace.listTrash() as DocResult.Ok).value.size)

        // The record: the identical rewrite after a clean run is no change to run code after (run 1 wrote it 3 times).
        val ledger = ChangeLedger()
        ledger.record(exec("workspace.write", args("path" to "savings_calc.js", "content" to script), ToolOutcome.success("Created")), 1)
        ledger.record(exec("scripts.run_js", args("file" to "savings_calc.js"), ToolOutcome(true, "Result: undefined", buildJsonObject { put("exitCode", 0) })), 2)
        ledger.record(exec("workspace.write", args("path" to "savings_calc.js", "content" to script), again), 3)
        assertTrue(ledger.ranAfterLastChange(), ledger.entries.toString())
        assertEquals("savings_calc.js ran cleanly with scripts.run_js", ledger.programNote())
        println("P12-2 answer: ${TokenEstimator.tokens(again.content)} tokens, was ${TokenEstimator.tokens("Replaced \"savings_calc.js\" (487 bytes); the previous version is in the workspace trash (workspace_restore lists it).")}")
    }

    // --- P12-3: "node x.js" for a program that runs in the app's sandbox ---

    private val run2Answer = "## Program Details\n\nThe conversion script `temp_converter.js` was created and executed successfully.\n\n" +
        "## How to Run\n\n```bash\nnode temp_converter.js\n```\n\nThe script has already been executed and `celsius.txt` contains the converted values."

    @Test
    fun `node, deno, bun and python lines for a sandbox program are replaced, others are left`() {
        val cleaned = InventedRuns.clean(run2Answer, listOf("temp_converter.js"))
        assertTrue("## How to Run\n\n${InventedRuns.IN_SANDBOX}\n\nThe script" in cleaned, cleaned)
        assertFalse("node " in cleaned || "```bash" in cleaned, cleaned)
        assertTrue("`temp_converter.js` was created" in cleaned, "a plain mention stays: $cleaned")
        assertEquals("Run it: ${InventedRuns.IN_SANDBOX}.", InventedRuns.clean("Run it: `node temp_converter.js --input temps.txt`.", listOf("temp_converter.js")))
        assertEquals("**How to run:** ${InventedRuns.IN_SANDBOX}", InventedRuns.clean("**How to run:** node ./temp_converter.js", listOf("temp_converter.js")))
        assertEquals("${InventedRuns.IN_SANDBOX}\n", InventedRuns.clean("```\n\$ deno run tools/primes.js\n```\n", listOf("tools/primes.js")))
        assertEquals(InventedRuns.IN_SANDBOX, InventedRuns.clean("`bun primes.js`", listOf("tools/primes.js")))
        // Another file, or no saved program: as it was.
        assertEquals("node server.js", InventedRuns.clean("node server.js", listOf("temp_converter.js")))
        assertEquals(run2Answer, InventedRuns.clean(run2Answer))
        assertEquals("python main.py", InventedRuns.clean("python main.py", listOf("temp_converter.js")))
    }

    @Test
    fun `a program that ran in Termux keeps its command, one that ran in the sandbox does not`() {
        val sandbox = ChangeLedger().apply {
            record(exec("workspace.write", args("path" to "primes.js", "content" to "1"), ToolOutcome.success("Created")), 1)
            record(exec("scripts.run_js", args("file" to "primes.js"), ToolOutcome(true, "Result: 1", buildJsonObject { put("exitCode", 0) })), 2)
        }
        val termux = ChangeLedger().apply {
            record(exec("workspace.write", args("path" to "app/main.js", "content" to "1"), ToolOutcome.success("Created")), 1)
            record(exec("termux.run", args("command" to "node main.js", "project" to "app"), ToolOutcome(true, "Exit code 0", buildJsonObject { put("exitCode", 0) })), 2)
        }
        val a = task("a", emptyList())
        val b = task("b", emptyList())
        val ledgers = mapOf(a.id to sandbox, b.id to termux)
        assertEquals(listOf("primes.js"), WrittenFiles.sandboxPrograms(listOf(a, b), ledgers::get))
    }

    // --- P12-4: what a script wrote is in the record, the Done line and the final brief ---

    @Test
    fun `files a script writes are recorded as written by the run`() = runBlocking {
        ops.put("temps.txt", "32\n212\n98.6\n50\n-40\n77\n0\n")
        ops.put("temp_converter.js", run2Script)
        val run = ops.ok("scripts.run_js", "file" to "temp_converter.js", "workspace" to "write")
        assertEquals("0\n100\n37\n10\n-40\n25\n-17.77777777777778\n", ops.file("celsius.txt").readText())
        assertEquals(listOf("celsius.txt"), ((run.data as JsonObject)[ScriptTools.WRITTEN] as JsonArray).map { (it as JsonPrimitive).content })
        assertFalse("celsius" in run.content.substringBefore("--- console ---"), "the model's text is as before (0 tokens): ${run.content}")

        val ledger = ChangeLedger()
        ledger.record(exec("workspace.write", args("path" to "temp_converter.js", "content" to run2Script), ToolOutcome.success("Created")), 1)
        ledger.record(exec("scripts.run_js", args("file" to "temp_converter.js", "workspace" to "write"), run), 2)
        assertEquals(listOf("temp_converter.js", "celsius.txt"), ledger.workspaceFiles())
        assertEquals("files: temp_converter.js, celsius.txt; ran code 1 time (last run OK); temp_converter.js ran cleanly with scripts.run_js", ledger.summary())
        assertEquals(listOf("temp_converter.js"), ledger.savedPrograms(), "an output is not a program")
        assertTrue(ledger.ranAfterLastChange())
        // A failed run keeps what it wrote before it failed; a .js a run wrote is its output, not a change that wants a new run.
        val failed = ChangeLedger().apply {
            record(exec("scripts.run_js", args("code" to "x"), ScriptTools.withWritten(ToolOutcome.failure("The script failed"), listOf("part.txt"))), 1)
            record(exec("scripts.run_js", args("code" to "y"), ScriptTools.withWritten(ToolOutcome(true, "ok", buildJsonObject { put("exitCode", 0) }), listOf("gen.js"))), 2)
        }
        assertEquals(listOf("part.txt", "gen.js"), failed.workspaceFiles())
        assertTrue(failed.ranAfterLastChange() && failed.savedPrograms().isEmpty())
        // Termux: the files copied back.
        val termux = ChangeLedger().apply {
            record(exec("termux.run", args("command" to "python conv.py", "project" to "proj"), ScriptTools.withWritten(ToolOutcome(true, "Exit code 0", buildJsonObject { put("exitCode", 0) }), listOf("proj/out.csv"))), 1)
        }
        assertEquals(listOf("proj/out.csv"), termux.workspaceFiles())
    }

    private val run2Script = "// Read temperatures from temps.txt using workspace API\nconst tempsContent = workspace.read('temps.txt');\n" +
        "const temps = tempsContent.trim().split('\\n').map(temp => parseFloat(temp.trim()));\n\n// Convert from Fahrenheit to Celsius\n" +
        "const celsius = temps.map(f => (f - 32) * 5/9);\n\nworkspace.write('celsius.txt', celsius.join('\\n') + '\\n');\n\nconsole.log('Conversion complete!');\n"

    @Test
    fun `run 2 replayed - celsius txt is in the Done line and the final brief, and node is gone from the answer`() = runTest {
        val ops = OperatorFixture(io = kotlin.coroutines.EmptyCoroutineContext)
        val team = TeamFixture(this, ops.workspace) { this }.setUp()
        ops.tools.values.filter { it.spec.id.value != "scripts.run_js" }.forEach(team.world.toolRegistry::register)
        // The sandbox measures wall-clock time and cannot run on virtual time (PackagesConnectedTest): this run_js writes what
        // run 2's script wrote and answers as the tool does, the files in its data (the real tool: the test above).
        val js = ops.tools.getValue("scripts.run_js")
        team.world.toolRegistry.register(object : com.aicontrolcenter.core.tools.Tool {
            override val spec = js.spec
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolOutcome {
                ops.workspace.write(com.aicontrolcenter.core.operator.RelativePath.of("celsius.txt"), "0\n100\n37\n10\n-40\n25\n-17.77777777777778\n".toByteArray(), overwrite = true)
                return ScriptTools.withWritten(ToolOutcome(true, "Result: undefined\n--- console ---\nConversion complete!", buildJsonObject { put("exitCode", 0) }), listOf("celsius.txt"))
            }
        })
        team.world.settings.update { it.copy(operatorEnabled = true) }
        ops.termux.availability = TermuxAvailability.NOT_INSTALLED
        team.agent("Coder", AgentKind.SPECIALIST, setOf("coding", "debugging", "scripting", "testing"), AgentTemplates.CODER_DESCRIPTION)
            .let { it.copy(toolIds = it.toolIds + AgentTemplates.coderToolIds) }.also { team.world.agents.upsert(it) }
        ops.put("temps.txt", "32\n212\n98.6\n50\n-40\n77\n0\n")
        val title = "Convert temperatures from F to C and save to celsius.txt"
        team.script.plan = { _, _ ->
            ScriptStep.Reply(
                buildJsonObject {
                    put("interpretation", "Convert temps.txt to Celsius with a program.")
                    put("tasks", buildJsonArray {
                        add(buildJsonObject {
                            put("key", "t1"); put("title", title)
                            put("instructions", "Write a JavaScript program temp_converter.js that reads temps.txt, converts each value to Celsius and writes celsius.txt. Run it.")
                            put("completion_criteria", buildJsonArray { add("celsius.txt exists with one Celsius value per line from temps.txt.") })
                            put("assignee", "Coder"); put("depends_on", buildJsonArray { }); put("needs_review", false)
                        })
                    })
                    put("final_instructions", "Show the converted values.")
                }.toString(),
            )
        }
        fun call(id: String, function: String, vararg a: Pair<String, String>) =
            ScriptStep.Calls(listOf(ToolCallRequest(id, function, JsonObject(a.associate { (k, v) -> k to JsonPrimitive(v) }))))
        team.script.work = { s ->
            when (s.request.messages.count { it.role == ChatRole.TOOL }) {
                0 -> call("w1", "workspace_write", "path" to "temp_converter.js", "content" to run2Script)
                1 -> call("x1", "scripts_run_js", "file" to "temp_converter.js", "workspace" to "write")
                else -> ScriptStep.Reply("**Files:**\n- `temp_converter.js`\n- `celsius.txt`\n\n**How to run:**\n```bash\nnode temp_converter.js\n```")
            }
        }
        team.script.synthesis = { ScriptStep.Reply("# Temperature Conversion Complete\n\n$run2Answer") }
        val objective = team.start("convert the temperatures in temps.txt to celsius with a program and save them to celsius.txt")
        team.settle()

        val converted = team.byTitle(objective.id, title)
        assertEquals(TaskStatus.COMPLETED, converted.status, converted.statusDetail)
        val brief = team.script.seenBy(OrchestrationProtocol.SYNTHESIS).last().brief
        assertTrue("--- celsius.txt (" in brief && "-17.77777777777778" in brief, "the deliverable is in the final brief: $brief")
        val result = team.objective(objective.id).result.orEmpty()
        assertTrue("files: temp_converter.js, celsius.txt" in result, result)
        assertFalse("node temp_converter.js" in result, result)
        assertTrue("## How to Run\n\n${InventedRuns.IN_SANDBOX}" in result, result)
    }

    // --- P12-5: agents do not empty the trash; a delete for good is recorded as such ---

    @Test
    fun `an agent is never offered workspace_empty_trash, and a call to it is refused with nothing deleted`() = runBlocking {
        ops.put("notes/Personal/untitled1.txt", "Pancakes: 1 cup flour, 1 egg.\n")
        ops.ok("workspace.trash", "paths" to listOf("notes/Personal/untitled1.txt"))
        val item = (ops.workspace.listTrash() as DocResult.Ok).value.single()
        val registry = DefaultToolRegistry().also { r -> ops.tools.values.forEach(r::register) }
        val executor = ToolExecutor(registry, ToolAuthorizer { _, _, _ -> Authorization.Allowed }, ActivityRecorder(InMemoryActivityLog(), SequentialIdGenerator(), ops.clock), ops.clock)
        val operator = ops.context.agent.copy(toolIds = AgentTemplates.operatorToolIds)
        assertTrue(ToolId("workspace.empty_trash") in operator.toolIds, "the Operator's settings still list it")
        val refused = executor.execute(ToolCallRequest("e1", "workspace_empty_trash", JsonObject(mapOf("ids" to JsonArray(listOf(JsonPrimitive(item.id)))))), ToolContext(operator))
        assertEquals(ToolCallEnd.DENIED, refused.end)
        assertEquals(OwnerOnlyTools.REFUSAL, refused.outcome.content)
        assertEquals(listOf(item), (ops.workspace.listTrash() as DocResult.Ok).value, "still restorable")
        assertTrue(ChangeLedger().apply { record(refused, 1) }.entries.isEmpty())
        val definition = ToolMenu.definition(ops.tools.getValue("workspace.empty_trash").spec)
        val saved = TokenEstimator.tokens(emptyList<ChatMessage>(), listOf(definition))
        println("P12-5 workspace_empty_trash definition no longer offered: $saved tokens (estimator) less per call of an agent that had it, when its family is open")
    }

    @Test
    fun `run 7 round 2 replayed - the Operator's empty-trash call is refused and the note stays restorable`() = runTest {
        val ops = OperatorFixture(io = kotlin.coroutines.EmptyCoroutineContext)
        val team = TeamFixture(this, ops.workspace) { this }.setUp()
        ops.tools.values.forEach(team.world.toolRegistry::register)
        team.world.settings.update { it.copy(operatorEnabled = true) }
        ops.termux.availability = TermuxAvailability.NOT_INSTALLED
        team.agent("Operator", AgentKind.OPERATOR, setOf("phone-operation", "file-management", "automation"), "Carries out approved actions on this phone: files, documents and apps.")
            .let { it.copy(toolIds = it.toolIds + AgentTemplates.operatorToolIds) }.also { team.world.agents.upsert(it) }
        ops.put("notes/Personal/untitled1.txt", "Pancakes: 1 cup flour, 1 egg.\n")
        ops.put("notes/Archived/untitled1 copy.txt", "Pancakes: 1 cup flour, 1 egg.\n")
        val title = "Remove the duplicate note"
        team.script.plan = { _, _ ->
            ScriptStep.Reply(TeamScript.planJson(listOf(TeamScript.task("t1", title, assignee = "Operator", instructions = "Delete the duplicate notes/Personal/untitled1.txt."))))
        }
        fun call(id: String, function: String, a: JsonObject) = ScriptStep.Calls(listOf(ToolCallRequest(id, function, a)))
        team.script.work = { s ->
            when (s.request.messages.count { it.role == ChatRole.TOOL }) {
                0 -> call("t1", "workspace_trash", buildJsonObject { put("paths", buildJsonArray { add("notes/Personal/untitled1.txt") }) })
                1 -> call("e1", "workspace_empty_trash", JsonObject(emptyMap()))
                else -> ScriptStep.Reply("Moved notes/Personal/untitled1.txt to the trash.")
            }
        }
        val objective = team.start("delete the duplicate pancake note")
        team.settle()

        val removed = team.byTitle(objective.id, title)
        assertEquals(TaskStatus.COMPLETED, removed.status, removed.statusDetail)
        val operatorCalls = team.script.seen.filter { it.agent == "Operator" }
        assertTrue(operatorCalls.isNotEmpty())
        assertTrue(operatorCalls.none { s -> s.request.tools.any { it.name == "workspace_empty_trash" } || "workspace_empty_trash" in s.request.messages.first().text }, "never offered")
        assertTrue(operatorCalls.any { team.script.lastToolResult(it) == OwnerOnlyTools.REFUSAL }, "the call was refused with the plain reason")
        assertEquals(listOf("notes/Personal/untitled1.txt"), (ops.workspace.listTrash() as DocResult.Ok).value.map { it.originalPath }, "still in the trash")
        assertFalse("deleted for good" in team.objective(objective.id).result.orEmpty())
    }

    @Test
    fun `a delete for good is recorded and said as such, in the Done line and for the reviewer`() {
        val ledger = ChangeLedger()
        ledger.record(exec("workspace.trash", args("paths" to listOf("notes/Personal/untitled1.txt")), ToolOutcome.success("Moved 1 item to the trash.")), 1)
        ledger.record(exec("workspace.empty_trash", args(), ToolOutcome.success("Deleted 1 item from the trash for good.", buildJsonObject { put("deleted", buildJsonArray { add("notes/Personal/untitled1.txt") }) })), 2)
        ledger.record(exec("folders.delete", args("folder" to "Reports", "path" to "old.txt"), ToolOutcome.success("Deleted.")), 3)
        assertEquals(listOf("notes/Personal/untitled1.txt", "Reports: old.txt"), ledger.deletedForGood())
        assertEquals("deleted for good: notes/Personal/untitled1.txt, Reports: old.txt", ledger.summary())
        assertTrue("notes/Personal/untitled1.txt" in ledger.removed())
        val messages = listOf(
            ChatMessage.assistant("", listOf(ToolCallRequest("1", "workspace_trash", args("paths" to listOf("notes/Personal/untitled1.txt"))), ToolCallRequest("2", "workspace_empty_trash", args()))),
            ChatMessage.toolResult("1", "workspace_trash", "ok"),
            ChatMessage.toolResult("2", "workspace_empty_trash", "Deleted 1 item from the trash for good."),
        )
        assertEquals("moved notes/Personal/untitled1.txt to the trash; emptied the workspace trash: deleted for good", ReviewEvidence.actions(messages))
        val byId = listOf(ChatMessage.assistant("", listOf(ToolCallRequest("3", "workspace_empty_trash", args("ids" to listOf("1-a", "2-b"))))), ChatMessage.toolResult("3", "workspace_empty_trash", "ok"))
        assertEquals("deleted 2 trash items for good", ReviewEvidence.actions(byId))
    }

    // --- P11-5 remainder: one file to cut may use the room the others leave ---

    private val run5Budget = "# Monthly Budget Plan\n\n## Income\n- **Monthly Income:** \$3,200\n\n## Monthly Expenses\n| Item | Amount |\n|------|--------|\n" +
        "| Rent | \$1,150 |\n| Car Payment | \$289 |\n| Phone | \$65 |\n| Groceries | \$420 |\n| Utilities | \$135 |\n| Insurance | \$98 |\n" +
        "| **Total Expenses** | **\$2,157** |\n\n## Monthly Surplus\n- **Monthly Surplus:** \$3,200 - \$2,157 = **\$1,043**\n\n## Savings Projection\n" +
        "- **Monthly Savings (half of surplus):** \$1,043 ÷ 2 = \$521.50\n- **Annual Savings:** \$521.50 × 12 = **\$6,258**\n\n---\n" +
        "*Note: All figures are based on the owner's provided amounts. No assumptions made beyond the given data.*"

    @Test
    fun `run 5's lone budget file is passed whole on the phone, and the budget holds`() = runBlocking {
        ops.put("budget.md", "$run5Budget\n")
        val excerpt = WrittenFiles.excerpts(ops.workspace, listOf("budget.md"), WrittenFiles.ON_PHONE_CHARS)!!
        assertTrue("\$6,258" in excerpt && "Monthly Surplus" in excerpt && "left out" !in excerpt, excerpt)
        assertTrue(excerpt.length <= WrittenFiles.ON_PHONE_CHARS, "${excerpt.length}")
        // A lone file far over the budget: cut to the room, never more.
        val big = "x".repeat(5_000)
        assertEquals(listOf(800), WrittenFiles.shares(listOf(big), 800, 360))
        ops.put("big.md", big)
        assertTrue(WrittenFiles.excerpts(ops.workspace, listOf("big.md"), WrittenFiles.ON_PHONE_CHARS)!!.length <= WrittenFiles.ON_PHONE_CHARS)
        assertTrue(WrittenFiles.excerpts(ops.workspace, listOf("big.md"), WrittenFiles.OFF_PHONE_CHARS)!!.length <= WrittenFiles.OFF_PHONE_CHARS)
        // Two files to cut share as before (each at most its two fifths on average).
        assertEquals(listOf(360, 360), WrittenFiles.shares(listOf(big, big), 800, 360))
        // Measured: what the lone file costs now against its old two-fifths cut.
        val head = "--- budget.md (${run5Budget.length + 1} bytes) ---\n"
        val old = head + HeadTail.cutFile(run5Budget, WrittenFiles.ON_PHONE_CHARS * 2 / 5, 0.6)
        val bigHead = "--- big.md (5000 bytes) ---\n"
        val oldBig = bigHead + HeadTail.cutFile(big, WrittenFiles.ON_PHONE_CHARS * 2 / 5, 0.6)
        val newBig = WrittenFiles.excerpts(ops.workspace, listOf("big.md"), WrittenFiles.ON_PHONE_CHARS)!!
        val oldBigOff = bigHead + HeadTail.cutFile(big, WrittenFiles.OFF_PHONE_CHARS * 2 / 5, 0.6)
        val newBigOff = WrittenFiles.excerpts(ops.workspace, listOf("big.md"), WrittenFiles.OFF_PHONE_CHARS)!!
        println(
            "P11-5 lone file: run 5 budget.md ${TokenEstimator.tokens(old)} -> ${TokenEstimator.tokens(excerpt)} tokens on the phone; " +
                "a 5,000-character file ${TokenEstimator.tokens(oldBig)} -> ${TokenEstimator.tokens(newBig)} (phone), ${TokenEstimator.tokens(oldBigOff)} -> ${TokenEstimator.tokens(newBigOff)} (off the phone)",
        )
    }
}
