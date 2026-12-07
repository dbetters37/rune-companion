package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.framework.tools.ToolCallEnd
import com.aicontrolcenter.framework.tools.ToolExecution
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** What one tool call did to the files (FOLDER: made a folder), or that it ran code. */
internal enum class Change { WRITE, EDIT, MOVE, TRASH, FOLDER, RUN }

/**
 * One entry of a task's [ChangeLedger]: [tool] (its id), the file it is about ([path], with [to] for a move), whether it
 * worked, a command's exit code when there is one, and the app's clock at the time. [folder]: the owner's shared folder it
 * is in; null for the workspace. [error]: the first line of a failed call's answer, cut.
 */
internal data class LedgerEntry(
    val kind: Change,
    val tool: String,
    val path: String?,
    val ok: Boolean,
    val at: Long,
    val exitCode: Int? = null,
    val folder: String? = null,
    val to: String? = null,
    val error: String? = null,
    /** A code run whose code was given inline ("code"), not a saved file: it proves nothing about a saved program. */
    val inline: Boolean = false,
)

/**
 * Per task, what its runs did to files and which code they ran, recorded by the app from the tool calls as they end
 * ([record], called from the run's tool callback): every file write, edit, move and trash, and every code run, with
 * whether it worked. Facts, never the model's words: the proof check, the work brief's "## Files" section and the
 * objective's "Done / Not done" block are written from it. Kept in memory for the objective's life in this process.
 */
internal class ChangeLedger(val title: String = "", val rootId: com.aicontrolcenter.core.TaskId? = null) {
    private val list = ArrayList<LedgerEntry>()

    val entries: List<LedgerEntry> get() = synchronized(list) { list.toList() }

    /** Records [execution] when it is a file change or a code run; other calls are not recorded. */
    fun record(execution: ToolExecution, at: Long) {
        val id = execution.spec?.id?.value ?: return
        // A call the app refused before running it changed nothing and ran nothing.
        if (execution.end == ToolCallEnd.DENIED || execution.end == ToolCallEnd.REJECTED) return
        val args = execution.call.arguments
        val ok = execution.outcome.ok
        val error = if (ok) null else firstLine(execution.outcome.content)
        val entries = when (id) {
            in WRITES -> listOf(LedgerEntry(Change.WRITE, id, args.text("path"), ok, at, folder = args.text("folder"), error = error))
            "folders.copy_from_workspace" -> listOf(LedgerEntry(Change.WRITE, id, args.text("to") ?: args.text("from"), ok, at, folder = args.text("folder"), error = error))
            "folders.copy_to_workspace" -> listOf(LedgerEntry(Change.WRITE, id, args.text("to") ?: args.text("path")?.substringAfterLast('/'), ok, at, error = error))
            in EDITS -> listOf(LedgerEntry(Change.EDIT, id, args.text("path"), ok, at, folder = args.text("folder"), error = error))
            "workspace.move" -> listOf(LedgerEntry(Change.MOVE, id, args.text("from"), ok, at, to = args.text("to"), error = error))
            "folders.rename" -> listOf(
                LedgerEntry(Change.MOVE, id, args.text("path"), ok, at, folder = args.text("folder"), error = error,
                    to = args.text("new_name")?.let { name -> args.text("path")?.substringBeforeLast('/', "")?.let { if (it.isEmpty()) name else "$it/$name" } }),
            )
            "workspace.trash" -> trashedPaths(args).map { LedgerEntry(Change.TRASH, id, it, ok, at, error = error) }
            "folders.delete" -> listOf(LedgerEntry(Change.TRASH, id, args.text("path"), ok, at, folder = args.text("folder"), error = error))
            in FOLDER_MAKERS -> listOf(LedgerEntry(Change.FOLDER, id, args.text("path"), ok, at, folder = args.text("folder"), error = error))
            // A command that ended with an exit code other than 0 did not run cleanly, whatever the call's outcome.
            // A background job that has not ended yet (started, or checked while running) has not run cleanly yet either.
            // Only code run apart from this app's data counts: a shell command runs as the app and proves nothing (review of 7 December 2026).
            // The file a run ran (bench p10, run 2): scripts.run_js's "file", or the first code file a Termux command names.
            in CODE_RUNNERS -> {
                val file = if (id == "termux.run") args.text("command")?.let { c -> ProofCheck.namedFiles(c).firstOrNull(::isCodeFile) } else args.text("file")
                val inline = id == "scripts.run_js" && file == null
                if (stillRunning(execution)) {
                    listOf(LedgerEntry(Change.RUN, id, file, false, at, error = STILL_RUNNING, inline = inline))
                } else exitCode(execution, ok).let { code ->
                    val clean = ok && (code == null || code == 0)
                    listOf(LedgerEntry(Change.RUN, id, file, clean, at, exitCode = code, error = error ?: if (clean) null else "exit code $code", inline = inline))
                }
            }
            else -> emptyList()
        }
        if (entries.isNotEmpty()) synchronized(list) { list += entries }
    }

