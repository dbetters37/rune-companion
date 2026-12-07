package com.aicontrolcenter.framework.tools

import com.aicontrolcenter.core.ToolId

/**
 * Tools no agent is offered or may run, whatever its settings say: they stay the owner's, on the app's own screens (bench
 * p12, run 7: an agent trashed a note and emptied the trash in the same round, a delete for good nobody confirmed). The
 * owner's standing rule is to confirm before important files are deleted; the decision of 7 December 2026 is that agents
 * do not delete for good at all, so this adds no question for the owner. The tool stays registered (the catalogue and the
 * owner's tool list are unchanged); [com.aicontrolcenter.framework.agents.AgentRunner] leaves it out of every run's tools,
 * which also saves its definition's tokens, and [ToolExecutor] refuses a call to it with [REFUSAL].
 */
object OwnerOnlyTools {
    val IDS: Set<ToolId> = setOf(ToolId("workspace.empty_trash"))

    /** Said to an agent that calls one anyway: short, and what to do instead. */
    const val REFUSAL = "Agents may not empty the trash or delete files for good; only the owner does that, on the Workspace screen. " +
        "Items in the trash can be restored; leave them there."

    fun isOwnerOnly(id: ToolId): Boolean = id in IDS
}
