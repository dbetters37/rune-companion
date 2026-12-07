package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.agents.AgentKind
import com.aicontrolcenter.core.agents.AgentProfile
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.operator.TermuxAvailability
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.agents.AgentTemplates
import com.aicontrolcenter.framework.operator.OperatorFixture
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.planJson
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.task
import com.aicontrolcenter.testkit.ScriptStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The four packages of 7 December 2026 working together on the real orchestrator (integration on lb/int): code work goes
 * to the Coder (C) because it can run code (A); its file and its JavaScript run are in the app's record (A), which the
 * proof check reads and the reviewer sees with the file itself (R); Termux that is not set up is neither planned for nor
 * offered; and the app's Done block stands above the final document.
 */
class PackagesConnectedTest {

    private lateinit var ops: OperatorFixture

    private suspend fun team(test: kotlinx.coroutines.test.TestScope): Pair<TeamFixture, AgentProfile> {
        ops = OperatorFixture(io = kotlin.coroutines.EmptyCoroutineContext)
        // The reviewers read the same workspace the agents write to, as in the app.
        val team = TeamFixture(test, ops.workspace) { this }.setUp()
        ops.tools.values.filter { it.spec.id.value != "scripts.run_js" }.forEach(team.world.toolRegistry::register)
        team.world.settings.update { it.copy(operatorEnabled = true) }
        ops.termux.availability = TermuxAvailability.NOT_INSTALLED
        // The JavaScript sandbox measures wall-clock time and cannot run on this test's virtual clock (it is tested on real
        // threads in JsFileAndTestsTest): here run_js answers as the sandbox does for a clean run, with exit code 0.
        val js = ops.tools.getValue("scripts.run_js")
        team.world.toolRegistry.register(object : com.aicontrolcenter.core.tools.Tool {
            override val spec = js.spec
            override suspend fun execute(arguments: JsonObject, context: com.aicontrolcenter.core.tools.ToolContext) =
                com.aicontrolcenter.core.tools.ToolOutcome.success("Result: 3\n--- console ---\n3", JsonObject(mapOf("exitCode" to JsonPrimitive(0))))
        })
        val coder = team.agent("Coder", AgentKind.SPECIALIST, setOf("coding", "debugging", "scripting", "testing"), "Writes programs, runs them and fixes them until they work.")
            .let { it.copy(toolIds = it.toolIds + AgentTemplates.coderToolIds) }
            .also { team.world.agents.upsert(it) }
        return team to coder
    }

    private fun call(id: String, function: String, vararg args: Pair<String, String>) =
        ScriptStep.Calls(listOf(ToolCallRequest(id, function, JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v) }))))

    @Test
    fun `code work goes to the Coder, its run feeds the proof check and the review, and the Done block comes first`() = runTest {
        val (team, coder) = team(this)
        // "writing" would pick the Writer by skill; the task is code work, and only the Coder can run code.
        team.script.plan = { _, _ ->
            ScriptStep.Reply(planJson(listOf(task("c", "Write a script count.js that counts the words and run it", listOf("writing"), needsReview = true))))
        }
        team.script.work = { s ->
            when (s.request.messages.count { it.role == ChatRole.TOOL }) {
                0 -> call("w1", "workspace_write", "path" to "count.js", "content" to "var words = 'red green blue'.split(' ');\nconsole.log(words.length);\nwords.length")
                1 -> call("r1", "scripts_run_js", "file" to "count.js")
                else -> ScriptStep.Reply("Saved count.js and ran it: it prints 3.")
            }
        }
        val objective = team.start("Write a small script that counts the words in a sentence and run it")
        team.settle()

        val plan = team.script.seenBy(OrchestrationProtocol.PLAN).first().brief
        assertTrue("Code runs only as JavaScript (scripts_run_js), not Python, Node or shell." in plan, "Termux is not set up: $plan")
        assertTrue(plan.lines().any { it.startsWith("- Coder (") && " Can: files, run code. " in it }, plan)

        val work = team.work(objective.id).single()
        assertEquals(coder.id, work.assignee, "code work goes to the agent that can run code")
        assertEquals(TaskStatus.COMPLETED, work.status, work.statusDetail)
        assertEquals("Saved count.js and ran it: it prints 3.", work.result, "the proof check found the file and a clean run: no note")
        assertFalse(team.script.seen.any { "The app checked your work." in it.brief }, "no proof follow-up")

        val firstCall = team.script.seen.first { it.agent == "Coder" }.request.tools.map { it.name }
        assertTrue("scripts_run_js" in firstCall && "workspace_edit" in firstCall, firstCall.toString())
        assertFalse("termux_run" in firstCall, "Termux that is not set up is not offered: $firstCall")

        val review = team.script.seenBy(OrchestrationProtocol.REVIEW).first().brief
        assertTrue(BriefWriter.H_EVIDENCE in review && "--- count.js (" in review && "red green blue" in review, review)
        assertTrue(
            "${ReviewEvidence.H_ACTIONS} wrote count.js; ran code 1 time; the last run (scripts.run_js, file count.js) ended with exit code 0, after the last change to a code file; count.js ran cleanly with scripts.run_js" in review,
            review,
        )

        val result = team.objective(objective.id).result!!
        assertTrue(result.startsWith(DoneBlock.HEADER), result)
        assertTrue("files: count.js; ran code 1 time (last run OK); count.js ran cleanly with scripts.run_js" in result, result)
        assertTrue(result.endsWith(DoneBlock.SEPARATOR + "# Final\nAll done."), result)
    }

    @Test
    fun `with Termux set up the plan says so and the Coder is offered it`() = runTest {
        val (team, _) = team(this)
        ops.termux.availability = TermuxAvailability.READY
        team.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("c", "Write a script count.py and run it", listOf("coding"))))) }
        team.script.work = { ScriptStep.Reply("Done.") }
        team.start("Count words with Python")
        team.settle()
        assertTrue("or as Python, Node or shell in Termux (termux_run)." in team.script.seenBy(OrchestrationProtocol.PLAN).first().brief)
        assertTrue("termux_run" in team.script.seen.first { it.agent == "Coder" }.request.tools.map { it.name })
    }

    @Test
    fun `a background job that has not ended is not a clean run`() {
        val ledger = ChangeLedger("t")
        val spec = OperatorFixture().tools.getValue("termux.run").spec
        fun execution(data: JsonObject) = com.aicontrolcenter.framework.tools.ToolExecution(
            ToolCallRequest("j", spec.functionName, JsonObject(emptyMap())), spec,
            com.aicontrolcenter.core.tools.ToolOutcome.success("Started the background job.", data),
            com.aicontrolcenter.framework.tools.ToolCallEnd.OK, durationMs = 1,
        )
        ledger.record(execution(JsonObject(mapOf("job" to JsonPrimitive("j1"), "running" to JsonPrimitive(true)))), 1)
        assertFalse(ledger.ranAfterLastChange(), "still running")
        assertTrue(ledger.runLine()!!.endsWith("(termux.run) had not ended"), ledger.runLine())
        ledger.record(execution(JsonObject(mapOf("job" to JsonPrimitive("j1"), "exitCode" to JsonPrimitive(0)))), 2)
        assertTrue(ledger.ranAfterLastChange(), "it ended with exit code 0")
    }
}
