package com.aicontrolcenter.framework.agents

import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.agents.AgentKind
import com.aicontrolcenter.framework.TestWorld
import com.aicontrolcenter.testkit.Samples
import com.aicontrolcenter.framework.llm.TokenEstimator
import com.aicontrolcenter.framework.orchestration.TeamFixture
import com.aicontrolcenter.framework.orchestration.TeamTools
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Coder (WP-C): a starter agent with the workspace, JavaScript and Termux tools and a short write, run, fix loop; never
 * Android's shell, the screen, apps or messages to people. Its first request stays under the tool-menu threshold, so it gets
 * every tool at once. The estimates are printed into the test report.
 */
class CoderTemplateTest {

    @Test
    fun `the Coder has the coding tools and none that reach the phone or people`() {
        val coder = AgentTemplates.byId(AgentTemplates.CODER)!!.draft
        val tools = coder.toolIds.map(ToolId::value)
        for (wanted in listOf("workspace.read", "workspace.write", "workspace.edit", "scripts.run_js", "termux.run")) {
            assertTrue(wanted in tools, "the Coder has $wanted")
        }
        for (banned in tools) {
            assertTrue(
                banned != "scripts.run_shell" && !banned.startsWith("screen.") && !banned.startsWith("apps.") &&
                    !banned.startsWith("phone.") && !banned.startsWith("messages.") && !banned.startsWith("email.") && !banned.startsWith("calls."),
                "the Coder must not have $banned",
            )
        }
        assertEquals(AgentKind.SPECIALIST, coder.kind)
        assertTrue(AgentTemplates.CODER in AgentTemplates.starterTeam)
        val instructions = TokenEstimator.tokens(coder.systemInstructions)
        println("CODER instructions: about $instructions tokens (estimate)")
        assertTrue(instructions in 60..160, "about 120 tokens of instructions: $instructions")
        for (step in listOf("workspace_write", "scripts_run_js", "termux_run", "workspace_edit")) {
            assertTrue(step in coder.systemInstructions, "the loop names $step")
        }
    }

    @Test
    fun `the Writer saves files itself`() {
        val writer = AgentTemplates.byId(AgentTemplates.WRITER)!!.draft
        assertTrue(writer.toolIds.containsAll(AgentTemplates.writerToolIds))
        assertTrue("workspace_write" in writer.systemInstructions)
        assertTrue(writer.toolIds.none { it.value.startsWith("scripts.") || it.value.startsWith("termux.") })
    }

    @Test
    fun `the Coder gets every tool at once, under the menu threshold`() = runTest {
        val fixture = TeamFixture(this)
        val world = fixture.world
        registerOperatorTools(world)
        world.agentManager.ensureDefaults()
        val coder = world.agents.getAll().single { it.templateId == AgentTemplates.CODER }
        val enabled = (coder.toolIds + TeamTools.ASK_ID + TeamTools.DELEGATE_ID)
            .mapNotNull { world.toolRegistry.byId(it)?.spec }.sortedBy { it.functionName }
        val each = enabled.associate { it.functionName to toolTokens(listOf(ToolMenu.definition(it))) }
        val all = toolTokens(enabled.map(ToolMenu::definition))
        val system = TokenEstimator.tokens(AgentPromptComposer().compose(coder, enabled))
        println("CODER first request (estimates): ${enabled.size} tools, $all tokens of tool definitions, system prompt $system tokens; per tool: $each")
        assertTrue(all <= ToolMenu.THRESHOLD_TOKENS, "the Coder's tools take $all tokens, over the menu threshold ${ToolMenu.THRESHOLD_TOKENS}: $each")
    }

