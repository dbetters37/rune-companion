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
 *  - any of its tasks called a tool that reads the owner's material: shared folders, photos and media, the screen, or
 *    memory ([CAPABILITIES]); or named the workspace folder that files shared from other apps are saved in
 *    ([SHARED_IN_FOLDER]). Read from the tasks' stored transcripts, so it holds after a restart;
 *  - or a run of it was given memories the owner wrote or brought in ([ownerMemories]) by automatic recall. Remembered
 *    while the app runs ([recalled]); a restart forgets it.
 */
object PrivateWork {
    /** Capabilities whose tools read the owner's own material. */
    val CAPABILITIES: Set<String> = setOf("folders.read", "folders.write", "media.read", "screen.read", "screen.operate", "memory.read")

    /** The workspace folder where the share screen saves files shared from other apps. */
    const val SHARED_IN_FOLDER: String = "From other apps"

    /** The task's line when its look-up is skipped for this reason. */
    const val SKIPPED: String = "Facts were not looked up: this work used your private files."

    /** True when [call] reads the owner's material ([CAPABILITIES], [SHARED_IN_FOLDER]). */
    fun reads(call: ToolCallRequest, tools: ToolRegistry): Boolean {
        val capability = tools.byFunctionName(call.name)?.spec?.capability?.id
        return capability in CAPABILITIES || SHARED_IN_FOLDER in call.arguments.toString()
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
