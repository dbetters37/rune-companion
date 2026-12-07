package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.registry.ModelCapabilities
import com.aicontrolcenter.core.tasks.ObjectiveOptions
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.agents.AgentTemplates
import com.aicontrolcenter.framework.agents.Announcements
import com.aicontrolcenter.framework.agents.ToolMenu
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.planJson
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.task
import com.aicontrolcenter.testkit.ScriptStep
import com.aicontrolcenter.testkit.ScriptedLlmClient
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A task's work runs as WP-B set it up: the tool families the task's words need are offered from the first call, and a reply
 * that only announces the work gets one turn to do it. Steps that only answer from their brief (plans, reviews, the final
 * document, a teammate's answer) get neither.
 */
class WorkStepRunsTest {

    @Test
    fun `the Operator's work on a file task offers the workspace tools on its first call, and an announcement gets one follow-up`() = runTest {
        val team = TeamFixture(this).setUp()
        // Tool calls on the test's own clock: the proof check lists the workspace through the agent's own workspace_list.
        val operatorTools = com.aicontrolcenter.framework.operator.OperatorFixture(io = kotlin.coroutines.EmptyCoroutineContext)
        operatorTools.tools.values.forEach(team.world.toolRegistry::register)
        team.world.grants.insert(
            com.aicontrolcenter.core.operator.PermissionGrant(
                com.aicontrolcenter.core.GrantId("grt_ws"), team.researcher.id,
                com.aicontrolcenter.core.operator.OperatorCapabilities.WORKSPACE_WRITE,
                scope = com.aicontrolcenter.core.operator.GrantScope.ALWAYS, grantedAt = 1,
            ),
        )
        val seen = ArrayList<com.aicontrolcenter.core.llm.ChatRequest>()
        val worker = ScriptedLlmClient { request, _ ->
            seen += request
            val last = request.messages.last()
            when {
                // The follow-up does the work with its tools (WP-A's proof check then finds the file saved).
                last.role == ChatRole.USER && last.text == Announcements.ANNOUNCED -> ScriptStep.Calls(
                    listOf(com.aicontrolcenter.core.llm.ToolCallRequest("w1", "workspace_write", com.aicontrolcenter.framework.operator.OperatorFixture.json("path" to "packing.md", "content" to "Socks.\n"))),
                )
                last.role == ChatRole.TOOL -> ScriptStep.Reply("Saved the packing list as packing.md.")
                else -> ScriptStep.Reply("I will now save the list to packing.md.")
            }
        }
        val model = team.world.serve(worker, ModelCapabilities(toolCalling = true, jsonOutput = true))
        team.world.agents.upsert(team.researcher.copy(modelId = model.id, toolIds = team.researcher.toolIds + AgentTemplates.operatorToolIds))
        team.script.plan = { _, _ ->
            ScriptStep.Reply(planJson(listOf(task("t", "Save a packing list as packing.md", listOf("research"), assignee = "Researcher"))))
        }

        val objective = team.start("Make a packing list in packing.md", ObjectiveOptions(reviewResults = false))
        team.settle()

        val work = team.work(objective.id).single()
        assertEquals(TaskStatus.COMPLETED, work.status, work.statusDetail)
        assertEquals("Saved the packing list as packing.md.", work.result)
        assertEquals(3, seen.size, "the announcement, then the follow-up's write and its answer")
        assertEquals("Socks.\n", operatorTools.file("packing.md").readText())
        val first = seen.first().tools.map { it.name }
        assertTrue(ToolMenu.FUNCTION_NAME in first, "a menu, as the Operator's tools are many: $first")
        assertTrue("workspace_write" in first && "workspace_read" in first, "workspace offered from the first call: $first")
        assertFalse("screen_read" in first, "the rest stays behind the menu")
    }

    @Test
    fun `steps that only answer from their brief get no follow-up`() = runTest {
        val team = TeamFixture(this).setUp()
        team.script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("t", "Find three note apps", listOf("research"))))) }
        team.script.synthesis = { ScriptStep.Reply("I will now write the final summary.") }

        val objective = team.start(options = ObjectiveOptions(reviewResults = false))
        team.settle()

        assertTrue("I will now write the final summary." in team.objective(objective.id).result.orEmpty(), team.objective(objective.id).result)
        assertEquals(1, team.script.seenBy(OrchestrationProtocol.SYNTHESIS).size, "one synthesis call, no follow-up")
        assertTrue(team.script.seen.none { it.marker == null && it.brief == Announcements.ANNOUNCED })
    }

    @Test
    fun `needed families come from the task's own title, instructions and criteria`() {
        val now = 1L
        val record = com.aicontrolcenter.core.tasks.TaskRecord(
            id = com.aicontrolcenter.core.TaskId("t"), rootId = com.aicontrolcenter.core.TaskId("o"), kind = com.aicontrolcenter.core.tasks.TaskKind.WORK,
            title = "Totals", instructions = "Add up the numbers.", completionCriteria = listOf("report.txt holds the total"),
            requestedBy = com.aicontrolcenter.core.tasks.TaskRequester.Owner, status = TaskStatus.QUEUED, createdAt = now, updatedAt = now,
        )
        assertEquals(listOf("workspace"), StepRunner.neededFamilies(record))
        assertEquals(emptyList(), StepRunner.neededFamilies(record.copy(completionCriteria = emptyList())))
    }
}
