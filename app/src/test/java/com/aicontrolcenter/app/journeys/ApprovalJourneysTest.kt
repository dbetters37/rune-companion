package com.aicontrolcenter.app.journeys

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.app.testing.AppRobot
import com.aicontrolcenter.app.testing.MainDispatcherRule
import com.aicontrolcenter.app.testing.TestApp
import com.aicontrolcenter.app.testing.operatorOn
import com.aicontrolcenter.core.activity.ActivityType
import com.aicontrolcenter.core.chat.TurnResult
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.operator.GrantScope
import com.aicontrolcenter.core.operator.OwnerRequestKind
import com.aicontrolcenter.core.operator.OwnerRequestStatus
import com.aicontrolcenter.core.settings.FrameworkSettings
import com.aicontrolcenter.testkit.ScriptStep
import com.aicontrolcenter.testkit.ScriptedLlmClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Phase 5 journeys, since 5 December 2026: nothing asks for a permission any more. What still waits for the owner
 * (messages to people, buying or paying, dangerous settings, and every shell command while the owner's own setting
 * "Ask me before each shell command" is on) is put to the owner in the app, and runs only as the owner answers:
 * approved, refused, or not at all in time. The shell setting is the one a journey can reach without a phone screen.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class ApprovalJourneysTest {
    @get:Rule val compose = createComposeRule()

    private lateinit var robot: AppRobot
    private val app: TestApp get() = robot.app
    private val turns = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /** The Operator lists the owner's notes with a shell command, then says what it did. */
    private val model = ScriptedLlmClient.script(
        ScriptStep.Calls(listOf(ScriptedLlmClient.call("call_1", "scripts_run_shell", buildJsonObject { put("command", "ls notes") }))),
        ScriptStep.Reply("Done: your notes are listed."),
    )

    @Before
    fun startApp() {
        robot = AppRobot(compose).given {
            operatorOn(model)
            // The test clock moves 37 seconds with every reading; give the owner time to read.
            settings.update { it.copy(approvalTimeoutMinutes = 240, askBeforeEachShellCommand = true) }
        }
    }

    @After
    fun stopApp() {
        turns.cancel()
        robot.close()
    }

    @Test
    fun `the agent's shell command waits in the chat, the owner approves it, and it runs`() {
        robot.launch()
            // The master switch first: off, no agent can touch the phone and nobody is asked.
            .openSectionViaMore("Settings")
            .scrollTo("Phone operator")
            .tap("Phone operator")
        assertTrue(runBlocking { app.settings.get() }.operatorEnabled)

        robot.openSection("Agents")
            .scrollListTo("Carries out approved actions")
            .tapItemContaining("Carries out approved actions")
            .tap("Chat")
            .tap("New conversation")
            .type("Message Operator", "List my notes")
            .tapIcon("Send")
            // The request appears in the chat where it was raised; the chat cannot answer it.
            .waitUntilShown("Approval needed")
            .assertShown("Waiting for your answer")
            .tap("Review")
            .assertShown("Operator")
            .assertShown("ls notes")
        assertTrue(app.shell.runs.isEmpty(), "nothing runs before the owner answers")

        robot.scrollTo("Approve: run the shell command").tap("Approve: run the shell command")
            .tapInDialog("Approve: run the shell command")
            .waitUntilShown("Approved. It runs once, exactly as shown, unless something changed meanwhile; then the agent is told it was not run.")
            .back()
            .waitUntilShown("Done: your notes are listed.")

        assertEquals(listOf("ls notes"), app.shell.runs.map { it.command })
        val request = runBlocking { app.ownerRequestStore.observeRecent(10).first() }.single()
        assertEquals(OwnerRequestKind.APPROVAL, request.kind)
        assertEquals(OwnerRequestStatus.APPROVED, request.status)
        assertTrue(runBlocking { app.permissions.observeAll().first() }.isEmpty(), "an approval gives no permission")
    }

    @Test
    fun `the owner sees the request waiting from any section and refuses it with a note`() {
        robot.given {
            settings.update { it.copy(operatorEnabled = true) }
            val operator = agentNamed("Operator").profile
            val conversation = graph.agentChat.startConversation(operator.id, "My notes")
            turns.launch { graph.agentChat.send(conversation.id, "List my notes") }
        }.launch()
            .waitUntilShown("1 request waits for your answer")
            .tap("1 request waits for your answer")
            .assertShown("Waiting for you")
            .assertShown("1 request, oldest first".uppercase())
            .tap("Review")
            .type("Note for the agent (optional)", "Not now, thanks.")
            .scrollTo("Deny")
            .tap("Deny")
            .waitUntilShown("Denied. The agent is told, with your note if you wrote one.")
            .back()
            .assertShown("Nothing is waiting for you")
            .back()
            .assertNotShown("1 request waits for your answer")

        robot.waitUntil { model.requests.size == 2 }
        assertTrue(app.shell.runs.isEmpty(), "a refused command does not run")
        val request = runBlocking { app.ownerRequestStore.observeRecent(10).first() }.single()
        assertEquals(OwnerRequestStatus.DENIED, request.status)
        assertEquals("Not now, thanks.", request.decisionNote)
        // The agent is told, with the owner's words as quoted data.
        val toolResult = model.requests[1].messages.last { it.role == ChatRole.TOOL }.toolResult!!
        assertTrue(toolResult.isError)
        assertTrue("\"Not now, thanks.\"" in toolResult.content, toolResult.content)
        assertTrue(runBlocking { app.permissions.observeAll().first() }.isEmpty(), "no grant was stored")
    }
}

