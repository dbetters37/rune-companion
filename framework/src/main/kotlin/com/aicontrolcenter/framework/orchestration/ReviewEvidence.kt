package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.operator.DocResult
import com.aicontrolcenter.core.operator.HeadTail
import com.aicontrolcenter.core.operator.RelativePath
import com.aicontrolcenter.core.operator.Workspace
import com.aicontrolcenter.core.tasks.TaskRecord
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.security.MessageDigest

/**
 * What a reviewer and a fact check get besides the author's words (bench 2026-12-06, mechanism 1): the workspace files the
 * task wrote or changed, or that its result says it saved, as the app reads them now, and a short record of what the task
 * changed, taken from its stored transcript. Without it a reviewer can only read claims, and a small one answers "the source
 * material was not provided" round after round. Files the task only read go to a reviewer only when it thinks with the
 * same model as the author ([gather]'s withRead), and files the task's texts merely name never do: the reviewer may be
 * another provider, which the author's work never sent them to (review of 7 December 2026).
 *
 * Only the agents' workspace is read, never an owner's shared folder. Each file gets a head and a tail within [maxChars]
 * for all of them (on the phone [ON_PHONE_CHARS], about 400 tokens; else [OFF_PHONE_CHARS], about 1,000 tokens). Nothing
 * is read when the task touched and named no file: the review brief is then as before.
 *
 * [Gathered.fingerprint] covers everything read here (the result's text is compared apart), so a review round can tell whether the author
 * changed anything since the last one ([ReviewProgress]). [Gathered.privateText] is what came from the workspace: the
 * look-up before a fact check never sends a word of it to a search engine ([FactLookup.publicOnly]).
 */
internal object ReviewEvidence {
    const val ON_PHONE_CHARS = 1_600
    const val OFF_PHONE_CHARS = 4_000
    const val MAX_FILES = 4
    const val MAX_LISTED = 24
    const val MAX_ACTIONS = 10

    /** Changed files beyond [MAX_FILES] are hashed for the fingerprint (not shown), up to this many. */
    const val MAX_HASHED = 50

    /** How much of one file is read: enough for any excerpt and for the fingerprint of a text file. */
    private const val READ_BYTES = 64L * 1024

    data class Gathered(
        /** The text for the briefs, or null when there is nothing to show. */
        val text: String?,
        /** Changes with anything read here (not with the result's text, which [ReviewProgress] compares by meaning). */
        val fingerprint: String,
        /** Everything read from the workspace (names and contents): never search words. */
        val privateText: String,
    )

    /** A path the task touched: [changed] by a successful write, edit or move; else read, listed or named. */
    data class Touched(val path: String, val changed: Boolean, val folder: Boolean)

    private val WORKSPACE_PREFIX = "workspace_"
    private val CHANGING = setOf(
        "workspace_write", "workspace_append", "workspace_replace_text", "workspace_edit", "workspace_move", "workspace_make_folder", "workspace_trash",
        "workspace_restore", "workspace_empty_trash",
    )
    private val FILE_NAME = Regex(
        "(?<![\\w/.-])((?:[\\w-]+/)*[\\w][\\w-]*\\.(?:txt|md|markdown|csv|tsv|json|js|mjs|py|html?|xml|ya?ml|kt|java|sh|log|css|ts|ini|toml))\\b",
        RegexOption.IGNORE_CASE,
    )

