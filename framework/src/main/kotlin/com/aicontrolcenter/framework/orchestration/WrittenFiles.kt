package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.operator.DocResult
import com.aicontrolcenter.core.operator.HeadTail
import com.aicontrolcenter.core.operator.RelativePath
import com.aicontrolcenter.core.operator.Workspace
import com.aicontrolcenter.core.tasks.TaskRecord

/**
 * Short excerpts of the workspace files an objective's tasks wrote, for the Director's final result (bench p9b run 3: a
 * hand-in said "Created todo.txt with 6 actionable items" without the items, and the final answer showed
 * "[Actionable item 1]" bullets). The files come from the tasks' [ChangeLedger]s (the app's record, never a model's
 * words), workspace files only, text only, as the app reads them now; each gets its head and tail ([HeadTail]) within a
 * small budget ([ON_PHONE_CHARS] on a model on this phone, else [OFF_PHONE_CHARS]). Each file's share is two fifths of
 * it ([FILE_CHARS] off the phone); a file no longer than its share plus the cut marker goes whole, and the room a short
 * file leaves unused goes to the files that must be cut, within the same budget ([shares]); a single file to cut may use all
 * the room the others leave.
 * Documents come before code files. After an app restart the ledgers are empty and nothing is added.
 *
 * Privacy: these are the files the team wrote, which a reviewer of the same work also reads ([ReviewEvidence]); files the
 * team only read are never added.
 */
internal object WrittenFiles {
    const val ON_PHONE_CHARS = 900
    const val OFF_PHONE_CHARS = 1_500
    const val FILE_CHARS = OFF_PHONE_CHARS * 2 / 5
    const val MAX_FILES = 4

    /** How much of a file is read: more than any excerpt needs. */
    private const val READ_BYTES = 16L * 1024

    /** Under [MIN_FILE_CHARS] an excerpt says too little to be worth its frame. */
    private const val MIN_FILE_CHARS = 120

    /** A file's start says what it is: three fifths of an excerpt come from it (as in [ReviewEvidence]). */
    private const val HEAD_SHARE = 0.6

    /** The workspace files [tasks] wrote and still have, by the app's [ledger]s, each once, documents first. */
    fun paths(tasks: List<TaskRecord>, ledger: (TaskId) -> ChangeLedger?): List<String> {
        val all = tasks.flatMap { ledger(it.id)?.workspaceFiles().orEmpty() }.distinct()
        return all.filterNot(ChangeLedger::isCodeFile) + all.filter(ChangeLedger::isCodeFile)
    }

    /**
     * How the programs [tasks] saved ran, by the app's [ledger]s ([ChangeLedger.programNote]): "primes.js ran cleanly with
     * scripts.run_js", at most [MAX_FILES], joined; null when no task saved a program.
     */
    fun programs(tasks: List<TaskRecord>, ledger: (TaskId) -> ChangeLedger?): String? =
        tasks.mapNotNull { ledger(it.id)?.programNote() }.distinct().take(MAX_FILES).takeIf { it.isNotEmpty() }?.joinToString("; ")

    /**
     * The saved programs of [tasks] that run in the app's JavaScript sandbox, by the app's [ledger]s: JavaScript files whose
     * clean run as a file, if any, was not in Termux. A command line that runs one of them with Node is invented
     * ([InventedRuns]); a program that ran in Termux is run there as its command says, and is left out.
     */
    fun sandboxPrograms(tasks: List<TaskRecord>, ledger: (TaskId) -> ChangeLedger?): List<String> =
        tasks.flatMap { task ->
            val l = ledger(task.id) ?: return@flatMap emptyList()
            if (l.programRun()?.tool == "termux.run") emptyList() else l.savedPrograms().filter { it.substringAfterLast('.').lowercase() in JS }
        }.distinct()

    private val JS = setOf("js", "mjs", "cjs")

    /** The excerpts of [paths] (at most [MAX_FILES]) within [maxChars] in all; null when none could be read as text. */
    suspend fun excerpts(workspace: Workspace?, paths: List<String>, maxChars: Int): String? {
        if (workspace == null || paths.isEmpty()) return null
        val read = ArrayList<Triple<String, String, Long>>()
        for (path in paths) {
            if (read.size >= MAX_FILES) break
            val rel = (RelativePath.parse(path) as? RelativePath.Check.Valid)?.path ?: continue
            val ok = workspace.read(rel, 0, READ_BYTES) as? DocResult.Ok ?: continue
            val bytes = ok.value.bytes
            if (bytes.isEmpty() || bytes.any { it == 0.toByte() }) continue
            read += Triple(path, String(bytes, Charsets.UTF_8).trimEnd(), ok.value.totalBytes ?: bytes.size.toLong())
        }
        if (read.isEmpty()) return null
        val heads = read.map { (path, _, size) -> "--- $path ($size bytes) ---" }
        val room = (maxChars - heads.sumOf { it.length + 2 }).coerceAtLeast(MIN_FILE_CHARS * read.size)
        val shares = shares(read.map { it.second }, room, maxChars * 2 / 5)
        return read.indices.joinToString("\n") { i ->
            heads[i] + "\n" + HeadTail.cutFile(read[i].second, shares[i].coerceAtLeast(MIN_FILE_CHARS), HEAD_SHARE)
        }
    }

    /**
     * Each of [texts]' room within [room] in all (bench p11, P11-5). A file at most its share ([perFile]) plus the marker a
     * cut would add is passed whole: cutting it would leave out about as much as the marker takes (run 3: 114 characters of
     * summary.txt left out to save 8). The share a file does not use goes to the files that are cut, which may then have
     * more than [perFile]; never more than [room] in all, nor (with several files to cut) more than [perFile] per file on
     * average (plus the markers of the files passed whole). A single file to cut gets all of [room] the others leave (bench
     * p12, P11-5 remainder): the total budget is unchanged.
     */
    fun shares(texts: List<String>, room: Int, perFile: Int): List<Int> {
        val whole = texts.map { it.length <= perFile + HeadTail.fileMarker(it).length }
        // One file to cut (alone, or next to whole ones): it may use all the room the others leave (bench p12: run 5's lone
        // budget.md lost its totals at 360 of 865 characters). Several to cut share as before.
        val pool = if (whole.count { !it } == 1) room else minOf(room, texts.indices.sumOf { if (whole[it]) maxOf(texts[it].length, perFile) else perFile })
        val wholeChars = texts.indices.filter { whole[it] }.sumOf { texts[it].length }
        val cutCount = whole.count { !it }
        // Not room for every file passed whole and a minimum for each cut one: shared out as before.
        if (wholeChars + cutCount * MIN_FILE_CHARS > pool) return ReviewEvidence.share(texts.map { minOf(it.length, perFile) }, pool)
        val cut = texts.indices.filter { !whole[it] }
        val cutShares = ReviewEvidence.share(cut.map { texts[it].length }, pool - wholeChars)
        return texts.indices.map { i -> if (whole[i]) texts[i].length else cutShares[cut.indexOf(i)] }
    }
}
