package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.memory.MemoryRecord
import com.aicontrolcenter.core.memory.ProvenanceOrigin
import com.aicontrolcenter.core.tools.ToolRegistry
import java.util.concurrent.ConcurrentHashMap

/**
 * Whether the work of an objective used the owner's private material (the web look-up design, 6.3): the automatic look-up
 * before a fact check sends words taken from a result to a search engine, and a result built from the owner's files,
 * photos, screen or memories can carry names, addresses or illnesses into those words. Such a review is not looked up;
 * its fact check runs from what the checker knows, and the task says why. No question is added for the owner.
 *
 * An objective counts as a whole (its tasks pass results to each other through dependsOn, delegation and synthesis):
 *  - any of its tasks called a tool that reads the owner's material: shared folders, photos and media, the screen,
 *    memory, the workspace (where the owner's own notes and files are kept; bench 2026-12-06), or a script or command
 *    that can read it ([CAPABILITIES]); or asked the owner a question ([ASK_OWNER_FUNCTION]); or named the workspace folder that files shared from other apps are saved in
 *    ([SHARED_IN_FOLDER]). Read from the tasks' stored transcripts, so it holds after a restart;
 *  - or a run of it was given memories the owner wrote or brought in ([ownerMemories]) by automatic recall. Remembered
 *    while the app runs ([recalled]); a restart forgets it.
 */
object PrivateWork {
    /** Capabilities whose tools read the owner's own material. */
    val CAPABILITIES: Set<String> = setOf(
        "folders.read", "folders.write", "media.read", "screen.read", "screen.operate", "memory.read",
        "workspace.read", "scripts.js", "scripts.shell", "scripts.termux",
    )

    /** The workspace folder where the share screen saves files shared from other apps. */
    const val SHARED_IN_FOLDER: String = "From other apps"

    /** The task's line when its look-up is skipped for this reason. */
    const val SKIPPED: String = "Facts were not looked up: this work used your private files."

    /** The tools whose results are text of web pages: public, the only text besides the objective that may be searched. */
    val WEB_FUNCTIONS: Set<String> = setOf("web_search", "web_read_page")

    /** The question to the owner: the owner's answer is the owner's own words, never search words. */
    const val ASK_OWNER_FUNCTION: String = "team_ask_owner"

    /**
     * Tools that change files but whose answers quote the file's lines (a find that did not match is answered with the
     * closest line): what they return is the file's text, as a read's is.
     */
    val QUOTING_FUNCTIONS: Set<String> = setOf("workspace_edit")

    /** True when [call] reads the owner's material ([CAPABILITIES], [SHARED_IN_FOLDER], an answer of the owner). */
    fun reads(call: ToolCallRequest, tools: ToolRegistry): Boolean {
        val capability = tools.byFunctionName(call.name)?.spec?.capability?.id
        return capability in CAPABILITIES || call.name == ASK_OWNER_FUNCTION || call.name in QUOTING_FUNCTIONS || SHARED_IN_FOLDER in call.arguments.toString()
    }

    /** True when [memories] hold one the owner wrote or brought in (a share, a folder pick-up, an import). */
    fun ownerMemories(memories: List<MemoryRecord>): Boolean =
        memories.any { it.provenance.origin == ProvenanceOrigin.OWNER || it.provenance.origin == ProvenanceOrigin.IMPORT }
}

/** The objectives whose runs were given the owner's memories by automatic recall, while the app runs ([PrivateWork]). */
internal class RecalledOwnerMemories {
    private val roots = ConcurrentHashMap.newKeySet<TaskId>()

    fun add(rootId: TaskId) {
        roots += rootId
    }

    operator fun contains(rootId: TaskId): Boolean = rootId in roots
}

/** True when the objective [rootId] used the owner's private material ([PrivateWork]). */
internal suspend fun OrchestrationContext.usedPrivateMaterial(rootId: TaskId): Boolean {
    if (rootId in steps.recalledOwnerMemories) return true
    for (task in tasks.getTree(rootId)) {
        val conversation = task.conversationId ?: continue
        val messages = transcripts.messages(conversation)
        if (messages.any { m -> m.role == ChatRole.ASSISTANT && m.toolCalls.any { PrivateWork.reads(it, tools) } }) return true
    }
    return false
}

/**
 * The text of the web pages the objective's tasks read ([PrivateWork.WEB_FUNCTIONS], results that worked), without each
 * result's first line, which repeats the search words or the address the agent chose. Public by nature; with the
 * objective, the only text whose words a look-up may search for ([FactLookup.publicOnly]).
 */
internal suspend fun OrchestrationContext.webText(rootId: TaskId): String = buildString {
    for (task in tasks.getTree(rootId)) {
        val conversation = task.conversationId ?: continue
        for (m in transcripts.messages(conversation)) {
            val r = m.toolResult ?: continue
            if (r.isError || r.toolName !in PrivateWork.WEB_FUNCTIONS) continue
            append(r.content.substringAfter('\n', "")).append('\n')
        }
    }
}
