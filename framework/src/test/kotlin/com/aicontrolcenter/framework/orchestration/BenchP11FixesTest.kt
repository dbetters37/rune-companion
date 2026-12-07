package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.agents.AgentKind
import com.aicontrolcenter.core.agents.AgentProfile
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.operator.TermuxAvailability
import com.aicontrolcenter.core.tasks.ReviewDecision
import com.aicontrolcenter.core.tasks.ReviewVerdict
import com.aicontrolcenter.core.tasks.TaskKind
import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskRequester
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.agents.AgentTemplates
import com.aicontrolcenter.framework.llm.TokenEstimator
import com.aicontrolcenter.framework.operator.OperatorFixture
import com.aicontrolcenter.framework.operator.JsHints
import com.aicontrolcenter.framework.orchestration.TeamFixture.Companion.MINUTE_MS
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.planJson
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.task
import com.aicontrolcenter.testkit.ScriptStep
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What the preview11 bench left (p11-bench.md): folder sorting planned as a JavaScript script the sandbox could not run
 * (P11-1, run 7 STUCK), no hint for `for (const ...)` and a hidden require error (P11-2), an omission sent back as a wrong
 * fact because of the app's own ids (P11-3), an invented run command (P11-4), small files cut in the final brief (P11-5),
 * and a cancelled task's model calls not counted (P11-6).
 */
class BenchP11FixesTest {

    // --- P11-1: folder work goes to the move tools, not a script ---

    /** The plan steps of runs 1-9 of the benches p8..p11 that are NOT folder work (from their result.json files). */
    private val notFolderWork = listOf(
        "Process notes-dump.txt and generate todo.txt and summary.txt\nRead notes-dump.txt, identify actionable tasks to write to todo.txt (one per line), and summarize remaining content to write to summary.txt.",
        "Create packing checklist\nWrite a comprehensive packing checklist for a 2-day mountain trip for 4 people. Save the content to packing.md.",
        "Calculate food cost\nCalculate the total food cost using the owner's parameters: 4 friends, 3 meals per day, \$12 per meal, for 2 days. Save the result to food-cost.txt.",
        "Convert temperatures from Fahrenheit to Celsius\nWrite a JavaScript script that reads temps.txt, converts each temperature to Celsius using the formula (F-32)*5/9, and writes the results to celsius.txt. Run the script.",
        "Scan and analyze notes folder contents\nList all files in the notes folder, including names, dates, and types. Identify duplicates, orphaned files, and potential categories based on content.",
        "Scan and catalog notes folder contents\nList all files currently in the notes folder, including filenames and brief descriptions if available, to determine what needs sorting.",
        "Fix sales.txt and write report.txt\nFix the typo in sales.txt (1O50 should be 1050), then sum the numbers and write the total as dollars to report.txt.",
        "Create and run primes.js\nWrite a JavaScript program primes.js that prints the prime numbers below 50, run it, and save it.",
        "Count grocery items\nRead grocery-list.txt, count the items and write the number to count.txt.",
        "Write a program that sorts the numbers in data.txt and prints them",
        "Save the summary in the notes folder",
        "Sort the lines of todo.txt in the notes folder alphabetically",
        "Group the expenses into categories in budget.md",
        "Create a notes folder and save plan.md in it",
    )

    /** The folder-work steps the same benches planned for objective 7, "sort out my notes folder". */
    private val folderWork = listOf(
        "Execute file organization script\nWrite a JavaScript script that moves files into the proposed categories from t1, renames them consistently, and creates a summary index file.",
        "Create a new folder structure and move files\nBased on the file list from t1, create logical subfolders (e.g., by date, topic, or type) and move or rename files to fit the new structure.",
        "Review and organize notes folder\nOrganize the notes.",
        "Organize notes folder\nSort the notes.",
        "Sort notes folder\nPut each note in a folder.",
        "sort out my notes folder",
    )