    /**
     * The workspace files this task wrote or edited and did not move away or trash afterwards, in the order first
     * written; shared-folder files are named "folder: path".
     */
    fun changedFiles(): List<String> = walk().first.toList()

    /** [changedFiles] in the agents' workspace only (no shared-folder file), as workspace paths. */
    fun workspaceFiles(): List<String> = walk(workspaceOnly = true).first.toList()

    /**
     * The files this task wrote and still has, and how many files it moved that it had not written itself (an owner's
     * notes sorted into folders: not its own files, but a change all the same).
     */
    private fun walk(workspaceOnly: Boolean = false): Pair<LinkedHashSet<String>, Int> {
        val alive = LinkedHashSet<String>()
        var movedOthers = 0
        for (e in entries.filter { it.ok && (!workspaceOnly || it.folder == null) }) {
            val name = e.path?.let { named(e.folder, it) } ?: continue
            when (e.kind) {
                Change.WRITE, Change.EDIT -> alive += name
                Change.MOVE -> if (alive.remove(name)) e.to?.let { alive += named(e.folder, clean(it)) } else movedOthers++
                Change.TRASH -> alive.remove(name)
                Change.FOLDER, Change.RUN -> Unit
            }
        }
        return alive to movedOthers
    }

    /** The folders this task made (working calls, each folder once). */
    fun madeFolders(): Int = entries.filter { it.ok && it.kind == Change.FOLDER }.mapNotNull { e -> e.path?.let { named(e.folder, it) } }.distinct().size

    /** Workspace paths this task trashed or moved away (last thing done to them): a file named in the criteria need not exist then. */
    fun removed(): Set<String> {
        val gone = LinkedHashSet<String>()
        for (e in entries.filter { it.ok && it.folder == null }) {
            val path = e.path ?: continue
            when (e.kind) {
                Change.TRASH, Change.MOVE -> gone += path
                Change.WRITE, Change.EDIT -> gone -= path
                Change.FOLDER, Change.RUN -> Unit
            }
            if (e.kind == Change.MOVE) e.to?.let { gone -= clean(it) }
        }
        return gone
    }

    /** True when this task wrote a workspace or shared-folder file at [path] and the call worked. */
    fun wrote(path: String): Boolean = entries.any { it.ok && (it.kind == Change.WRITE || it.kind == Change.EDIT) && it.path == clean(path) }

    /**
     * The path this task wrote that [name] stands for: the same path, or, for a bare name, a written file of that name in a
     * folder ("summary.md" for "reports/summary.md"), letters compared without case. Null when it wrote none.
     */
    fun writtenAs(name: String): String? {
        val wanted = clean(name)
        val written = entries.filter { it.ok && (it.kind == Change.WRITE || it.kind == Change.EDIT || it.kind == Change.MOVE) }
            .mapNotNull { if (it.kind == Change.MOVE) it.to?.let(::clean) else it.path }
        return written.lastOrNull { it.equals(wanted, ignoreCase = true) }
            ?: if ('/' in wanted) null else written.lastOrNull { it.substringAfterLast('/').equals(wanted, ignoreCase = true) }
    }

