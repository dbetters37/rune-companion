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
        val files = scopes.getOrPut(scope) { LinkedHashSet() }
        files.remove(path.value)
        files += path.value
        if (files.size > maxFilesPerScope) files.remove(files.first())
    }

    /** True when the work of [scope] created or wrote [path]. */
    @Synchronized
    fun owns(scope: String, path: RelativePath): Boolean = scopes[scope]?.contains(path.value) == true

    companion object {
        /** The objective a call belongs to, else its task, chat or agent. */
        fun scopeOf(context: ToolContext): String =
            (context.rootTaskId ?: context.taskId)?.let { "task:" + it.value }
                ?: context.conversationId?.let { "chat:" + it.value }
                ?: ("agent:" + context.agent.id.value)
    }
}
