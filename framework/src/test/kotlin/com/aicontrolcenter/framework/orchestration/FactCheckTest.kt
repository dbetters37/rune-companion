package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.tasks.ReviewDecision
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.planJson
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.task
import com.aicontrolcenter.framework.orchestration.TeamScript.Companion.verdict
import com.aicontrolcenter.testkit.LocalBrainSamples
import com.aicontrolcenter.testkit.ScriptStep
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The fact-check pass (5 December 2026): after the criteria review, a result that states facts is checked a second time
 * for its facts only. It passes only when both passes approve, and the issues of both go back in one revision.
 */
class FactCheckTest {

    private fun TeamFixture.reviewedTask(first: String, revised: String = "Paris is the capital of France; it has about 2.1 million people.") {
        script.plan = { _, _ -> ScriptStep.Reply(planJson(listOf(task("r", "Name the capital of France", listOf("research"), needsReview = true, assignee = "Researcher")))) }
        script.work = { s -> ScriptStep.Reply(if (BriefWriter.H_REVISION in s.brief) revised else first) }
    }

    @Test
    fun `a result that states facts is reviewed twice, and a factual error the criteria review missed goes back for revision`() = runTest {
        val team = TeamFixture(this).setUp()
        team.reviewedTask("Paris is the capital of Spain; it has about 2.1 million people.")
        var factRound = 0
        team.script.factCheck = {
            ScriptStep.Reply(
                if (factRound++ == 0) verdict("revise", "One statement is wrong.", "\"capital of Spain\": Paris is the capital of France.")
                else verdict("approved", "No factual error found."),
            )
        }
        val objective = team.start()
        team.settle()

        val work = team.work(objective.id).single()
        assertEquals(TaskStatus.COMPLETED, work.status, work.statusDetail)
        assertEquals(1, work.revisionRound, "one revision")
        val (first, second) = work.reviews
        assertEquals(ReviewDecision.REVISE, first.decision, "the criteria review approved; the fact check did not")
        assertEquals(listOf("${FactCheck.FACT_ISSUE} \"capital of Spain\": Paris is the capital of France."), first.issues)
        assertEquals(ReviewDecision.APPROVED, second.decision)
        assertTrue(FactCheck.FACTS_HOLD in second.summary, second.summary)

        val checks = team.script.seenBy(OrchestrationProtocol.FACT_CHECK)
        assertEquals(2, checks.size)
        val brief = checks.first().brief
        assertTrue(BriefWriter.FACT_CHECK_RULE in brief && BriefWriter.FACT_CHECK_ANSWER in brief, brief)
        assertTrue("Paris is the capital of Spain" in brief, "the result is in the brief")
        assertEquals(emptyList(), checks.first().request.tools)
        assertTrue(checks.first().request.jsonOutput)
        assertEquals("Reviewer", checks.first().agent, "the same reviewer does both passes")
        val revision = team.script.seenBy(OrchestrationProtocol.TASK).last().brief
        assertTrue("Paris is the capital of France" in revision && BriefWriter.H_REVISION in revision, revision)
        assertTrue(team.world.log.all.any { it.title.startsWith("Fact check started") }, "the pass is in the log")
    }

    @Test
    fun `the issues of both passes go back in one revision`() = runTest {
        val team = TeamFixture(this).setUp()
        team.reviewedTask("Paris is the capital of Spain.")
        var round = 0
        team.script.review = { ScriptStep.Reply(if (round++ == 0) verdict("revise", "Population missing.", "Give the population.") else verdict("approved", "Fine.")) }
        var factRound = 0
        team.script.factCheck = { ScriptStep.Reply(if (factRound++ == 0) verdict("revise", "Wrong.", "Paris is in France.") else verdict("approved", "OK.")) }
        val objective = team.start()
        team.settle()

        val work = team.work(objective.id).single()
        assertEquals(1, work.revisionRound, "one revision for both")
        assertEquals(listOf("Give the population.", "${FactCheck.FACT_ISSUE} Paris is in France."), work.reviews.first().issues)
        val revision = team.script.seenBy(OrchestrationProtocol.TASK).last().brief
        assertTrue("Give the population." in revision && "Paris is in France." in revision, revision)
        assertEquals(TaskStatus.COMPLETED, work.status)
    }