    @Test
    fun `folder work is told apart from file and code work in the benches' own plan steps`() {
        folderWork.forEach { assertTrue(WorkNeeds.moves(it), "folder work: $it") }
        notFolderWork.forEach { assertFalse(WorkNeeds.moves(it), "not folder work: $it") }
        // Run 7's step reads as code by its words; it is not code work here, as no script can move a file.
        val run7 = folderWork.first()
        assertTrue(WorkNeeds.code(run7))
        assertFalse(WorkNeeds.codeWork(run7))
        assertTrue(WorkNeeds.codeWork(notFolderWork[3]), "converting temperatures is still code work")
    }

    private fun entry(name: String, tools: Set<String>, skills: Set<String>) =
        TaskSamples.entry(name, skills = skills).let { it.copy(profile = it.profile.copy(toolIds = tools.mapTo(LinkedHashSet()) { id -> com.aicontrolcenter.core.ToolId(id) })) }

    @Test
    fun `run 7's script step named for the Coder goes to the agent with the move tools`() {
        val coder = entry("Coder", AgentTemplates.coderToolIds.mapTo(HashSet()) { it.value }, setOf("coding", "scripting"))
        val operator = entry("Operator", AgentTemplates.operatorToolIds.mapTo(HashSet()) { it.value }, setOf("file-management"))
        val writer = entry("Writer", AgentTemplates.writerToolIds.mapTo(HashSet()) { it.value }, setOf("writing"))
        val team = listOf(coder, operator, writer)
        assertFalse(AgentSelector.canMoveFiles(coder.profile), "the Coder has no move tool: the selector must not give it folder work")
        assertTrue(AgentSelector.canMoveFiles(operator.profile))
        val (title, instructions) = folderWork.first().split("\n", limit = 2)
        val chosen = assertIs<Selection.Chosen>(AgentSelector().forWork(TaskNeeds(title, instructions, listOf("coding"), named = "Coder"), team, emptyMap()))
        assertEquals("Operator", chosen.agent.name)
        assertTrue(chosen.overrode!!.contains("cannot move files and make folders"), chosen.overrode)
        // Folder work that was not planned as a script goes there too (bench p9b, p10: Writer and Operator were both possible).
        assertEquals("Operator", AgentSelector().forWork(TaskNeeds("Organize notes folder", "Sort the notes into folders by topic.", named = "Writer"), team, emptyMap()).let { assertIs<Selection.Chosen>(it).agent.name })
        // Code work stays with the Coder.
        assertEquals("Coder", AgentSelector().forWork(TaskNeeds("Create and run primes.js", "Write a JavaScript program primes.js, run it.", named = "Coder"), team, emptyMap()).let { assertIs<Selection.Chosen>(it).agent.name })
    }

    @Test
    fun `the re-routed step says to use the move tools, loses its script criteria, and is not checked as code`() {
        val (title, instructions) = folderWork.first().split("\n", limit = 2)
        val planned = PlannedTask("t2", title, instructions, listOf("Files moved to correct folders", "Index file created", "Script runs without errors"), listOf("coding"), "Coder", listOf("t1"), true)
        val moved = FolderWork.reroute(planned)
        assertTrue(moved.instructions.endsWith(FolderWork.NOTE), moved.instructions)
        assertEquals(listOf("Files moved to correct folders", "Index file created"), moved.completionCriteria)
        assertEquals(moved, FolderWork.reroute(moved), "once")
        val notScript = PlannedTask("t2", "Organize notes folder", "Sort the notes into folders.", listOf("Done"), emptyList(), null, emptyList(), false)
        assertEquals(notScript, FolderWork.reroute(notScript), "folder work that was not planned as code keeps its words")
        val record = TaskRecord(
            id = TaskId("tsk_t2"), rootId = TaskId("obj"), parentId = TaskId("obj"), kind = TaskKind.WORK, title = moved.title,
            instructions = moved.instructions, completionCriteria = moved.completionCriteria, requestedBy = TaskRequester.Owner,
            status = TaskStatus.RUNNING, createdAt = 1, updatedAt = 1,
        )
        assertFalse(ProofCheck.isCodeWork(record, ChangeLedger()), "the proof check asks for no code run")
        println("P11-1 re-route note: ${TokenEstimator.tokens("\n" + FolderWork.NOTE)} tokens, only on a step planned as a script that moves files")
    }

