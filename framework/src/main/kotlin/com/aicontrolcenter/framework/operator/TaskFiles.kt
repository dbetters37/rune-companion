package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.operator.RelativePath
import com.aicontrolcenter.core.tools.ToolContext

/**
 * The workspace files each objective's own work created or wrote (a file tool, a script's `workspace.write`, a Termux
 * project run's copy-back), so that a script may replace them when it runs again: a fixed program that writes the same
 * output file must not fail with "already exists" (task bench 6 December 2026, run 2). Every other file stays protected
 * from scripts: the owner's, another objective's, or one nobody is known to have written. The replaced version is kept
 * in the workspace trash as any replaced file is.
 *
 * Only a file the objective created, or wrote whole (`workspace_write`), is its own: adding to or editing one of the owner's
 * files does not make it the objective's (review of 7 December 2026). A folder the objective made ([madeFolder]) is its
 * own with everything in it, so that a project folder it set up is copied into Termux whole ([TermuxProjects]).
 *
 * Scope: the objective (its root task), else the task, else the chat, else the agent ([scopeOf]). In memory only and
 * bounded: after the app restarts, scripts create new files only until their objective writes them again.
 */
class TaskFiles(private val maxScopes: Int = 200, private val maxFilesPerScope: Int = 2_000) {
    private val scopes = object : LinkedHashMap<String, LinkedHashSet<String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LinkedHashSet<String>>?): Boolean = size > maxScopes
    }

    /** Notes that the work of [scope] created or wrote [path]. */
    @Synchronized
    fun wrote(scope: String, path: RelativePath) {
        if (path.isRoot) return
        wrote(scope, path, "")
    }

    /** Notes that the work of [scope] made the folder [path] (it was not there before). */
    @Synchronized
    fun madeFolder(scope: String, path: RelativePath) {
        if (path.isRoot) return
        wrote(scope, path, FOLDER_MARK)
    }

    /** True when the work of [scope] created or wrote [path], or made a folder it is in. */
    @Synchronized
    fun owns(scope: String, path: RelativePath): Boolean {
        val files = scopes[scope] ?: return false
        if (path.value in files) return true
        var parent = path.value.substringBeforeLast('/', "")
        while (parent.isNotEmpty()) {
            if (parent + FOLDER_MARK in files) return true
            parent = parent.substringBeforeLast('/', "")
        }
        return false
    }

    private fun wrote(scope: String, path: RelativePath, suffix: String) {
        val files = scopes.getOrPut(scope) { LinkedHashSet() }
        val key = path.value + suffix
        files.remove(key)
        files += key
        if (files.size > maxFilesPerScope) files.remove(files.first())
    }

    companion object {
        /** Marks a folder in a scope's set: no workspace path holds a NUL ([RelativePath.parse] refuses it). */
        private const val FOLDER_MARK = "\u0000/"

        /** The scope of the objective [rootId] ([scopeOf] of its calls). */
        fun ofObjective(rootId: String): String = "task:$rootId"

        /** The objective a call belongs to, else its task, chat or agent. */
        fun scopeOf(context: ToolContext): String =
            (context.rootTaskId ?: context.taskId)?.let { "task:" + it.value }
                ?: context.conversationId?.let { "chat:" + it.value }
                ?: ("agent:" + context.agent.id.value)
    }
}
