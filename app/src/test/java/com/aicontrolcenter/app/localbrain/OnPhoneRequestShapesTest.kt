package com.aicontrolcenter.app.localbrain

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.core.chat.TurnResult
import com.aicontrolcenter.core.tasks.ObjectiveOptions
import com.aicontrolcenter.core.tasks.TaskKind
import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.orchestration.OrchestrationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the app really sends to a model on this phone, end to end: the seeded starter team, the
 * real orchestrator, tools and chat, the real on-phone provider, and a scripted engine on a
 * loopback port that records every request body ([OnPhoneBench], [ScriptedEngine]).
 *
 * One objective is driven through every kind of call: the plan, a task written from knowledge, a
 * review that sends it back, the revision, a review that still objects, a revision and a review that
 * asks the same again (the result is then used with the checker's concerns; the Director's decision on the phone is in
 * the framework's OnPhoneRulesTest), a task done with tools, and the final document. The objective is the one a team of small models
 * failed at when the pipeline around them was made for cloud models.
 *
 * Every recorded body is also written to [OUT] under the module's build folder (or the folder the
 * system property `lb.out` names) as `NN-agent-kind.json`: the requests for the checks against a
 * real model are made this way.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class OnPhoneRequestShapesTest {

    private val plan = """{"interpretation": "A packing list of three items, saved as packing.md.", "tasks": [
        {"key": "t1", "title": "Define three packing items", "instructions": "Name three things to pack for a weekend trip, one per line.", "completion_criteria": ["Exactly three items"], "assignee": "Analyst", "depends_on": [], "needs_review": true},
        {"key": "t2", "title": "Save the list as packing.md", "instructions": "Save the three items as a Markdown list in the file packing.md in the workspace.", "completion_criteria": ["packing.md exists and holds the three items"], "assignee": "Operator", "depends_on": ["t1"], "needs_review": false}
      ], "final_instructions": "Tell the owner what is on the list and where it was saved."}"""
    private val list = "- Passport\n- Phone charger\n- Toothbrush"

    /** The engine's side of the objective. */
    private fun script(request: EngineRequest): EngineReply = when (request.marker) {
        OrchestrationProtocol.PLAN -> EngineReply(plan, reasoning = "One list, one file.")
        OrchestrationProtocol.TASK -> when {
            request.agent == "Analyst" -> EngineReply(
                when {
                    "Revision requested" !in request.userTexts.last() -> list
                    analystRevisions++ == 0 -> "1. Passport\n2. Phone charger\n3. Toothbrush"
                    else -> "1. Passport\n2. Phone charger\n3. Toothbrush\nThe next task saves the list as packing.md."
                },
            )
            request.toolResults == 0 -> EngineReply("I will save the list.", listOf("tools_open" to buildJsonObject { put("family", "workspace") }))
            request.toolResults == 1 -> EngineReply(
                calls = listOf("workspace_write" to buildJsonObject {
                    put("path", "packing.md")
                    put("content", "# Packing list\n\n$list\n")
                }),
            )
            else -> EngineReply("Saved the three items to packing.md in the workspace.")
        }
        OrchestrationProtocol.REVIEW ->
            if (reviews++ == 0) EngineReply("""{"decision": "revise", "summary": "The items are not numbered.", "issues": ["Number the three items"]}""")
            else EngineReply("""{"decision": "revise", "summary": "It is not saved as a file.", "issues": ["Save the list as packing.md"]}""")
        OrchestrationProtocol.ARBITRATE -> EngineReply("""{"decision": "accept", "reason": "The three items are there; saving is the next task."}""")
        OrchestrationProtocol.SYNTHESIS -> EngineReply("# Packing list\n\nPassport, phone charger and toothbrush, saved as packing.md.")
        else -> EngineReply("Hello! I am here.")
    }

    private var reviews = 0
    private var analystRevisions = 0

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.int

    @Test
    fun `every call of an on-phone objective goes out shaped for a small model, through the real provider`() {
        val engine = ScriptedEngine(::script)
        val thread = Executors.newSingleThreadExecutor { Thread(it, "lb-app").apply { isDaemon = true } }
        val dispatcher = thread.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        Dispatchers.setMain(dispatcher)
        try {
            val bench = OnPhoneBench(scope, engine.port)
            val app = bench.app
            val tree: List<TaskRecord> = runBlocking {
                withContext(dispatcher) {
                    bench.start()
                    // A chat turn first: the same provider, outside any objective.
                    val chat = bench.graph.agentChat.startConversation(bench.operator.id)
                    val turn = bench.graph.agentChat.send(chat.id, "Hello")
                    assertTrue(turn is TurnResult.Completed, "the chat turn: $turn")

                    val objective = bench.graph.orchestrator.startObjective(OBJECTIVE, ObjectiveOptions(reviewResults = true))
                    try {
                        withTimeout(240_000) {
                            while (app.tasks.get(objective.id)?.status?.isFinished != true) delay(50)
                        }
                    } catch (e: Exception) {
                        error("The objective did not finish: " + app.tasks.getTree(objective.id).joinToString("\n") { "${it.kind} ${it.title}: ${it.status} ${it.statusDetail} ${it.error}" })
                    }
                    app.tasks.getTree(objective.id)
                }
            }
            // Every body as it went out, for the single-request checks against the real models (the test's folder under build/).
            write(File(System.getProperty("lb.out") ?: OUT), engine)

            val root = tree.first { it.kind == TaskKind.OBJECTIVE }
            assertEquals(TaskStatus.COMPLETED, root.status, tree.joinToString("\n") { "${it.kind} ${it.title}: ${it.status} ${it.statusDetail} ${it.error}" })
            val saved = File(app.workspaceRoot.directory(), "packing.md")
            assertTrue(saved.exists(), "packing.md is in the workspace")
            assertEquals("# Packing list\n\n$list\n", saved.readText())

            val calls = engine.seen.filter { it.marker != null }
            fun of(marker: String) = calls.filter { it.marker == marker }
            val worker = bench.worker
            val checker = bench.checker

            // Rule 1: the plan carries no tools and is asked for as JSON, with the larger thinking budget and the answer cap.
            val planCall = of(OrchestrationProtocol.PLAN).single()
            assertEquals("Director", planCall.agent)
            assertEquals(worker.id.value, planCall.model)
            assertNull(planCall.body["tools"], "the plan offers no tools")
            assertEquals("""{"type":"json_object"}""", planCall.body["response_format"].toString())
            assertEquals(512, planCall.body.int("reasoning_budget_tokens"))
            assertEquals(worker.settings.answerCap, planCall.body.int("max_tokens"))
            // Rules 3 and 9: few tasks (no cap since 5 December 2026), one task for a simple objective.
            val planBrief = planCall.userTexts.last()
            assertTrue("Plan as FEW tasks as possible. A task is real work by one agent" in planBrief, planBrief)
            assertTrue("at most 5" !in planBrief, "no task limit any more")
            assertTrue("ONE task is the right plan when one agent can do the whole objective with its tools." in planBrief)

            // Rules 1, 2 and 7: the review goes to the checker without tools, as JSON, judging the task's own assignment.
            val reviewCalls = of(OrchestrationProtocol.REVIEW)
            assertEquals(3, reviewCalls.size, "no count of rounds: the reviewer asks for the same change twice in a row, and that ends it")
            for (review in reviewCalls) {
                assertEquals("Reviewer", review.agent)
                assertEquals(checker.id.value, review.model)
                assertNull(review.body["tools"])
                assertEquals("""{"type":"json_object"}""", review.body["response_format"].toString())
                assertEquals(512, review.body.int("reasoning_budget_tokens"))
                val brief = review.userTexts.last()
                assertTrue("Judge this task by its OWN assignment only." in brief, brief)
                assertTrue("- \"Save the list as packing.md\" (Operator)" in brief, brief)
                // The owner's words are there, short, for their facts; not the objective section of the general review.
                assertTrue("## The owner's words" in brief && "> $OBJECTIVE" in brief, brief)
                assertTrue("## The owner's objective" !in brief)
            }
            assertTrue(reviewCalls.drop(1).all { "## The review before this one" in it.userTexts.last() })

            // The same request again ends the loop without the Director, and the result goes on with the checker's concerns.
            assertTrue(of(OrchestrationProtocol.ARBITRATE).isEmpty(), "no Director call")
            val defined = tree.first { it.title == "Define three packing items" }
            assertEquals(2, defined.revisionRound)
            assertEquals("Reviewer still had concerns: Save the list as packing.md", defined.statusDetail)

            // A task done with tools: tools, no JSON mode (the engine refuses both together), a small thinking budget.
            val operatorCalls = of(OrchestrationProtocol.TASK).filter { it.agent == "Operator" }
            assertEquals(3, operatorCalls.size, "open the workspace tools, write the file, answer")
            for (call in operatorCalls) {
                assertTrue((call.body["tools"] as JsonArray).isNotEmpty())
                assertNull(call.body["response_format"])
                assertEquals(128, call.body.int("reasoning_budget_tokens"))
                assertEquals(worker.settings.answerCap, call.body.int("max_tokens"))
            }
            assertTrue("workspace_write" !in operatorCalls[0].toolNames && "workspace_write" in operatorCalls[1].toolNames, "the tool menu works as for every model")
            assertTrue("The checker's note on the result of" in operatorCalls[0].userTexts.last(), "the checker's open point goes along with the result")
            assertTrue("Wrote packing.md" in operatorCalls[2].lastToolResult || "packing.md" in operatorCalls[2].lastToolResult, operatorCalls[2].lastToolResult)

            // The final document: prose, no tools.
            val final = of(OrchestrationProtocol.SYNTHESIS).single()
            assertNull(final.body["tools"])
            assertNull(final.body["response_format"])
            assertEquals(256, final.body.int("reasoning_budget_tokens"))
            assertNotNull(root.result)

            // Every request is streamed, capped, and named by the model's on-phone id; nothing else was added to the protocol.
            for (call in engine.seen) {
                assertEquals("true", call.body["stream"]?.jsonPrimitive?.content)
                assertTrue(call.model == worker.id.value || call.model == checker.id.value)
                assertEquals(2_048, call.body.int("max_tokens"))
            }
            // The engine was held for one call at a time and always given back; both models were asked for with their own spec.
            assertEquals(emptyList(), app.localBrain.openLeases)
            assertEquals(setOf(worker.toSpec(), checker.toSpec()), app.localBrain.acquired.toSet())
            assertEquals(engine.seen.size, app.localBrain.acquired.size, "one lease for each call")
            println("ON-PHONE REQUESTS " + engine.seen.joinToString(" | ") { "${it.index} ${it.agent} ${it.kind} ${it.raw.length} chars, ${it.toolNames.size} tools" })
        } finally {
            Dispatchers.resetMain()
            scope.cancel()
            engine.stop()
            thread.shutdownNow()
        }
    }

    private fun write(out: File, engine: ScriptedEngine) {
        out.mkdirs()
        for (seen in engine.seen) {
            val suffix = if (seen.toolResults > 0) "-after-${seen.toolResults}-tool-results" else ""
            File(out, "%02d-%s-%s%s.json".format(seen.index, seen.agent.lowercase(), seen.kind, suffix)).writeText(seen.raw)
        }
    }

    private companion object {
        const val OBJECTIVE = "Write a three-item packing list and save it as packing.md"
        const val OUT = "build/on-phone-requests"
    }
}
