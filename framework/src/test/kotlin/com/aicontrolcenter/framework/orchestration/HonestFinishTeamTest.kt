package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.agents.AgentKind
import com.aicontrolcenter.core.agents.AgentProfile
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.operator.TermuxAvailability
import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.registry.ConnectionStatus
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.operator.OperatorFixture
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.planJson
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.task
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.titleOf
import com.aicontrolcenter.testkit.ScriptStep
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * "Objectives that finish honestly", on the real orchestrator with a scripted team: the proof check and its one
 * follow-up, tool-aware assignment and planning, the work brief's files, "Partly done" with the app's Done / Not done
 * block, and the one recovery of a task that failed for good.
 */
class HonestFinishTeamTest {

    private lateinit var ops: OperatorFixture
    private lateinit var filer: AgentProfile

    private suspend fun team(test: kotlinx.coroutines.test.TestScope): TeamFixture {
        val team = TeamFixture(test).setUp()
        // The workspace works on the test's dispatcher: virtual time cannot run out a tool's time limit while a file is written.
        ops = OperatorFixture(io = kotlin.coroutines.EmptyCoroutineContext).also { it.tools.values.forEach(team.world.toolRegistry::register) }
        team.world.settings.update { it.copy(operatorEnabled = true) }
        filer = tooled(team, "Filer", "workspace.write", "workspace.list", "workspace.read")
        return team
    }

    private suspend fun tooled(team: TeamFixture, name: String, vararg tools: String): AgentProfile {
        val agent = team.agent(name, AgentKind.SPECIALIST, setOf("writing", "file-management"), "Saves documents as files.")
        return agent.copy(toolIds = agent.toolIds + tools.map(::ToolId)).also { team.world.agents.upsert(it) }
    }

    private fun write(path: String, content: String = "Passport, charger, toothbrush.") =
        ScriptStep.Calls(listOf(ToolCallRequest("w_$path", "workspace_write", JsonObject(mapOf("path" to JsonPrimitive(path), "content" to JsonPrimitive(content))))))

    private fun isFollowUp(s: Seen) = "The app checked your work." in s.brief

    private val savePlan = planJson(listOf(task("s", "Save the packing list as packing.md", listOf("writing"), assignee = "Filer")))

    private suspend fun TeamFixture.logged(id: TaskId, title: String) = world.log.all.filter { (it.title == title || it.title.startsWith("$title: ")) && it.rootTaskId == id }

    // --- the proof check ---

    @Test
    fun `a claimed file that is missing gets ONE follow-up, and the result is used once it is there`() = runTest {
        val team = team(this)
        team.script.plan = { _, _ -> ScriptStep.Reply(savePlan) }
        team.script.work = { s ->
            when {
                team.script.afterTools(s) -> ScriptStep.Reply("Saved packing.md.")
                isFollowUp(s) -> write("packing.md")
                else -> ScriptStep.Reply("Saved packing.md.")
            }
        }
        val objective = team.start("Write a three-item packing list and save it as packing.md")
        team.settle()
        val saved = team.work(objective.id).single()
        assertEquals(TaskStatus.COMPLETED, saved.status, saved.error)
        assertEquals("Saved packing.md.", saved.result, "no note: the file is there now")
        assertTrue(ops.file("packing.md").exists())
        assertEquals(1, team.script.seen.count { isFollowUp(it) && !team.script.afterTools(it) }, "one follow-up")
        assertTrue(team.script.seen.single { isFollowUp(it) && !team.script.afterTools(it) }.brief.contains("- \"packing.md\" does not exist."))
        assertEquals(1, team.logged(objective.id, WorkSteps.PROOF_MISSED).size)
        // The app's block says what was written, from its own records.
        val result = team.objective(objective.id).result!!
        assertTrue(result.startsWith(DoneBlock.HEADER + "\nDone:\n- \"Save the packing list as packing.md\": files: packing.md"), result)
        assertTrue(result.endsWith(DoneBlock.SEPARATOR + "# Final\nAll done."), result)
    }