    @Test
    fun `a result without facts, and a rejected one, get no fact check`() = runTest {
        val team = TeamFixture(this).setUp()
        team.reviewedTask("saved the list as packing.md, as asked.")
        val objective = team.start()
        team.settle()
        assertEquals(TaskStatus.COMPLETED, team.work(objective.id).single().status)
        assertEquals(0, team.script.seenBy(OrchestrationProtocol.FACT_CHECK).size)

        val rejecting = TeamFixture(this).setUp()
        rejecting.reviewedTask("Berlin has 3.7 million people.", revised = "Berlin has 3.7 million people.")
        var round = 0
        rejecting.script.review = { ScriptStep.Reply(if (round++ == 0) verdict("rejected", "About Berlin, not Paris.") else verdict("approved", "Fine.")) }
        rejecting.start()
        rejecting.settle()
        assertEquals(1, rejecting.script.seenBy(OrchestrationProtocol.FACT_CHECK).size, "only the new attempt, which the criteria review let through, is fact-checked")
    }

    @Test
    fun `on the phone the checker does both passes, as a JSON call without tools`() = runTest {
        val team = TeamFixture(this).setUp()
        val worker = team.world.serveOnPhone(team.script.client, LocalBrainSamples.worker)
        val checker = team.world.serveOnPhone(team.script.client, LocalBrainSamples.checker)
        for (agent in listOf(team.director, team.researcher, team.analyst, team.writer, team.reviewer)) {
            team.world.agents.upsert(agent.copy(modelId = if (agent.id == team.reviewer.id) checker.id else worker.id))
        }
        team.reviewedTask("Paris is the capital of France.")
        val objective = team.start()
        team.settle()
        assertEquals(TaskStatus.COMPLETED, team.objective(objective.id).status)
        val review = team.script.seenBy(OrchestrationProtocol.REVIEW).single().request
        val facts = team.script.seenBy(OrchestrationProtocol.FACT_CHECK).single().request
        assertEquals(LocalBrainSamples.checker.id.value, review.model)
        assertEquals(review.model, facts.model, "the same checker model")
        assertEquals(emptyList(), facts.tools)
        assertTrue(facts.jsonOutput, "a JSON call without tools: the on-phone provider gives it the structured thinking budget (512)")
    }

    @Test
    fun `a fact check that cannot be read or done leaves the criteria review to decide, and says so`() = runTest {
        val team = TeamFixture(this).setUp()
        team.reviewedTask("Paris is the capital of France.")
        team.script.factCheck = { ScriptStep.Reply("I think it is fine.") }
        val objective = team.start()
        team.settle()
        val work = team.work(objective.id).single()
        assertEquals(TaskStatus.COMPLETED, work.status)
        assertEquals(ReviewDecision.APPROVED, work.reviews.single().decision)
        assertTrue(FactCheck.UNREADABLE in work.reviews.single().summary, work.reviews.single().summary)
    }

    @Test
    fun `what states facts, and how two verdicts make one`() {
        assertTrue(FactCheck.statesFacts("The trip costs 240 euros."))
        assertTrue(FactCheck.statesFacts("The capital is Paris."))
        assertTrue(FactCheck.statesFacts("it opened in march"))
        assertFalse(FactCheck.statesFacts("Saved the list as packing.md."))
        assertFalse(FactCheck.statesFacts("# Packing List\nwrite it down and keep it short."))
        assertFalse(FactCheck.statesFacts("Here it is:\n```\nval Total = 3\n```\ndone."))

        val ok = VerdictReading.Read(ReviewDecision.APPROVED, "Meets the criteria.", emptyList())
        val revise = VerdictReading.Read(ReviewDecision.REVISE, "Wrong date.", listOf("It was 1889, not 1899."))
        assertEquals(ReviewDecision.APPROVED, FactCheck.combine(ok, ok).decision)
        assertEquals(listOf("Fact: It was 1889, not 1899."), FactCheck.combine(ok, revise).issues)
        assertEquals(ReviewDecision.REVISE, FactCheck.combine(ok, revise).decision)
        assertEquals(
            ReviewDecision.REVISE, FactCheck.combine(ok, VerdictReading.Read(ReviewDecision.REJECTED, "Off topic.", emptyList())).decision,
            "the fact check's own \"rejected\" never throws a result away",
        )
        assertEquals(ok.decision, FactCheck.combine(ok, VerdictReading.Unreadable("no JSON")).decision)
        assertEquals(ok, FactCheck.combine(ok, null))
    }
}
