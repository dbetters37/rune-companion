package com.aicontrolcenter.framework.agents

import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.tools.ToolOutcome
import com.aicontrolcenter.framework.LambdaTool
import com.aicontrolcenter.framework.TestWorld
import com.aicontrolcenter.testkit.ScriptStep
import com.aicontrolcenter.testkit.ScriptedLlmClient
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A reply that only announces the work, or writes a tool call as text, is not taken as the answer (WP-B, design A10): the
 * model gets ONE follow-up turn telling it to do the work with its tools. A second such reply is taken as it is.
 */
class AnnouncementFollowUpTest {
    private val world = TestWorld()
    private val names = listOf("workspace_write", "test_save")

    @Test
    fun `short announcements and calls written as text are told apart from answers`() {
        assertEquals(Announcements.ANNOUNCED, Announcements.followUp("I will now save it to report.txt.", names))
        assertEquals(Announcements.ANNOUNCED, Announcements.followUp("The total is $4540. Let me write it to report.txt.", names))
        assertEquals(Announcements.ANNOUNCED, Announcements.followUp("Next, I'll create the file with the list.", names))
        assertEquals(Announcements.TEXT_CALL, Announcements.followUp("<tool_call>\n{\"name\": \"workspace_write\", \"arguments\": {\"path\": \"a.md\"}}\n</tool_call>", names))
        assertEquals(Announcements.TEXT_CALL, Announcements.followUp("```json\n{\"name\": \"workspace_write\", \"arguments\": {\"path\": \"a.md\"}}\n```", names))
        assertEquals(Announcements.TEXT_CALL, Announcements.followUp("Calling workspace_write({\"path\": \"a.md\"})", names))

        assertNull(Announcements.followUp("I saved the list to packing.md. Let me know if you need anything else.", names))
        assertNull(Announcements.followUp("Total: $4540. The file report.txt has been written.", names))
        assertNull(Announcements.followUp("Three apps: Notally, Joplin, Standard Notes.", names))
        assertNull(Announcements.followUp("Writer result. Tool said:", names))
        assertNull(Announcements.followUp("I will " + "explain at length. ".repeat(40), names), "a long reply is an answer")
        assertNull(Announcements.followUp("{\"name\": \"Alice\", \"arguments\": \"none\"}", names), "JSON that names no tool is data")
        assertNull(Announcements.followUp("I will now save it.", emptyList()), "nothing to do it with")
        // Review of 7 December 2026: a full answer that shows how to run the program is not a call written as text.
        val answer = "I wrote count.js. It reads data.csv, skips the header and empty lines, and prints the total of the second column. " +
            "It handles a missing file with a clear message and treats commas inside quotes correctly. The total for the sample is 42.\n\n" +
            "It also writes the per-month totals to totals.csv, one row per month, sorted by month, so they can be charted later. " +
            "How to run it:\n```\nworkspace_write({\"path\": \"data.csv\", \"content\": \"...\"})\n```\nThen run count.js again whenever data.csv changes."
        assertTrue(answer.length > Announcements.MAX_CHARS)
        assertNull(Announcements.followUp(answer, names))
        val padded = "OK. " + "workspace_write({\"path\": \"a.md\", \"content\": \"" + "x".repeat(500) + "\"})"
        assertEquals(Announcements.TEXT_CALL, Announcements.followUp(padded, names), "a long reply that is only a call still is one")
    }

    private suspend fun run(follow: Boolean, script: (Int) -> ScriptStep): Pair<AgentRunResult, ScriptedLlmClient> {
        val save = LambdaTool("save") { ToolOutcome.success("Saved report.txt.") }
        world.register(save)
        val client = ScriptedLlmClient { _, index -> script(index) }
        val model = world.serve(client)
        val agent = world.agent(model, setOf(ToolId("test.save")))
        val result = world.runner.run(AgentRunRequest(agent, model.id, listOf(ChatMessage.user("Save the total in report.txt.")), followUpAnnouncements = follow))
        return result to client
    }

    @Test
    fun `an announcement gets one turn to do the work, and the work's answer is the result`() = runBlocking<Unit> {
        val (result, client) = run(follow = true) { index ->
            when (index) {
                0 -> ScriptStep.Reply("The total is $4540. I will now save it to report.txt.")
                1 -> ScriptStep.Calls(listOf(ScriptedLlmClient.call("s1", "test_save")))
                else -> ScriptStep.Reply("Saved $4540 in report.txt.")
            }
        }
        assertEquals(RunEnd.COMPLETED, result.end)
        assertEquals("Saved $4540 in report.txt.", result.text)
        assertEquals(1, result.toolCalls)
        val followUp = client.requests[1].messages.last()
        assertEquals(ChatRole.USER, followUp.role)
        assertEquals(Announcements.ANNOUNCED, followUp.text)
        assertEquals(Announcements.ANNOUNCED, result.produced.single { it.role == ChatRole.USER }.text, "kept in the transcript")
    }

    @Test
    fun `only one follow-up - a second announcement is taken as it is`() = runBlocking<Unit> {
        val (result, client) = run(follow = true) { ScriptStep.Reply("I will now save it to report.txt.") }
        assertEquals(RunEnd.COMPLETED, result.end)
        assertEquals("I will now save it to report.txt.", result.text)
        assertEquals(2, client.requests.size)
    }

    @Test
    fun `a tool call written as text is answered with the text-call follow-up`() = runBlocking<Unit> {
        val (result, client) = run(follow = true) { index ->
            if (index == 0) ScriptStep.Reply("<tool_call>{\"name\": \"test_save\", \"arguments\": {}}</tool_call>")
            else if (index == 1) ScriptStep.Calls(listOf(ScriptedLlmClient.call("s1", "test_save")))
            else ScriptStep.Reply("Saved.")
        }
        assertEquals(Announcements.TEXT_CALL, client.requests[1].messages.last().text)
        assertEquals("Saved.", result.text)
        assertEquals(1, result.toolCalls)
    }

    @Test
    fun `without the request's say-so (a chat) an announcement is the answer, as before`() = runBlocking<Unit> {
        val (result, client) = run(follow = false) { ScriptStep.Reply("I will now save it to report.txt.") }
        assertEquals("I will now save it to report.txt.", result.text)
        assertEquals(1, client.requests.size)
    }
}