    /** True when a working call wrote [path] into one of the owner's shared folders. */
    fun wroteToFolder(path: String): Boolean = entries.any { it.ok && it.folder != null && it.kind != Change.RUN && it.kind != Change.TRASH && it.path == clean(path) }

    val runs: List<LedgerEntry> get() = entries.filter { it.kind == Change.RUN }

    /** True when a working call of this task changed a file or a folder, or code ran without an error (a script may write files). */
    fun changedSomething(): Boolean = entries.any { it.ok }

    /** The last change this task made to a code file's text ([isCodeFile]: written or edited; a move or trash is none), or null. */
    fun lastCodeChange(): LedgerEntry? = entries.lastOrNull(::isCodeChange)

    /** Code ran without an error after the last change to a code file (or, with no code file, at all). */
    fun ranAfterLastChange(): Boolean {
        val all = entries
        val change = all.indexOfLast(::isCodeChange)
        return all.withIndex().any { (i, e) -> i > change && e.kind == Change.RUN && e.ok }
    }

    private fun isCodeChange(e: LedgerEntry): Boolean = e.ok && (e.kind == Change.WRITE || e.kind == Change.EDIT) && isCodeFile(e.path)

    /**
     * One short line of facts: "files: a.txt, b.js; made 2 folders, moved 5 files; ran code 3 times (last run OK)". Moves
     * count only files this task had not written (its own moved files are under "files"). Empty when nothing was recorded.
     */
    fun summary(maxFiles: Int = 6): String {
        val (alive, moved) = walk()
        val files = alive.toList()
        val folders = madeFolders()
        val runs = runs
        val parts = ArrayList<String>()
        if (files.isNotEmpty()) parts += "files: " + files.take(maxFiles).joinToString(", ") + if (files.size > maxFiles) " and ${files.size - maxFiles} more" else ""
        listOfNotNull(
            folders.takeIf { it > 0 }?.let { "made $it folder${if (it == 1) "" else "s"}" },
            moved.takeIf { it > 0 }?.let { "moved $it file${if (it == 1) "" else "s"}" },
        ).takeIf { it.isNotEmpty() }?.let { parts += it.joinToString(", ") }
        if (runs.isNotEmpty()) {
            val last = runs.last()
            parts += "ran code ${runs.size} time${if (runs.size == 1) "" else "s"} (last run ${if (last.ok) "OK" else if (last.error == STILL_RUNNING) "not ended" else "failed"})" +
                (programNote()?.let { "; $it" } ?: "")
        }
        return parts.joinToString("; ")
    }

    /**
     * For a reviewer ([ReviewEvidence]): the code runs in one line of facts, e.g. "ran code 3 times; the last run
     * (scripts.run_js) ended with exit code 0, after the last change to a code file". Null when no code ran.
     */
    fun runLine(): String? {
        val runs = runs
        val last = runs.lastOrNull() ?: return null
        val what = last.tool + when {
            last.inline -> ", inline code"
            last.path != null -> ", file ${last.path}"
            else -> ""
        }
        val how = when {
            last.error == STILL_RUNNING -> "had not ended"
            last.exitCode != null -> "ended with exit code ${last.exitCode}"
            last.ok -> "worked"
            else -> "failed: ${last.error.orEmpty()}".trimEnd(' ', ':')
        }
        val all = entries
        val change = all.indexOfLast(::isCodeChange)
        val after = when {
            change < 0 -> ""
            all.lastIndexOf(last) > change -> ", after the last change to a code file"
            else -> "; a code file changed after it"
        }
        return "ran code ${runs.size} time${if (runs.size == 1) "" else "s"}; the last run ($what) $how$after" + (programNote()?.let { "; $it" } ?: "")
    }

    /** The code files this task saved in the workspace and still has: its programs. */
    fun savedPrograms(): List<String> = workspaceFiles().filter(::isCodeFile)