class ApprovalExpiryJourneyTest {
    @get:Rule val mainRule = MainDispatcherRule()

    /** A shell command while the owner asked to be asked before each one; the fake shell does no disk work, so virtual time is enough. */
    private val model = ScriptedLlmClient.script(
        ScriptStep.Calls(listOf(ScriptedLlmClient.call("call_1", "scripts_run_shell", buildJsonObject { put("command", "ls notes") }))),
        ScriptStep.Reply("I could not list them: you did not answer in time."),
    )

    @Test
    fun `a request nobody answers expires, the call is refused and the turn goes on`() = runTest(mainRule.dispatcher) {
        val app = TestApp(backgroundScope, FrameworkSettings(approvalTimeoutMinutes = 5, operatorEnabled = true, askBeforeEachShellCommand = true))
        val operator = app.operatorOn(model)
        val conversation = app.graph.agentChat.startConversation(operator.id, "Late")

        val turn = async { app.graph.agentChat.send(conversation.id, "List my notes") }
        // Read from the store: the test clock moves 37 seconds with every reading, so the owner's
        // list (which hides requests past their expiry by that clock) may already leave it out.
        // Part of the turn runs off the test dispatcher, so the request may take a moment to appear.
        var pending = emptyList<com.aicontrolcenter.core.operator.OwnerRequest>()
        for (wait in 1..500) {
            runCurrent()
            pending = app.ownerRequestStore.observePending().first()
            if (pending.isNotEmpty()) break
            Thread.sleep(10)
        }
        assertEquals(1, pending.size, "the call waits for the owner")
        assertEquals(OwnerRequestKind.APPROVAL, pending.single().kind)
        assertFalse(turn.isCompleted)

        advanceTimeBy(6 * 60_000L)
        runCurrent()

        assertIs<TurnResult.Completed>(turn.await())
        val request = assertNotNull(app.ownerRequestStore.get(pending.single().id))
        assertEquals(OwnerRequestStatus.EXPIRED, request.status)
        assertTrue(app.shell.runs.isEmpty(), "the command never ran")
        val toolResult = model.requests[1].messages.last { it.role == ChatRole.TOOL }.toolResult!!
        assertTrue(toolResult.isError)
        assertTrue("did not answer within" in toolResult.content, toolResult.content)
        assertTrue(app.ownerRequestStore.observePending().first().isEmpty())
        assertTrue(app.permissions.observeAll().first().isEmpty(), "nothing was granted")
    }
}