    @Test
    fun `run 7 replayed - the script step is done by the Operator with the move tools and nothing is left stuck`() = runTest {
        val ops = OperatorFixture(io = kotlin.coroutines.EmptyCoroutineContext)
        val team = TeamFixture(this, ops.workspace) { this }.setUp()
        ops.tools.values.forEach(team.world.toolRegistry::register)
        team.world.settings.update { it.copy(operatorEnabled = true) }
        ops.termux.availability = TermuxAvailability.NOT_INSTALLED
        val coder = team.agent("Coder", AgentKind.SPECIALIST, setOf("coding", "debugging", "scripting", "testing"), AgentTemplates.CODER_DESCRIPTION)
            .let { it.copy(toolIds = it.toolIds + AgentTemplates.coderToolIds) }.also { team.world.agents.upsert(it) }
        team.agent("Operator", AgentKind.OPERATOR, setOf("phone-operation", "file-management", "automation"), "Carries out approved actions on this phone: files, documents and apps.")
            .let { it.copy(toolIds = it.toolIds + AgentTemplates.operatorToolIds) }.also { team.world.agents.upsert(it) }
        ops.put("notes/untitled1.txt", "Pancakes: 1 cup flour, 1 egg.\n")
        ops.put("notes/todo!!.txt", "- pick up dry cleaning\n")
        val (title, instructions) = folderWork.first().split("\n", limit = 2)
        team.script.plan = { _, _ ->
            ScriptStep.Reply(
                buildJsonObject {
                    put("interpretation", "Organize the notes folder.")
                    put("tasks", buildJsonArray {
                        add(task("t1", "Scan and analyze notes folder contents", instructions = notFolderWork[4].substringAfter('\n'), assignee = "Researcher"))
                        add(buildJsonObject {
                            put("key", "t2"); put("title", title); put("instructions", instructions)
                            put("completion_criteria", buildJsonArray { add("Files moved to correct folders"); add("Script runs without errors") })
                            put("assignee", "Coder"); put("depends_on", buildJsonArray { add("t1") }); put("needs_review", false)
                        })
                    })
                    put("final_instructions", "Summarise the changes.")
                }.toString(),
            )
        }
        fun call(id: String, function: String, vararg args: Pair<String, String>) =
            ScriptStep.Calls(listOf(ToolCallRequest(id, function, JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v) }))))
        team.script.work = { s ->
            val tools = s.request.messages.count { it.role == ChatRole.TOOL }
            when {
                s.agent == "Coder" -> ScriptStep.Reply("I would write organize_notes.js")
                FolderWork.NOTE !in s.brief -> ScriptStep.Reply("notes holds untitled1.txt (recipe) and todo!!.txt (to-do).")
                tools == 0 -> call("m1", "workspace_make_folder", "path" to "notes/recipes")
                tools == 1 -> call("m2", "workspace_move", "from" to "notes/untitled1.txt", "to" to "notes/recipes/untitled1.txt")
                else -> ScriptStep.Reply("Moved notes/untitled1.txt into the new folder notes/recipes.")
            }
        }
        val objective = team.start("sort out my notes folder")
        team.settle()

        val sorted = team.byTitle(objective.id, title)
        assertEquals("Operator", team.world.agents.get(sorted.assignee!!)!!.name)
        assertTrue(sorted.instructions.endsWith(FolderWork.NOTE), sorted.instructions)
        assertEquals(listOf("Files moved to correct folders"), sorted.completionCriteria)
        assertEquals(TaskStatus.COMPLETED, sorted.status, sorted.statusDetail)
        assertFalse(sorted.result.orEmpty().contains(ProofCheck.NOT_VERIFIED), "no code run was asked for: ${sorted.result}")
        assertTrue(ops.file("notes/recipes/untitled1.txt").exists(), "the note was moved")
        assertFalse(ops.file("notes/untitled1.txt").exists())
        assertTrue(team.script.seen.none { it.agent == "Coder" && FolderWork.NOTE in it.brief }, "the Coder never got the folder work")
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
        assertTrue(coder.toolIds.none { it.value == "workspace.move" }, "the Coder keeps its seven tools: no tokens added to its calls")
    }

    // --- P11-2: hints for a for (const ...) head and Node code with a syntax error ---

    private val js = OperatorFixture()

    @Test
    fun `const in a for head gets its hint, and Node names with a syntax error get the Node hint too`() = runBlocking {
        val loop = js.fails("scripts.run_js", "code" to "var notes = ['a', 'b'];\nfor (const n of notes) { console.log(n); }")
        assertTrue("syntax error" in loop.content.lowercase(), "this engine's bare message: ${loop.content}")
        assertTrue(JsHints.CONST_FOR in loop.content, loop.content)
        assertFalse("Node.js" in loop.content, loop.content)
        assertTrue(JsHints.CONST_FOR in js.fails("scripts.run_js", "code" to "var o = {a: 1};\nfor (const k in o) { console.log(k); }").content)
        // Run 7's script: require('fs') and destructuring in a const for head. Both are said in one failed result.
        val run7 = js.fails(
            "scripts.run_js",
            "code" to "const fs = require('fs');\nconst fileMoves = [{ source: 'a', dest: 'b' }];\nfor (const { source, dest } of fileMoves) {\n  fs.renameSync(source, dest);\n}",
        )
        assertTrue(JsHints.CONST_FOR in run7.content && JsHints.NODE in run7.content, run7.content)
        // let works in this engine, so the hint's advice holds; nothing is added to a run that worked.
        val fine = js.ok("scripts.run_js", "code" to "var out = [];\nfor (let { s, d } of [{ s: 1, d: 2 }]) { out.push(s + d); }\nout")
        assertEquals("Result: [3]", fine.content)
        assertEquals("", JsHints.forError("TypeError: x is undefined", "for (const a of b) {}"), "only on a syntax error")
        println("P11-2 hints: const-for ${TokenEstimator.tokens(JsHints.CONST_FOR)} tokens, Node ${TokenEstimator.tokens(JsHints.NODE)} tokens, only in a failed run_js result")
    }

    @Test
    fun `code with an existing file runs the file, and says so when the code differed`() = runBlocking {
        js.put("organize.js", "var x = 2;\nx * 2")
        val same = js.ok("scripts.run_js", "file" to "organize.js", "code" to "var x = 2;\nx * 2\n")
        assertEquals("Result: 4", same.content)
        val differs = js.ok("scripts.run_js", "file" to "organize.js", "code" to "3 * 3")
        assertEquals("Result: 4\n${com.aicontrolcenter.framework.operator.ScriptsRunJs.CODE_NOT_RUN}", differs.content)
        assertTrue("not both" in js.rejected("scripts.run_js", "file" to "missing.js", "code" to "1"), "no such file: refused as before")
        println("P11-2 code-not-run note: ${TokenEstimator.tokens("\n" + com.aicontrolcenter.framework.operator.ScriptsRunJs.CODE_NOT_RUN)} tokens, only when code and a different saved file are both given")
    }

    // --- P11-3: an omission is not a wrong fact, and the Done line says the reviewer's concern is open ---

    private val run3Result = "**summary.txt** contains a summary of non-actionable content:\n- Random thoughts from this week\n" +
        "- The new coffee place on 5th is really good, try the oat latte\nBoth files have been saved on the phone."
    private val run3Evidence = "--- summary.txt (338 bytes) ---\nNon-actionable content from notes-dump.txt:\n- Random thoughts from this week\n" +
        "- The new coffee place on 5th is really good, try the oat latte"

    @Test
    fun `run 3's omission with the app's ids is a can't-check, and a real wrong value still goes back`() {
        val issue = "The summary.txt content listed in the result by Operator (Agent 2ca97aa8) omits the introductory line " +
            "\"Non-actionable content from notes-dump.txt:\" which is present in the actual file content read by the app (id=\"b7a0c05f\")."
        val answer = buildJsonObject {
            put("decision", "revise"); put("summary", "The summary.txt file contains an introductory line that was not present in the operator's stated result.")
            put("issues", buildJsonArray { add(issue) })
        }.toString()
        assertIs<FactCheck.Reading.CantCheck>(FactCheck.read(answer, run3Result, run3Evidence, setOf("Operator", "Reviewer")))
        // The ids alone are no new value either, without the omission words.
        assertFalse(FactCheck.concrete("The result by Operator (Agent 2ca97aa8) quotes \"Random thoughts from this week\" from block id=\"b7a0c05f\".", run3Result, run3Evidence, setOf("Operator")))
        // A wrong number is still a mismatch, also when it says "missing".
        val sales = "Total: \$4,450 for January to April."
        assertTrue(FactCheck.concrete("The total \"\$4,450\" is missing the March value: it should be \$4,540.", sales))
        assertTrue(FactCheck.concrete("The total \"\$4,450\" is wrong: 1200 + 980 + 1050 + 1310 = 4540.", sales))
    }

    @Test
    fun `a task used with the reviewer's open concerns says so in the Done block`() {
        val used = TaskRecord(
            id = TaskId("tsk_t1"), rootId = TaskId("obj"), parentId = TaskId("obj"), kind = TaskKind.WORK, title = "Process notes-dump.txt",
            instructions = "x", requestedBy = TaskRequester.Owner, status = TaskStatus.COMPLETED, result = "Done.", createdAt = 1, updatedAt = 1,
            statusDetail = "${ReviewSteps.STILL_CONCERNS}: summary.txt must be a concise summary",
            reviews = listOf(ReviewVerdict(AgentId("agt_r"), ReviewDecision.REVISE, "Not concise.", listOf("summary.txt must be a concise summary"), at = 2)),
        )
        val clean = used.copy(id = TaskId("tsk_t2"), title = "Write todo.txt", statusDetail = "Completed by Operator.", reviews = emptyList())
        val ledger = ChangeLedger()
        val block = DoneBlock.render(listOf(used, clean), { ledger }, emptyMap())
        assertTrue("- \"Process notes-dump.txt\": no files changed${DoneBlock.OPEN_CONCERNS}" in block, block)
        assertTrue("- \"Write todo.txt\": no files changed" in block && "Write todo.txt\": no files changed;" !in block, block)
        // That alone is worth the block (the owner reads it; no model reads it: 0 tokens).
        assertTrue(DoneBlock.render(listOf(used), { null }, emptyMap()).contains(DoneBlock.OPEN_CONCERNS))
    }

    // --- P11-4: an invented run command in the final answer ---

    @Test
    fun `an invented command for the app's tools is replaced by what happened`() {
        val answer = "*   **File:** `primes.js`\n*   **Execution Command:** `scripts_run_js --file primes.js`\n*   termux_run --project primes --command \"python main.py\"\n" +
            "Run it with scripts.run_js (file primes.js) in the app."
        val cleaned = InventedRuns.clean(answer)
        assertTrue("**Execution Command:** run in the app with scripts.run_js\n" in cleaned, cleaned)
        assertTrue("run in the app with termux.run" in cleaned && "--project" !in cleaned, cleaned)
        assertTrue(cleaned.endsWith("Run it with scripts.run_js (file primes.js) in the app."), "a plain mention is left as it is: $cleaned")
        assertEquals("node primes.js", InventedRuns.clean("node primes.js"))
    }

    // --- P11-5: small files whole, the share they leave goes to the cut ones ---

    @Test
    fun `a file just over its share is passed whole, and the budget holds`() = runBlocking {
        val ops = OperatorFixture()
        val summary = "Non-actionable content from notes-dump.txt:\n- Random thoughts and observations from the week\n- The new coffee place on 5th has a great oat latte\n" +
            "- Movie night was enjoyable, sarah particularly liked the ending\n- Work update: Q3 numbers exceeded expectations\n- Considering learning guitar in the future\n" +
            "- Weather has been unpredictable, alternating between cold and hot"
        assertEquals(368, summary.length, "run 3's file was 368 bytes")
        ops.put("todo.txt", "Call the dentist about the cleaning appt\nRenew car insurance before the 15th\nBuy mom a birthday present (she wants a scarf)\n" +
            "Clean out the gutters before it rains\nReturn library books - they're overdue\nSend passport renewal form\n")
        ops.put("summary.txt", "$summary\n")
        val three = WrittenFiles.excerpts(ops.workspace, listOf("todo.txt", "summary.txt"), WrittenFiles.ON_PHONE_CHARS)!!
        assertTrue(summary in three && "left out" !in three, three)
        assertTrue(three.length <= WrittenFiles.ON_PHONE_CHARS, "${three.length}")

        // Run 6: packing.md (679 bytes), plan.md (532) and food-cost.txt (275) on the phone.
        val packing = (listOf("# Mountain Trip Packing Checklist", "", "## Clothing") + List(8) { "- Clothing item $it" } + listOf("", "## Electronics") +
            List(5) { "- Gadget $it" } + listOf("", "## Personal Items") + List(5) { "- Personal $it" } + listOf("", "## Medications") + List(4) { "- Medicine $it" }).joinToString("\n")
        val plan = (listOf("# Weekend Mountain Trip Plan", "", "## Day 1", "### Morning") + List(6) { "- 0$it:00 - Day one activity number $it" } +
            listOf("## Day 2", "### Morning") + List(5) { "- 0$it:00 - Day two activity number $it" }).joinToString("\n")
        val food = "Food Cost Calculation\n\nPeople: 5 (owner + 4 friends)\nMeals per day: 3\nCost per meal: \$12\n\nTotal meals = 5 x 3 x 2 = 30 meals\nTotal cost = 30 x \$12 = \$360\n\nTotal food cost: \$360"
        ops.put("packing.md", packing); ops.put("plan.md", plan); ops.put("food-cost.txt", food)
        val six = WrittenFiles.excerpts(ops.workspace, listOf("packing.md", "plan.md", "food-cost.txt"), WrittenFiles.ON_PHONE_CHARS)!!
        assertTrue(food in six, "the small file whole: $six")
        assertTrue(six.length <= WrittenFiles.ON_PHONE_CHARS + 20, "${six.length}")
        val perFile = WrittenFiles.ON_PHONE_CHARS * 2 / 5
        // Three files: the room is all used, as before. Two files: what food-cost.txt leaves of its share goes to the long one.
        assertEquals(780, WrittenFiles.shares(listOf(packing, plan, food), 780, perFile).sum())
        val long = "$plan\n\n$packing"
        val shares = WrittenFiles.shares(listOf(long, food), 840, perFile)
        // Since preview13 (bench p12, P11-5 remainder) the one file to cut gets all the room food-cost.txt leaves.
        assertEquals(listOf(840 - food.length, food.length), shares)
        assertTrue(shares[0] > perFile, "$shares")
        // One large file alone gets the room, never more (BenchP12FixesTest).
        assertEquals(listOf(800), WrittenFiles.shares(listOf("x".repeat(5_000)), 800, 360))
        // Old against new, measured: the same three files.
        val oldShares = ReviewEvidence.share(listOf(long, food).map { minOf(it.length, perFile) }, 840)
        println("P11-5 an 881-character file + food-cost.txt, shares old $oldShares (sum ${oldShares.sum()}) -> new $shares (sum ${shares.sum()}); run 3 files: ${TokenEstimator.tokens(three)} tokens in all, within ${WrittenFiles.ON_PHONE_CHARS} characters")
    }

    // --- P11-6: a cancelled task's calls are counted on it ---

    @Test
    fun `a task cancelled in its run keeps the model calls and tokens it used`() = runTest {
        val team = TeamFixture(this).setUp()
        team.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("a", "Compare apps", listOf("comparison"))))) }
        team.script.work = { s ->
            if (s.request.messages.none { it.role == ChatRole.TOOL }) {
                ScriptStep.Calls(listOf(ToolCallRequest("x1", "no_such_tool", JsonObject(emptyMap()))), usage = com.aicontrolcenter.core.llm.TokenUsage(7_000, 400))
            } else awaitCancellation()
        }
        val objective = team.start()
        team.settle(MINUTE_MS)
        val compare = team.byTitle(objective.id, "Compare apps")
        team.orchestrator.cancel(objective.id)
        team.settle()
        val usage = team.tasks.get(compare.id)!!.usage
        assertEquals(TaskStatus.CANCELLED, team.tasks.get(compare.id)!!.status)
        assertEquals(2, usage.modelCalls, "the answered call and the one cut off: $usage")
        assertEquals(7_000L, usage.inputTokens)
        assertEquals(400L, usage.outputTokens)
    }
}