    @Test
    fun `a second miss is used, marked not verified, with no further follow-up`() = runTest {
        val team = team(this)
        team.script.plan = { _, _ -> ScriptStep.Reply(savePlan) }
        team.script.work = { ScriptStep.Reply("Saved packing.md.") }
        val objective = team.start("Write a three-item packing list and save it as packing.md")
        team.settle()
        val saved = team.work(objective.id).single()
        assertEquals(TaskStatus.COMPLETED, saved.status)
        assertEquals("Saved packing.md.\n\n[${ProofCheck.NOT_VERIFIED} \"packing.md\" does not exist.]", saved.result)
        assertTrue(saved.statusDetail!!.contains("not verified: \"packing.md\" does not exist"), saved.statusDetail)
        assertEquals(2, team.script.seenBy(OrchestrationProtocol.TASK).size, "the work and ONE follow-up: no loop")
        val objectiveNow = team.objective(objective.id)
        assertEquals(TaskStatus.COMPLETED, objectiveNow.status)
        assertTrue(objectiveNow.result!!.contains("- \"Save the packing list as packing.md\": ${DoneBlock.NOTHING_CHANGED}. Not verified: \"packing.md\" does not exist."), objectiveNow.result)
    }

    @Test
    fun `a result whose files are there is used at once, with no extra call`() = runTest {
        val team = team(this)
        team.script.plan = { _, _ -> ScriptStep.Reply(savePlan) }
        team.script.work = { s -> if (team.script.afterTools(s)) ScriptStep.Reply("Saved packing.md.") else write("packing.md") }
        val objective = team.start("Write a three-item packing list and save it as packing.md")
        team.settle()
        assertEquals("Saved packing.md.", team.work(objective.id).single().result)
        assertFalse(team.script.seen.any { isFollowUp(it) })
        assertTrue(team.logged(objective.id, WorkSteps.PROOF_MISSED).isEmpty())
    }

