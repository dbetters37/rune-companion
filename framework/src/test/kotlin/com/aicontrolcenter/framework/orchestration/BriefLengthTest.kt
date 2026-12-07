package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.tasks.ObjectiveOptions
import com.aicontrolcenter.core.tasks.TaskKind
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.llm.Simulator
import com.aicontrolcenter.framework.llm.TokenEstimator
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Plan item 12 (Tier B, shorter role protocols): the briefs of each kind, as the seeded starter team gets them on the
 * simulator, are measured in estimated tokens ([TokenEstimator]). The numbers before the change are pinned as the most
 * each may take: removing repeated sentences may only make them shorter. The test prints what it measured.
 */
class BriefLengthTest {

    @Test
    fun `the briefs of the seeded team take no more tokens than before the role protocols were shortened`() = runTest {
        val team = TeamFixture(this)
        val world = team.world
        world.providerManager.ensureBuiltIns()
        world.agentManager.ensureDefaults()
        world.memorySeeder.ensureDefaults()
        for (agent in world.agents.getAll()) world.agentManager.assignModel(agent.id, Simulator.MODEL_ID)
        val objective = team.start(OBJECTIVE, ObjectiveOptions(reviewResults = true, saveKnowledge = false))
        team.settle()
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)

        val measured = LinkedHashMap<String, Int>()
        for (task in team.tree(objective.id)) {
            val first = world.conversations.getEntries(task.conversationId ?: continue).first().message.text
            val kind = when (OrchestrationProtocol.markerIn(first)) {
                OrchestrationProtocol.PLAN -> "planning"
                OrchestrationProtocol.TASK -> "work"
                OrchestrationProtocol.REVIEW -> "review"
                OrchestrationProtocol.SYNTHESIS -> "synthesis"
                else -> continue
            }
            measured[kind] = maxOf(measured[kind] ?: 0, TokenEstimator.tokens(first))
        }
        println("Brief lengths of the seeded team, estimated tokens (most per kind): $measured")
        assertEquals(setOf("planning", "work", "review", "synthesis"), measured.keys, "every kind of brief was measured")
        for ((kind, most) in BEFORE) {
            assertTrue(measured.getValue(kind) <= most, "the $kind brief takes ${measured[kind]} tokens, more than the $most it took before")
        }
        assertTrue(team.tree(objective.id).any { it.kind == TaskKind.REVIEW }, "a review brief was written")
    }

    private companion object {
        const val OBJECTIVE = "Research this subject, compare available solutions, develop a plan, and organize the results into a document"

        /**
         * Measured on 90e1d70, before the change (most per kind, estimated tokens). The review brief took 602 then; it has
         * since grown on purpose, for every model: it shows the results the reviewed task was given to work from (a result
         * cannot be checked against what the reviewer never sees) and names the plan's other tasks, which are not the
         * reviewed task's job. Measured with both: 828. The planning brief took 667; it grew on purpose to 700 (5 December
         * 2026, the token saver): every Director now gets the on-phone rules for few tasks, one task where one agent can do
         * it all, no task that only prepares and review only where it matters. About 33 more tokens in one brief, against
         * a whole run, brief and review for every task the plan no longer has. The review brief took 830; an earlier
         * review in it now ends with what the fact-check pass found ("Fact check: no factual error found."): 837. The
         * planning brief grew on purpose to 731 (6 December 2026, objectives that finish honestly): one line on which code
         * can run here ("Nobody on the team can run code." for this team) and the rule to keep the owner's numbers and
         * facts as written (bench run 6 turned "4 friends" into "4 people"). About 31 more tokens, once per plan.
         * The synthesis brief took 881; it grew on purpose to 941 (6 December 2026): one rule that it says only what the results
         * show (never that code ran, a file was saved or anything was verified unless a result says so), and each result's
         * label says whether a reviewer approved it.
         * The planning brief grew on purpose to 740 on its own branch (WP-C, 7 December 2026): the team has a seventh agent, the
         * Coder, whose line in the team list takes about 37 tokens. Both together, measured on lb/int after the merge
         * (7 December 2026): 767.
         * Both grew on purpose after the preview9 bench re-run (7 December 2026, 0.6.0-preview10): the planning brief to 789 (the
         * owner-facts rule now also says who is counted, "the owner + 4 friends = 5 people", once per plan) and the synthesis
         * brief to 963 (one rule never to write placeholders such as "[item 1]" but to quote the files or name them). The
         * excerpts of files the team wrote are added only when it wrote some (none in this test's objective).
         */
        val BEFORE = mapOf("planning" to 789, "work" to 553, "review" to 840, "synthesis" to 963)
    }
}