    @Test
    fun `an install at version 5 gets one Coder on the Operator's model, and the owner's edits are kept`() = runTest {
        val world = TestWorld()
        val manager = world.agentManager
        world.providers.upsert(Samples.provider(id = "prv_op"))
        world.models.upsert(Samples.model(id = "mdl_op", providerId = "prv_op"))
        world.models.upsert(Samples.model(id = "mdl_fallback", providerId = "prv_op"))
        // The starter team of version 5: no Coder, the Writer with its old instructions, and nothing else of version 6.
        for (templateId in AgentTemplates.starterTeam - AgentTemplates.CODER) {
            val draft = AgentTemplates.byId(templateId)!!.draft
            val old = when (templateId) {
                AgentTemplates.WRITER -> draft.copy(systemInstructions = AgentTemplates.WRITER_INSTRUCTIONS_V5, toolIds = draft.toolIds - AgentTemplates.writerToolIds)
                AgentTemplates.OPERATOR -> draft.copy(
                    toolIds = draft.toolIds - AgentTemplates.editToolIds,
                    modelId = Samples.model(id = "mdl_op").id, fallbackModelIds = listOf(Samples.model(id = "mdl_fallback").id),
                )
                else -> draft
            }
            manager.create(old)
        }
        val director = world.agents.getAll().first { it.kind == AgentKind.DIRECTOR }
        world.settings.update { it.copy(seedVersion = 5, directorAgentId = director.id) }

        manager.ensureDefaults()

        val coder = world.agents.getAll().single { it.templateId == AgentTemplates.CODER }
        assertEquals("Coder", coder.name)
        assertEquals(Samples.model(id = "mdl_op").id, coder.modelId, "it can work at once, on the Operator's model")
        assertEquals(listOf(Samples.model(id = "mdl_fallback").id), coder.fallbackModelIds)
        assertEquals(AgentTemplates.byId(AgentTemplates.CODER)!!.draft.toolIds, coder.toolIds)
        val writer = world.agents.getAll().single { it.name == "Writer" }
        assertTrue(writer.toolIds.containsAll(AgentTemplates.writerToolIds))
        assertEquals(AgentTemplates.byId(AgentTemplates.WRITER)!!.draft.systemInstructions, writer.systemInstructions, "unchanged old instructions are updated")
        assertTrue(world.agents.getAll().single { it.name == "Operator" }.toolIds.containsAll(AgentTemplates.editToolIds))
        val event = world.log.all.single { it.title == "Coder added to your team" }
        assertTrue("Coder joined your team" in event.detail && "2 agents from the starter templates" in event.detail, event.detail)

        // Once: a Coder the owner deletes does not come back.
        manager.delete(coder.id)
        manager.ensureDefaults()
        assertTrue(world.agents.getAll().none { it.templateId == AgentTemplates.CODER })
    }

    @Test
    fun `an existing Coder is kept, its edited instructions too, and an agent the owner called Coder counts as one`() = runTest {
        val world = TestWorld()
        val manager = world.agentManager
        val oldCoder = AgentTemplates.byId(AgentTemplates.CODER)!!.draft.copy(
            name = "Dev", description = AgentTemplates.CODER_DESCRIPTION_V5, systemInstructions = "My own rules.", toolIds = emptySet(),
        )
        val dev = manager.create(oldCoder)
        val writer = manager.create(AgentTemplates.byId(AgentTemplates.WRITER)!!.draft.copy(systemInstructions = "Write like me.", toolIds = emptySet()))
        world.settings.update { it.copy(seedVersion = 5) }

        manager.ensureDefaults()

        val after = world.agents.get(dev.id)!!
        assertEquals("My own rules.", after.systemInstructions, "instructions the owner changed are kept")
        assertEquals(AgentTemplates.CODER_DESCRIPTION, after.description, "an unchanged old description is updated")
        assertEquals(AgentTemplates.coderToolIds, after.toolIds)
        assertEquals(1, world.agents.getAll().count { it.templateId == AgentTemplates.CODER }, "no second Coder")
        assertEquals("Write like me.", world.agents.get(writer.id)!!.systemInstructions)
        assertEquals(AgentTemplates.writerToolIds, world.agents.get(writer.id)!!.toolIds)

        // A hand-made agent called "Coder" is taken as the owner's Coder.
        val other = TestWorld()
        other.agentManager.create(com.aicontrolcenter.core.agents.AgentDraft(name = "coder"))
        other.settings.update { it.copy(seedVersion = 5) }
        other.agentManager.ensureDefaults()
        assertEquals(1, other.agents.getAll().size)
        assertTrue(other.log.all.none { it.title == "Coder added to your team" })
    }
}