    @Test
    fun `an agent with no tool to fix it is not asked again, its result is marked at once`() = runTest {
        val team = team(this)
        team.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("w", "Write the notes", listOf("writing"), assignee = "Writer")))) }
        team.script.work = { ScriptStep.Reply("I saved notes.md.") }
        val objective = team.start()
        team.settle()
        val notes = team.work(objective.id).single()
        assertEquals(TaskStatus.COMPLETED, notes.status)
        assertTrue(notes.result!!.endsWith("[${ProofCheck.NOT_VERIFIED} \"notes.md\" was not saved by this task.]"), notes.result)
        assertFalse(team.script.seen.any { isFollowUp(it) })
    }

    // --- tool-aware planning and assignment ---

    @Test
    fun `file work named for an agent without file tools goes to one with them, and the log says so`() = runTest {
        val team = team(this)
        team.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("s", "Save the packing list as packing.md", listOf("writing"), assignee = "Writer")))) }
        team.script.work = { s -> if (team.script.afterTools(s)) ScriptStep.Reply("Saved packing.md.") else write("packing.md") }
        val objective = team.start("Write a three-item packing list and save it as packing.md")
        team.settle()
        assertEquals(filer.id, team.work(objective.id).single().assignee)
        val log = team.logged(objective.id, PlanningStep.ASSIGNEE_CHANGED).single()
        assertTrue(log.detail.startsWith("The plan named Writer for \"Save the packing list as packing.md\""), log.detail)
    }

    @Test
    fun `the plan brief says what each agent can do, which code can run, and to keep the owner's numbers`() = runTest {
        val team = team(this)
        val coder = tooled(team, "Coder", "workspace.read", "workspace.write", "scripts.run_js", "termux.run")
        ops.termux.availability = TermuxAvailability.NOT_INSTALLED
        team.start("Plan a dinner for 4 friends")
        team.settle()
        val brief = team.script.seenBy(OrchestrationProtocol.PLAN).first().brief
        assertTrue(brief.lines().any { it.startsWith("- Filer (") && " Can: files. " in it }, brief)
        assertTrue(brief.lines().any { it.startsWith("- ${coder.name} (") && " Can: files, run code. " in it }, brief)
        assertTrue(brief.lines().any { it.startsWith("- Writer (") && !it.contains("Can: ") }, "an agent with none of these says nothing")
        assertTrue("Code runs only as JavaScript (scripts_run_js), not Python, Node or shell." in brief, "Termux is not set up: not offered")
        assertTrue("- ${PlanTexts.OWNER_FACTS_RULE}" in brief)

        ops.termux.availability = TermuxAvailability.READY
        team.start("Count words in a file")
        team.settle()
        val ready = team.script.seenBy(OrchestrationProtocol.PLAN).last().brief
        assertTrue("or as Python, Node or shell in Termux (termux_run)." in ready, ready)
    }

    // --- the work brief's files ---

    @Test
    fun `a later task's brief lists the files earlier tasks wrote and what the workspace holds`() = runTest {
        val team = team(this)
        ops.file("old.txt").writeText("hello")
        team.script.plan = { _, _ ->
            ScriptStep.Reply(
                planJson(
                    listOf(
                        task("s", "Save the packing list as packing.md", listOf("writing"), assignee = "Filer"),
                        task("c", "Check the packing list file", listOf("writing"), assignee = "Filer", dependsOn = listOf("s")),
                    ),
                ),
            )
        }
        team.script.work = { s ->
            when {
                team.script.afterTools(s) -> ScriptStep.Reply("Saved packing.md.")
                titleOf(s.brief).startsWith("Save") -> write("packing.md")
                else -> ScriptStep.Reply("It is fine.")
            }
        }
        val objective = team.start("Write a packing list and save it as packing.md")
        team.settle()
        val check = team.script.seenBy(OrchestrationProtocol.TASK).single { titleOf(it.brief) == "Check the packing list file" }.brief
        val files = check.substringAfter(PlanTexts.H_FILES + "\n").substringBefore("\n\n")
        assertEquals(
            listOf(PlanTexts.FILES_INTRO, "- \"packing.md\": written by \"Save the packing list as packing.md\"", "- \"old.txt\" (5 bytes)"),
            files.lines(),
        )
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
    }

    @Test
    fun `the files list stays short however many and however long the names are`() = runTest {
        // Review of 7 December 2026: up to 20 lines of names of any length, about 700 tokens in every later brief.
        val team = team(this)
        val long = "a-very-long-folder-name-that-goes-on/" + "and-on-".repeat(12)
        (1..30).forEach { ops.put("$long/file-$it.txt".replace("//", "/"), "x") }
        (1..30).forEach { ops.put("top-level-notes-file-number-$it-with-a-long-descriptive-name.md", "x") }
        team.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("c", "Tidy the workspace", listOf("writing"), assignee = "Filer")))) }
        team.script.work = { ScriptStep.Reply("It is tidy.") }
        team.start("Tidy the workspace")
        team.settle()
        val brief = team.script.seenBy(OrchestrationProtocol.TASK).first().brief
        val files = brief.substringAfter(PlanTexts.H_FILES + "\n").substringBefore("\n\n")
        assertTrue(files.lines().size <= PlanTexts.MAX_FILE_LINES + 1, files)
        val tokens = com.aicontrolcenter.framework.llm.TokenEstimator.tokens(PlanTexts.H_FILES + "\n" + files)
        println("Files section of a full workspace, estimated tokens: $tokens")
        assertTrue(tokens <= 250, "the files section takes $tokens tokens")
    }

    @Test
    fun `pausing an objective, and its end, tell the operator hooks, so its Termux jobs are stopped`() = runTest {
        val team = TeamFixture(this).setUp()
        team.script.work = { awaitCancellation() }
        val objective = team.start()
        team.settle(TeamFixture.MINUTE_MS)
        team.orchestrator.pause(objective.id)
        team.settle(TeamFixture.MINUTE_MS)
        assertTrue(objective.id.value to false in team.world.stoppedObjectives, team.world.stoppedObjectives.toString())
        team.orchestrator.cancel(objective.id)
        team.settle()
        assertTrue(objective.id.value to true in team.world.stoppedObjectives, team.world.stoppedObjectives.toString())
        assertTrue(team.world.stoppedObjectives.all { it.first == objective.id.value }, "only root tasks are reported")
    }

    // --- the objective's outcome ---

    @Test
    fun `an objective where not every task completed is partly done, with the app's block first`() = runTest {
        val team = TeamFixture(this) { copy(maxTaskAttempts = 1) }.setUp()
        team.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("a", "Find apps", listOf("research")), task("b", "Compare apps", listOf("comparison"))))) }
        team.script.work = { s -> if (s.agent == "Researcher") ScriptStep.Reply(" ") else ScriptStep.Reply("Compared.") }
        val objective = team.start()
        team.settle()
        val ended = team.objective(objective.id)
        assertEquals(TaskStatus.COMPLETED, ended.status, "the stored status stays as it was")
        assertEquals("Partly done: 1 of 2 tasks completed.", ended.statusDetail)
        assertEquals(
            DoneBlock.HEADER + "\nDone:\n- \"Compare apps\": ${DoneBlock.NOTHING_CHANGED}\nNot done:\n- \"Find apps\" failed: Researcher returned an empty answer." + DoneBlock.SEPARATOR + "# Final\nAll done.",
            ended.result,
        )
        val announced = team.messages(objective.id).last { it.body.startsWith("Final result ready") }
        assertTrue(announced.body.startsWith("Final result ready (partly done, 1 of 2 tasks)"), announced.body)
    }

    // --- recovery ---

    @Test
    fun `a task that failed for good is done another way once, and what waited for it waits for the new task`() = runTest {
        val team = TeamFixture(this) { copy(maxTaskAttempts = 1) }.setUp()
        team.script.plan = { _, _ ->
            ScriptStep.Reply(planJson(listOf(task("a", "Find apps", listOf("research")), task("b", "Compare apps", listOf("comparison"), dependsOn = listOf("a")))))
        }
        team.script.recover = { ScriptStep.Reply(planJson(listOf(task("r", "Find apps from the store charts", listOf("analysis"), assignee = "Analyst")))) }
        team.script.work = { s -> if (s.agent == "Researcher") ScriptStep.Reply(" ") else ScriptStep.Reply("Result of ${s.agent}: ${titleOf(s.brief)}") }
        val objective = team.start()
        team.settle()

        val recovery = team.script.recoveries().single()
        assertEquals("Director", recovery.agent)
        assertTrue(PlanTexts.H_FAILED in recovery.brief && "Find apps" in recovery.brief && "empty answer" in recovery.brief, recovery.brief)
        val find = team.byTitle(objective.id, "Find apps")
        val replacement = team.byTitle(objective.id, "Find apps from the store charts")
        assertEquals(PlanningStep.replacementId(find.id, 1), replacement.id)
        assertEquals(TaskStatus.COMPLETED, replacement.status)
        val compare = team.byTitle(objective.id, "Compare apps")
        assertEquals(listOf(replacement.id), compare.dependsOn)
        assertEquals(TaskStatus.COMPLETED, compare.status)
        val ended = team.objective(objective.id)
        assertEquals("Completed: 2 of 2 tasks produced results.", ended.statusDetail, "the failed task counts as its replacement")
        assertTrue(ended.result!!.contains("- \"Find apps\" failed: Researcher returned an empty answer; replaced by \"Find apps from the store charts\"."), ended.result)
        assertTrue(team.messages(objective.id).single { it.id == PlanningStep.recoveryId(find.id) }.body.contains("Done another way instead:"))
    }

    @Test
    fun `a replacement that fails the same way is not recovered again, and the Director is not asked`() = runTest {
        val team = TeamFixture(this) { copy(maxTaskAttempts = 1) }.setUp()
        team.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("a", "Find apps", listOf("research"))))) }
        team.script.recover = { ScriptStep.Reply(planJson(listOf(task("r", "Find apps again", listOf("research"), assignee = "Researcher")))) }
        team.script.work = { ScriptStep.Reply(" ") }
        val objective = team.start()
        team.settle()
        assertEquals(1, team.script.recoveries().size)
        val replacement = team.byTitle(objective.id, "Find apps again")
        assertEquals(TaskStatus.FAILED, replacement.status)
        val record = team.messages(objective.id).single { it.id == PlanningStep.recoveryId(replacement.id) }
        assertTrue(record.body.endsWith("Not tried another way: it was already the other way of doing a failed task."), record.body)
        assertEquals(TaskStatus.FAILED, team.objective(objective.id).status)
    }

    @Test
    fun `a replacement that fails in other words is not recovered again either`() = runTest {
        // Review of 7 December 2026: a replacement that failed differently got its own replacement, and so on.
        val team = TeamFixture(this) { copy(maxTaskAttempts = 1) }.setUp()
        team.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("a", "Find apps", listOf("research"))))) }
        team.script.recover = { ScriptStep.Reply(planJson(listOf(task("r", "Find apps from the charts", listOf("analysis"), assignee = "Analyst")))) }
        team.script.work = { ScriptStep.Reply(" ") } // "Researcher returned ...", then "Analyst returned ..."
        val objective = team.start()
        team.settle()
        assertEquals(1, team.script.recoveries().size, "only the original task was done another way")
        val replacement = team.byTitle(objective.id, "Find apps from the charts")
        assertEquals(TaskStatus.FAILED, replacement.status)
        val record = team.messages(objective.id).single { it.id == PlanningStep.recoveryId(replacement.id) }
        assertTrue(record.body.endsWith("Not tried another way: it was already the other way of doing a failed task."), record.body)
    }

    @Test
    fun `a Director whose provider is not answering is waited for before a failed task is done another way`() = runTest {
        val team = TeamFixture(this) { copy(maxTaskAttempts = 1) }.setUp()
        val provider = team.model.providerId
        // The Researcher works on a model of its own; the Director's provider stops answering just as the task fails.
        val own = team.world.provider(
            com.aicontrolcenter.testkit.FakeProviderAdapter(
                client = com.aicontrolcenter.testkit.ScriptedLlmClient { _, _ ->
                    team.world.providers.upsert(team.world.providers.get(provider)!!.copy(status = ConnectionStatus.OFFLINE, statusMessage = "Not answering"))
                    ScriptStep.Reply(" ")
                },
            ),
            baseUrl = "http://127.0.0.1:11434/v1", name = "Ollama",
        )
        val ownModel = team.world.model(own, capabilities = com.aicontrolcenter.core.registry.ModelCapabilities(toolCalling = true))
        team.world.agents.upsert(team.researcher.copy(modelId = ownModel.id))
        team.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("a", "Find apps", listOf("research"), assignee = "Researcher")))) }
        team.script.recover = { ScriptStep.Reply(planJson(listOf(task("r", "Find apps from the charts", listOf("analysis"), assignee = "Analyst")))) }
        team.script.work = { s -> ScriptStep.Reply("Result of ${s.agent}") }
        val objective = team.start()
        team.settle(10_000)
        assertTrue(team.script.recoveries().isEmpty())
        assertEquals(TaskStatus.RUNNING, team.objective(objective.id).status, "no give-up for good over a short outage")
        team.rechecks.answer = { id ->
            team.world.providers.upsert(team.world.providers.get(id)!!.copy(status = ConnectionStatus.ONLINE, statusMessage = null))
            ConnectionStatus.ONLINE
        }
        team.pass(30_000)
        team.settle()
        assertEquals(1, team.script.recoveries().size)
        assertEquals(TaskStatus.COMPLETED, team.byTitle(objective.id, "Find apps from the charts").status)
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
    }

    @Test
    fun `a task whose model could not answer, or that the owner stopped, gets no recovery`() = runTest {
        val team = TeamFixture(this) { copy(maxTaskAttempts = 1) }.setUp()
        team.script.work = { awaitCancellation() }
        val objective = team.start()
        team.settle(TeamFixture.MINUTE_MS)
        team.orchestrator.cancel(objective.id)
        team.settle()
        assertTrue(team.script.recoveries().isEmpty())
    }
}