    /** The paths [messages] (one task's transcript) touched through workspace tools whose call succeeded, in order. */
    fun touched(messages: List<ChatMessage>): List<Touched> {
        val failed = messages.mapNotNull { it.toolResult }.filter { it.isError }.map { it.callId }.toSet()
        val out = LinkedHashMap<String, Touched>()
        fun add(raw: String?, changed: Boolean, folder: Boolean) {
            val path = (RelativePath.parse(raw ?: return) as? RelativePath.Check.Valid)?.path?.value ?: return
            val before = out[path]
            out[path] = Touched(path, changed || before?.changed == true, folder || before?.folder == true)
        }
        for (m in messages) {
            if (m.role != ChatRole.ASSISTANT) continue
            for (call in m.toolCalls) {
                if (!call.name.startsWith(WORKSPACE_PREFIX) || call.id in failed) continue
                val changed = call.name in CHANGING
                fun arg(name: String) = (call.arguments[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                when (call.name) {
                    "workspace_move" -> {
                        add(arg("to"), changed = true, folder = false)
                        arg("from")?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }?.let { add(it, changed = false, folder = true) }
                    }
                    "workspace_make_folder", "workspace_list" -> add(arg("path") ?: "", changed, folder = true)
                    "workspace_trash" -> ChangeLedger.trashedPaths(call.arguments).forEach { p -> p.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let { add(it, changed = false, folder = true) } }
                    "workspace_restore", "workspace_empty_trash", "workspace_export", "workspace_search" -> Unit
                    else -> add(arg("path"), changed, folder = false)
                }
            }
        }
        return out.values.filter { it.path.isNotEmpty() }
    }

    /** File names the task's own texts name (instructions, criteria, result), as "notes/plan.md". */
    fun named(task: TaskRecord): List<String> =
        (listOf(task.instructions) + task.completionCriteria + listOfNotNull(task.result))
            .flatMap { text -> FILE_NAME.findAll(text).map { it.groupValues[1] } }.distinct()

    /** The files [task]'s result says it saved ([ProofCheck.claimedFiles]): its own output, also when its code wrote them. */
    fun claimed(task: TaskRecord): List<String> = task.result?.let { ProofCheck.claimedFiles(it).toList() }.orEmpty()

    /**
     * What the task changed, one short line, from [messages] (only calls that succeeded): "wrote report.txt; edited
     * sales.txt; moved a.txt to b/a.txt". Null when it changed nothing.
     */
    fun actions(messages: List<ChatMessage>): String? {
        val failed = messages.mapNotNull { it.toolResult }.filter { it.isError }.map { it.callId }.toSet()
        val lines = messages.filter { it.role == ChatRole.ASSISTANT }.flatMap { it.toolCalls }.filter { it.name in CHANGING && it.id !in failed }.mapNotNull { call ->
            fun arg(name: String) = (call.arguments[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.take(120)
            when (call.name) {
                "workspace_write" -> arg("path")?.let { "wrote $it" }
                "workspace_append" -> arg("path")?.let { "added to $it" }
                "workspace_replace_text", "workspace_edit" -> arg("path")?.let { "edited $it" }
                "workspace_move" -> if (arg("from") != null && arg("to") != null) "moved ${arg("from")} to ${arg("to")}" else null
                "workspace_make_folder" -> arg("path")?.let { "made the folder $it" }
                // The tool takes "paths", a list (bench p10, run 7: a trashed duplicate was missing here, and the fact check doubted it).
                "workspace_trash" -> ChangeLedger.trashedPaths(call.arguments).takeIf { it.isNotEmpty() }?.let { "moved ${it.joinToString(", ") { p -> p.take(120) }} to the trash" }
                "workspace_restore" -> "restored an item from the trash"
                // Bench p12, run 7: emptied right after trashing, and the review would have read "moved ... to the trash".
                "workspace_empty_trash" -> (call.arguments["ids"] as? kotlinx.serialization.json.JsonArray)?.size?.takeIf { it > 0 }
                    ?.let { "deleted ${if (it == 1) "1 trash item" else "$it trash items"} for good" } ?: "emptied the workspace trash: deleted for good"
                else -> null
            }
        }
        if (lines.isEmpty()) return null
        val shown = lines.takeLast(MAX_ACTIONS)
        val earlier = lines.size - shown.size
        return (if (earlier > 0) "($earlier earlier changes) " else "") + shown.joinToString("; ")
    }

    /**
     * Reads what [task] touched ([touched], from its transcript [messages]) and names ([named]) from [workspace], within
     * [maxChars]. With no workspace, or nothing touched or named, only the fingerprint of the result is given. [ran]: the
     * task's code runs as the app recorded them ([ChangeLedger.runLine]; null when none, or after a restart): said on the
     * same line, and part of the fingerprint, so a run that now passes counts as a change.
     */
    suspend fun gather(
        workspace: Workspace?,
        task: TaskRecord,
        messages: List<ChatMessage>,
        maxChars: Int,
        ran: String? = null,
        withRead: Boolean = false,
    ): Gathered {
        val digest = MessageDigest.getInstance("SHA-256")
        val touched = touched(messages)
        val actions = listOfNotNull(actions(messages), ran).joinToString("; ").ifEmpty { null }
        ran?.let { digest.update(it.toByteArray()) }
        if (workspace == null) return Gathered(actions?.let { "$H_ACTIONS $it" }, hex(digest.digest()), "")
        val changedFiles = touched.filter { it.changed && !it.folder }.map { it.path }
        val claimedFiles = claimed(task)
        val readFiles = if (withRead) touched.filter { !it.changed && !it.folder }.map { it.path } else emptyList()
        val files = (changedFiles + claimedFiles + readFiles).distinct()
        // Folders: only the top-most of those touched, listed two levels deep.
        val folders = touched.filter { it.folder }.map { it.path }.distinct().let { all -> all.filter { f -> all.none { other -> other != f && f.startsWith("$other/") } } }

        val listings = ArrayList<String>()
        val inListed = HashSet<String>()
        for (folder in folders.take(MAX_FILES)) {
            val lines = listing(workspace, RelativePath.of(folder), depth = 2)
            lines.forEach { inListed += "$folder/${it.substringBefore("  (")}" }
            listings += if (lines.isEmpty()) "$folder/: (empty or not in the workspace)" else byFolder(folder, lines)
        }
        // Files inside a listed folder were only moved about: their contents are shown when room is left, after the others.
        val ordered = files.filter { it !in inListed } + files.filter { it in inListed }
        val read = ArrayList<Read>()
        val sizes = HashMap<String, Long?>()
        for (path in ordered.take(MAX_FILES)) {
            val rel = (RelativePath.parse(path) as? RelativePath.Check.Valid)?.path ?: continue
            when (val r = workspace.read(rel, 0, READ_BYTES)) {
                is DocResult.Ok -> {
                    val bytes = r.value.bytes
                    digest.update(path.toByteArray()); digest.update(bytes)
                    sizes[path] = r.value.totalBytes ?: bytes.size.toLong()
                    read += Read(path, if (bytes.any { it == 0.toByte() }) null else String(bytes, Charsets.UTF_8))
                }
                is DocResult.NotFound -> {
                    digest.update("missing:$path".toByteArray())
                    read += Read(path, null, missing = true)
                }
                else -> read += Read(path, null)
            }
        }
        // Every changed file counts for the fingerprint, also those beyond the ones shown: a fix in a fifth file is progress.
        for (path in changedFiles.filter { it !in ordered.take(MAX_FILES) }.take(MAX_HASHED)) {
            val rel = (RelativePath.parse(path) as? RelativePath.Check.Valid)?.path ?: continue
            val bytes = (workspace.read(rel, 0, READ_BYTES) as? DocResult.Ok)?.value?.bytes
            digest.update(path.toByteArray())
            digest.update(bytes ?: "missing".toByteArray())
        }
        listings.forEach { digest.update(it.toByteArray()) }
        if (read.isEmpty() && listings.isEmpty()) return Gathered(actions?.let { "$H_ACTIONS $it" }, hex(digest.digest()), "")

        val privateText = (listings + read.map { "${it.path}\n${it.text.orEmpty()}" }).joinToString("\n")
        val text = buildString {
            actions?.let { append(H_ACTIONS).append(' ').append(it).append('\n') }
            listings.forEach { append(it).append('\n') }
            val fixed = length + read.sumOf { it.path.length + 30 }
            val shares = share(read.map { it.text?.length ?: 0 }, (maxChars - fixed).coerceAtLeast(MIN_FILE_CHARS * read.size))
            read.forEachIndexed { i, (path, content, missing) ->
                val size = sizes[path]
                when {
                    missing -> append("--- $path: not in the workspace ---\n")
                    content == null -> append("--- $path (${size ?: "?"} bytes, not text) ---\n")
                    else -> {
                        append("--- $path (${size ?: content.length} bytes) ---\n")
                        append(excerpt(content, shares[i])).append('\n')
                    }
                }
            }
        }.trimEnd()
        return Gathered(text.take(maxChars + 200), hex(digest.digest()), privateText)
    }

    /**
     * [text] whole when it fits [max]; else its head and its tail, with a note on what was left out between them: the one
     * shared cut ([HeadTail]), keeping more of a file's start ([HEAD_SHARE]) than of command output's.
     */
    fun excerpt(text: String, max: Int): String = HeadTail.cutFile(text.trimEnd(), max, HEAD_SHARE)

    /** A file's start says what it is: three fifths of an excerpt come from it. */
    private const val HEAD_SHARE = 0.6

    /** Shares of [total] for texts of [lengths]: a short text keeps all it needs, the rest is split among the others. */
    fun share(lengths: List<Int>, total: Int): List<Int> {
        val out = IntArray(lengths.size)
        var left = total
        val order = lengths.indices.sortedBy { lengths[it] }
        for ((n, i) in order.withIndex()) {
            val fair = left / (order.size - n)
            out[i] = minOf(lengths[i], fair).coerceAtLeast(minOf(lengths[i], MIN_FILE_CHARS))
            left -= out[i]
        }
        return out.toList()
    }

    /**
     * A two-level [lines] of [folder] as one line per folder, each with the full path ("notes/contacts/: stuff.txt (73
     * bytes)"), and the top folder's own files first, or "no files directly in it". Bench p10, run 7: on one line after
     * "notes/:", a small reviewer read "contacts/stuff.txt" as a file still in notes/ and asked twice to move it.
     */
    fun byFolder(folder: String, lines: List<String>): String {
        val groups = LinkedHashMap<String, MutableList<String>>()
        groups[""] = ArrayList()
        for (line in lines) {
            val name = line.substringBefore("  (")
            val inner = name.removeSuffix("/")
            val parent = inner.substringBeforeLast('/', "")
            val shown = line.removePrefix(if (parent.isEmpty()) "" else "$parent/").replace("  (", " (")
            groups.getOrPut(parent) { ArrayList() } += shown
        }
        return groups.entries.joinToString("\n") { (parent, items) ->
            val path = if (parent.isEmpty()) "$folder/" else "$folder/$parent/"
            "$path: " + if (items.isEmpty()) "no files directly in it" else items.joinToString(", ")
        }
    }

    private suspend fun listing(workspace: Workspace, path: RelativePath, depth: Int, prefix: String = ""): List<String> {
        val entries = (workspace.list(path) as? DocResult.Ok)?.value ?: return emptyList()
        val out = ArrayList<String>()
        for (e in entries) {
            if (out.size >= MAX_LISTED) break
            val name = prefix + e.name
            if (e.isFolder) {
                val inner = if (depth > 1) listing(workspace, e.path, depth - 1, "$name/") else emptyList()
                if (inner.isEmpty()) out += "$name/" else out += inner
            } else {
                out += "$name  (${e.sizeBytes ?: "?"} bytes)"
            }
        }
        return out.take(MAX_LISTED)
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private const val MIN_FILE_CHARS = 120

    /** One file as read: its text, or null when it is not text or could not be read; [missing] when it is not there. */
    private data class Read(val path: String, val text: String?, val missing: Boolean = false)

    /** Opens the line of what the task changed. */
    const val H_ACTIONS = "What the task changed (the app's record):"
}