    /**
     * The clean run that proves this task's saved program works (bench p10, run 2: convert_temps.js failed its one run, an
     * inline variant then worked, and the app said "last run OK"): the last run without an error, after the last change to
     * a code file, that ran a saved program as a file (scripts.run_js "file", or a Termux command that names it or names no
     * code file, such as "npm test"). Null when there is none, or when this task saved no program.
     */
    fun programRun(): LedgerEntry? {
        val saved = savedPrograms().takeIf { it.isNotEmpty() } ?: return null
        val all = entries
        val change = all.indexOfLast(::isCodeChange)
        return all.withIndex().lastOrNull { (i, e) ->
            i > change && e.kind == Change.RUN && e.ok && !e.inline && (e.path == null && e.tool == "termux.run" || e.path?.let { p -> ranProgram(p, saved) } == true)
        }?.value
    }

    /** The saved program that has no clean run as a file after the last change ([programRun]); null when there is none to prove. */
    fun unprovenProgram(): String? = savedPrograms().lastOrNull()?.takeIf { programRun() == null }

    /**
     * For the app's block and the reviewer: which saved program ran cleanly and how ("primes.js ran cleanly with
     * scripts.run_js"), or which did not. Null when the task saved no program.
     */
    fun programNote(): String? {
        val saved = savedPrograms().takeIf { it.isNotEmpty() } ?: return null
        val run = programRun() ?: return "${saved.last()} did not run cleanly"
        val file = run.path?.let { p -> saved.lastOrNull { ranProgram(p, listOf(it)) } ?: p } ?: saved.take(2).joinToString(", ")
        return "$file ran cleanly with ${run.tool}"
    }

    /** [path] (a run's file) is one of [saved]: the same path, or, for a bare name, a saved file of that name in a folder. */
    private fun ranProgram(path: String, saved: List<String>): Boolean =
        saved.any { it == path || ('/' !in path && it.substringAfterLast('/') == path) }

    companion object {
        val WRITES = setOf("workspace.write", "workspace.append", "folders.write")
        val EDITS = setOf("workspace.replace_text", "workspace.edit")
        val FOLDER_MAKERS = setOf("workspace.make_folder", "folders.make_folder")

        /**
         * The tools that run code where it cannot reach this app's private data: the sealed JavaScript sandbox, and Termux
         * (another app). Only their runs are recorded: the app's own shell runs as the app, and its runs prove nothing.
         */
        val CODE_RUNNERS = setOf("scripts.run_js", "termux.run")

        /** Tools that create or change files the owner can open. */
        val FILE_WRITERS = setOf("workspace.write", "folders.write")

        val CODE_EXTENSIONS = setOf("js", "mjs", "cjs", "py", "sh", "bash", "ts", "rb", "pl", "php", "lua", "kt", "kts", "java", "c", "cc", "cpp", "h", "go", "rs", "r", "swift")

        fun isCodeFile(path: String?): Boolean = path?.substringAfterLast('/')?.substringAfterLast('.', "")?.lowercase() in CODE_EXTENSIONS

        /** A path as a tool takes it, without "./" or a leading slash. */
        fun clean(path: String): String = path.trim().removePrefix("./").trimStart('/')

        private fun named(folder: String?, path: String) = if (folder == null) clean(path) else "$folder: ${clean(path)}"

        /** The paths a workspace.trash call names ("paths", a list): shared by the ledger and the reviewer's change line. */
        fun trashedPaths(args: JsonObject): List<String> =
            (args["paths"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.let(::clean)?.takeIf { p -> p.isNotEmpty() } }

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::clean)?.takeIf { it.isNotEmpty() }

        /** Said of a run whose background job had not ended when the app last looked. */
        const val STILL_RUNNING = "it was still running in the background; check the job until it has ended"

        private fun stillRunning(execution: ToolExecution): Boolean =
            ((execution.outcome.data as? JsonObject)?.get("running") as? JsonPrimitive)?.content == "true"

        private fun exitCode(execution: ToolExecution, ok: Boolean): Int? =
            ((execution.outcome.data as? JsonObject)?.get("exitCode") as? JsonPrimitive)?.intOrNull ?: if (ok) 0 else null

        private fun firstLine(text: String): String = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().take(ERROR_CHARS)

        private const val ERROR_CHARS = 160
    }
}
