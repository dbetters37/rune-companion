package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.tasks.MessageType
import com.aicontrolcenter.core.tasks.ObjectivePauses
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.planJson
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.task
import com.aicontrolcenter.testkit.FakeProviderAdapter
import com.aicontrolcenter.testkit.ScriptStep
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The owner's decision of 5 December 2026: no count or time limit ends work for any team. What still stops it: Stop,
 * Pause and Cancel, today's money limit, and the stuck guard. When Local-only blocks a team elsewhere, the objective
 * says so once, at the top, and uses no attempt.
 */
class NoLimitsTest {

    /** Moves every agent but the Director (when [keepDirector]) to a model that sends data off the phone. */
    private suspend fun TeamFixture.teamElsewhere(keepDirector: Boolean) {
        val cloud = world.model(world.provider(FakeProviderAdapter(client = script.client), baseUrl = "https://api.example.com/v1"), capabilities = model.capabilities)
        for (agent in listOf(director, researcher, analyst, writer, reviewer)) {
            if (keepDirector && agent.id == director.id) continue
            world.agents.upsert(world.agents.get(agent.id)!!.copy(modelId = cloud.id))
        }
    }

    @Test
    fun `local-only with the team elsewhere refuses a new objective at once, saying what to do`() = runTest {
        val team = TeamFixture(this) { copy(localOnlyMode = true) }.setUp()
        team.teamElsewhere(keepDirector = false)

        val refused = assertFailsWith<IllegalStateException> { team.start() }
        assertTrue("Turn off Local-only in Settings, or use your on-phone team" in refused.message.orEmpty(), refused.message)
        assertTrue(team.script.seen.isEmpty(), "no model was called")
    }

    @Test
    fun `local-only switched on while a team elsewhere works pauses once at the top and uses no attempt`() = runTest {
        val team = TeamFixture(this).setUp()
        team.teamElsewhere(keepDirector = false)
        team.script.plan = { _, _ ->
            // The owner switches Local-only on while the Director plans.
            team.world.settings.update { it.copy(localOnlyMode = true) }
            ScriptStep.Reply(planJson(listOf(task("a", "Find apps", listOf("research")))))
        }

        val objective = team.start()
        team.settle()
        team.settle()

        val paused = team.objective(objective.id)
        assertEquals(TaskStatus.PAUSED, paused.status)
        assertEquals(ObjectivePauses.LOCAL_ONLY_TEXT, paused.statusDetail)
        assertTrue("Turn off Local-only in Settings, or use your on-phone team" in paused.statusDetail!!)
        assertEquals(1, team.messagesOf(objective.id, MessageType.STATUS).count { it.body == ObjectivePauses.LOCAL_ONLY_TEXT }, "said once")
        val work = team.work(objective.id).single()
        assertEquals(0, work.attempt, "no attempt is used")
        assertTrue(team.script.seenBy(OrchestrationProtocol.TASK).isEmpty(), "the specialist's model was never called")

        // Local-only off again: the same objective goes on from where it was, and completes.
        team.world.settings.update { it.copy(localOnlyMode = false) }
        team.settle(TeamFixture.MINUTE_MS)
        team.orchestrator.resume(objective.id)
        team.settle()
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
        assertEquals(TaskStatus.COMPLETED, team.work(objective.id).single().status)
        assertEquals(1, team.script.seenBy(OrchestrationProtocol.TASK).size, "the task ran once, after the pause")
    }

    @Test
    fun `an old low task, message and time setting is not read and a long objective runs to its end`() = runTest {
        val team = TeamFixture(this) {
            copy(
                maxTasksPerObjective = 1, maxMessagesPerObjective = 3, maxModelCallsPerTask = 1, maxToolCallsPerTask = 1,
                maxRevisionRounds = 0, maxTaskAttempts = 1, taskTimeoutMinutes = 1, objectiveTimeoutMinutes = 1, maxDelegationDepth = 1,
            )
        }.setUp()
        team.script.plan = { _, _ ->
            ScriptStep.Reply(planJson(listOf(task("a", "Find apps", listOf("research")), task("b", "Compare apps", listOf("comparison")), task("c", "Write notes", listOf("writing")))))
        }
        team.script.work = { s ->
            kotlinx.coroutines.delay(30 * TeamFixture.MINUTE_MS)
            ScriptStep.Reply("Done: ${TeamScript.titleOf(s.brief)}")
        }

        val objective = team.start()
        assertNull(team.objective(objective.id).deadlineAt, "no time limit")
        team.settle()

        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
        assertEquals(3, team.work(objective.id).count { it.status == TaskStatus.COMPLETED })
    }
}
