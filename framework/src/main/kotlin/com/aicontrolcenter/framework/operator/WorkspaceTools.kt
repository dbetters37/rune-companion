package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.operator.AppActionResult
import com.aicontrolcenter.core.operator.ConsequentialControls
import com.aicontrolcenter.core.operator.DocResult
import com.aicontrolcenter.core.operator.DocumentEntry
import com.aicontrolcenter.core.operator.RelativePath
import com.aicontrolcenter.core.operator.TrashItem
import com.aicontrolcenter.core.operator.Workspace
import com.aicontrolcenter.core.tools.ActionAssessment
import com.aicontrolcenter.core.tools.RiskLevel
import com.aicontrolcenter.core.tools.Tool
import com.aicontrolcenter.core.tools.ToolContext
import com.aicontrolcenter.core.tools.ToolOutcome
import com.aicontrolcenter.framework.operator.OperatorText.q
import com.aicontrolcenter.framework.operator.OperatorText.size
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.security.MessageDigest
import java.time.Instant

/** The workspace tools (`workspace.*`), all through the one [Workspace] service. */
internal object WorkspaceTools {
    fun create(d: OperatorToolDependencies): List<Tool> = listOf(
        WorkspaceList(d), WorkspaceRead(d), WorkspaceSearch(d), WorkspaceWrite(d), WorkspaceAppend(d), WorkspaceReplaceText(d),
        WorkspaceEdit(d), WorkspaceMakeFolder(d), WorkspaceMove(d), WorkspaceTrash(d), WorkspaceRestore(d), WorkspaceEmptyTrash(d), WorkspaceExport(d),
    )

    const val WORKSPACE = "the workspace"
}

/** What a workspace or folder entry looked like when a call was assessed. */
internal data class EntryState(
    val exists: Boolean,
    val isFolder: Boolean = false,
    val sizeBytes: Long? = null,
    val modifiedAt: Long? = null,
    /** For a folder: what is inside, when it was looked at. */
    val tree: TreeState? = null,
    /** For a file whose exact content matters (replace, export, install): its SHA-256. */
    val sha256: String? = null,
) {
    /** How [now] differs from this, as a phrase naming [what]; null when it is the same. */
    fun changeTo(now: EntryState, what: String): String? = when {
        exists && !now.exists -> "$what was removed"
        !exists && now.exists -> "$what was created"
        isFolder != now.isFolder -> "$what was replaced"
        tree != null && now.tree != null && tree != now.tree -> "$what now holds ${OperatorText.count(now.tree.files, "file")} (it held ${tree.files})" +
            (if (tree.files == now.tree.files) " and its content changed" else "")
        sha256 != null && sha256 != now.sha256 -> "the content of $what changed"
        sizeBytes != now.sizeBytes || modifiedAt != now.modifiedAt -> "$what changed"
        else -> null
    }

    companion object {
        val ABSENT = EntryState(false)
    }
}

/** A folder's content at one moment: counts and a fingerprint of every entry's path, size and time. */
internal data class TreeState(val files: Int, val folders: Int, val bytes: Long, val fingerprint: String, val complete: Boolean)

/** Workspace helpers shared by the tools. */
internal object WorkspaceStates {
    /** The top-most folder on the way to [path] that is not there yet (a write would make it), or null. */
    suspend fun firstMissingFolder(workspace: Workspace, path: RelativePath): RelativePath? {
        var at = RelativePath.ROOT
        for (name in path.segments.dropLast(1)) {
            at = at.child(name)
            if (workspace.stat(at) is DocResult.NotFound) return at
        }
        return null
    }

    suspend fun of(workspace: Workspace, path: RelativePath, tree: Boolean = false, hashUpTo: Long? = null): EntryState =
        when (val stat = workspace.stat(path)) {
            is DocResult.Ok -> {
                val e = stat.value
                EntryState(
                    exists = true, isFolder = e.isFolder, sizeBytes = e.sizeBytes, modifiedAt = e.modifiedAt,
                    tree = if (tree && e.isFolder) treeOf(workspace, path, Int.MAX_VALUE) else null,
                    sha256 = if (hashUpTo != null && !e.isFolder && (e.sizeBytes ?: Long.MAX_VALUE) <= hashUpTo) sha256(workspace, path) else null,
                )
            }
            is DocResult.NotFound -> EntryState.ABSENT
            else -> throw ToolCallRejected(OperatorText.problem(stat, q(path.value)))
        }

    /** Walks [path] with [Workspace.list], at most [maxEntries] entries. */
    suspend fun treeOf(workspace: Workspace, path: RelativePath, maxEntries: Int): TreeState {
        val digest = MessageDigest.getInstance("SHA-256")
        var files = 0
        var folders = 0
        var bytes = 0L
        var seen = 0
        val queue = ArrayDeque(listOf(path))
        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            val entries = (workspace.list(dir) as? DocResult.Ok)?.value ?: continue
            for (e in entries) {
                if (++seen > maxEntries) return TreeState(files, folders, bytes, hex(digest.digest()), complete = false)
                digest.update("${e.path.value}|${e.isFolder}|${e.sizeBytes}|${e.modifiedAt}|${e.mimeType}\n".toByteArray())
                if (e.isFolder) {
                    folders++
                    queue.addLast(e.path)
                } else {
                    files++
                    bytes += e.sizeBytes ?: 0
                }
            }
        }
        return TreeState(files, folders, bytes, hex(digest.digest()), complete = true)
    }

    /** SHA-256 of a workspace file, read in chunks; null if it cannot be read. */
    suspend fun sha256(workspace: Workspace, path: RelativePath): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        var offset = 0L
        while (true) {
            val chunk = (workspace.read(path, offset, CHUNK) as? DocResult.Ok)?.value ?: return null
            digest.update(chunk.bytes)
            offset += chunk.bytes.size
            if (!chunk.truncated || chunk.bytes.isEmpty()) break
        }
        return hex(digest.digest())
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    /** SHA-256 of [bytes], as [sha256] of a file gives it. */
    fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun describe(e: EntryState): String = when {
        !e.exists -> "nothing"
        e.isFolder && e.tree != null -> "a folder with ${OperatorText.count(e.tree.files, "file")}, ${size(e.tree.bytes)}"
        e.isFolder -> "a folder"
        else -> "a file of ${size(e.sizeBytes)}"
    }

    fun entryLine(e: DocumentEntry): String = when {
        e.isFolder -> "${e.name}/"
        e.mimeType == LocalWorkspace.LINK_MIME -> "${e.name}  (a link; not usable)"
        else -> "${e.name}  (${size(e.sizeBytes)})"
    }

    fun entryJson(e: DocumentEntry) = buildJsonObject {
        put("path", e.path.value)
        put("folder", e.isFolder)
        e.sizeBytes?.let { put("size", it) }
        e.mimeType?.let { put("mimeType", it) }
        e.modifiedAt?.let { put("modified", Instant.ofEpochMilli(it).toString()) }
    }

    private const val CHUNK = 1L shl 20
}

/** workspace.list */
internal class WorkspaceList(private val d: OperatorToolDependencies) : OperatorTool(
    "workspace.list", "List workspace files",
    "Lists the files and folders directly inside a folder of the workspace, the agents' own storage in this app. Folders end with \"/\".",
    objectSchema { stringProp("path", "Folder inside the workspace, e.g. \"reports/2025\". Omit for the top level.") },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val path = Args(arguments).path("path", RelativePath.ROOT)
        return assessment("List ${OperatorText.path(path)}", prepared { list(path) })
    }

    private suspend fun list(path: RelativePath): ToolOutcome {
        val entries = when (val r = d.workspace.list(path)) {
            is DocResult.Ok -> r.value
            else -> return ToolOutcome.failure(OperatorText.problem(r, "Listing ${OperatorText.path(path)}"))
        }
        val shown = entries.take(d.limits.maxListed)
        val header = "${OperatorText.path(path).replaceFirstChar { it.uppercase() }} holds ${OperatorText.count(entries.size, "entry", "entries")}" +
            (if (shown.size < entries.size) "; the first ${shown.size} are listed" else "") + "."
        val body = shown.joinToString("\n") { WorkspaceStates.entryLine(it) }
        return ToolOutcome.success(
            if (entries.isEmpty()) "${OperatorText.path(path).replaceFirstChar { it.uppercase() }} is empty." else "$header\n$body",
            buildJsonArray { shown.forEach { add(WorkspaceStates.entryJson(it)) } },
        )
    }
}

/** workspace.read */
internal class WorkspaceRead(private val d: OperatorToolDependencies) : OperatorTool(
    "workspace.read", "Read a workspace file",
    "Reads a text file of the workspace (txt, md, csv, json, html and other UTF-8 text). HTML is returned as readable text. " +
        "Long files are read in parts: pass the \"next_offset\" from the answer as \"offset\" to continue. " +
        "\"from_line\"/\"to_line\" return numbered lines, for code.",
    objectSchema("path") {
        stringProp("path", "The file, e.g. \"notes/plan.md\".")
        intProp("offset", "Byte offset to start at. Default 0.", 0, Long.MAX_VALUE)
        intProp("max_bytes", "How many bytes to read at most. Default 32000.", 1, 200_000)
        boolProp("raw_html", "True to get HTML files as written instead of as text. Default false.")
        intProp("from_line", "First line. Default 1.", 1, 10_000_000)
        intProp("to_line", "Last line. Default: the end.", 1, 10_000_000)
    },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val args = Args(arguments)
        val path = args.entryPath("path")
        val fromLine = args.optionalInt("from_line", 1..10_000_000)
        val toLine = args.optionalInt("to_line", 1..10_000_000)
        if (fromLine != null || toLine != null) {
            val from = fromLine ?: 1
            if (toLine != null && toLine < from) throw ToolCallRejected("\"to_line\" is before \"from_line\".")
            return assessment("Read lines of ${q(path.value)}", prepared { lines(path, from, toLine) })
        }
        val offset = args.long("offset", 0, 0..Long.MAX_VALUE)
        val max = args.int("max_bytes", d.limits.readBytes, 1..d.limits.maxReadBytes)
        val raw = args.bool("raw_html", false)
        return assessment("Read ${q(path.value)}", prepared { read(path, offset, max, raw) })
    }

    private suspend fun read(path: RelativePath, offset: Long, max: Int, raw: Boolean): ToolOutcome {
        val content = when (val r = d.workspace.read(path, offset, max.toLong())) {
            is DocResult.Ok -> r.value
            else -> return ToolOutcome.failure(OperatorText.problem(r, "Reading ${q(path.value)}") + WorkspaceHints.similarNames(d.workspace, path, r))
        }
        return TextReads.answer(path.value, content.bytes, offset, content.totalBytes, content.truncated, raw)
    }

    /** Lines [from] to [to] (the end when null), numbered, within the usual read size. */
    private suspend fun lines(path: RelativePath, from: Int, to: Int?): ToolOutcome {
        val content = when (val r = d.workspace.read(path, 0, d.limits.maxEditBytes)) {
            is DocResult.Ok -> r.value
            else -> return ToolOutcome.failure(OperatorText.problem(r, "Reading ${q(path.value)}") + WorkspaceHints.similarNames(d.workspace, path, r))
        }
        val text = OperatorText.decodeText(content.bytes, cutAtEnd = content.truncated)
            ?: return ToolOutcome.failure("${q(path.value)} is not text (${size(content.totalBytes)}); it cannot be read as text.")
        val all = NumberedLines.split(text)
        val total = all.size
        if (total == 0) return ToolOutcome.success("${q(path.value)} is empty.", buildJsonObject { put("path", path.value); put("lines", 0) })
        if (from > total) return ToolOutcome.failure("${q(path.value)} has only ${OperatorText.count(total, "line")}.")
        val last = minOf(to ?: total, total)
        val shown = StringBuilder()
        var end = from - 1
        for (n in from..last) {
            val line = "$n| ${all[n - 1]}\n"
            if (shown.isNotEmpty() && shown.length + line.length > d.limits.readBytes) break
            shown.append(line)
            end = n
        }
        val cut = content.truncated && last == total
        val footer = when {
            end < last -> "[More: read again with from_line ${end + 1}.]"
            cut -> "[The file is larger than ${size(d.limits.maxEditBytes)}; only that much was read.]"
            else -> ""
        }
        return ToolOutcome.success(
            "${q(path.value)} (${OperatorText.count(total, "line")}), lines $from-$end:\n$shown$footer".trimEnd(),
            buildJsonObject {
                put("path", path.value)
                put("from_line", from)
                put("to_line", end)
                put("lines", total)
            },
        )
    }
}

/** Text split into lines as editors number them: "\n" ends a line, a "\r" before it is dropped, no empty last line after a final break. */
internal object NumberedLines {
    fun split(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val lines = text.split('\n').map { it.removeSuffix("\r") }
        return if (text.endsWith('\n')) lines.dropLast(1) else lines
    }

    /** The 1-based line of character [index] in [text]. */
    fun lineAt(text: String, index: Int): Int {
        var line = 1
        for (i in 0 until minOf(index, text.length)) if (text[i] == '\n') line++
        return line
    }
}

/** Hints for a model that named a file that is not there: similar names in the same folder. */
internal object WorkspaceHints {
    /** " Similar names there: ..." for a [result] that found nothing at [path]; empty otherwise or when nothing is similar. */
    suspend fun similarNames(workspace: com.aicontrolcenter.core.operator.Workspace, path: RelativePath, result: DocResult<*>): String {
        if (result !is DocResult.NotFound) return ""
        val entries = (workspace.list(path.parent ?: RelativePath.ROOT) as? DocResult.Ok)?.value ?: return ""
        val names = similar(path.name, entries.filter { it.name != com.aicontrolcenter.core.operator.Workspace.TRASH_FOLDER }.map { if (it.isFolder) it.name + "/" else it.name })
        if (names.isEmpty()) return ""
        val where = path.parent?.takeUnless { it.isRoot }?.let { "in ${q(it.value)}" } ?: "at the top level"
        return " Similar names $where: " + names.joinToString(", ") { q(it) } + "."
    }

    /** Up to [max] of [names] close to [wanted]: same name ignoring case, one contains the other, or a few letters apart. */
    fun similar(wanted: String, names: List<String>, max: Int = 5): List<String> {
        val w = wanted.lowercase()
        val stem = w.substringBeforeLast('.')
        return names.map { it to score(w, stem, it.removeSuffix("/").lowercase()) }
            .filter { it.second <= 3 }
            .sortedBy { it.second }
            .take(max)
            .map { it.first }
    }

    private fun score(w: String, stem: String, name: String): Int {
        if (name == w) return 0
        val nameStem = name.substringBeforeLast('.')
        if (stem.length >= 3 && (nameStem.contains(stem) || stem.contains(nameStem) && nameStem.length >= 3)) return 1
        return EditDistance.of(w, name, 4)
    }
}

/** Levenshtein distance, bounded: anything over [cap] is reported as [cap] + 1. */
internal object EditDistance {
    fun of(a: String, b: String, cap: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > cap) return cap + 1
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            var best = cur[0]
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                if (cur[j] < best) best = cur[j]
            }
            if (best > cap) return cap + 1
            val t = prev; prev = cur; cur = t
        }
        return minOf(prev[b.length], cap + 1)
    }
}

/** How file reads are answered, for the workspace and shared folders alike. */
internal object TextReads {
    fun answer(name: String, bytes: ByteArray, offset: Long, total: Long?, truncated: Boolean, raw: Boolean): ToolOutcome {
        val text = OperatorText.decodeText(bytes, cutAtEnd = truncated)
            ?: return ToolOutcome.failure("${q(name)} is not text (${size(total)}); it cannot be read as text.")
        val used = text.toByteArray(Charsets.UTF_8).size
        val next = offset + used
        val html = !raw && OperatorText.isHtml(name)
        val shown = if (html) HtmlText.convert(text).let { page -> listOfNotNull(page.title?.let { "Title: $it" }, page.text).joinToString("\n\n") } else text
        val more = truncated || (total != null && next < total)
        val header = buildString {
            append(q(name))
            if (total != null) append(" (${size(total)})")
            if (offset > 0 || more) append(", bytes $offset to $next")
            if (html) append(", shown as text")
            append(':')
        }
        val footer = if (more) "\n\n[More follows: read again with offset $next.]" else ""
        return ToolOutcome.success(
            "$header\n$shown$footer",
            buildJsonObject {
                put("path", name)
                put("offset", offset)
                put("next_offset", next)
                total?.let { put("total_bytes", it) }
                put("more", more)
            },
        )
    }
}

/** workspace.search */
internal class WorkspaceSearch(private val d: OperatorToolDependencies) : OperatorTool(
    "workspace.search", "Search the workspace",
    "Finds files and folders whose name contains the text, then lines of text files that contain it (ignoring case).",
    objectSchema("query") {
        stringProp("query", "The text to look for.")
        stringProp("under", "Only search inside this folder. Omit for the whole workspace.")
        intProp("max_results", "At most this many hits. Default 50.", 1, 200)
    },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val args = Args(arguments)
        val query = args.text("query", 200)!!
        val under = args.path("under", RelativePath.ROOT)
        val max = args.int("max_results", 50, 1..200)
        return assessment("Search ${OperatorText.path(under)} for ${q(query)}", prepared { search(query, under, max) })
    }

    private suspend fun search(query: String, under: RelativePath, max: Int): ToolOutcome {
        val hits = when (val r = d.workspace.search(query, under, max)) {
            is DocResult.Ok -> r.value
            else -> return ToolOutcome.failure(OperatorText.problem(r, "Searching ${OperatorText.path(under)}"))
        }
        if (hits.isEmpty()) return ToolOutcome.success("Nothing in ${OperatorText.path(under)} matches ${q(query)}.")
        val lines = hits.joinToString("\n") { h -> if (h.line == null) "${h.path.value}  (name)" else "${h.path.value}:${h.line}: ${h.excerpt.orEmpty()}" }
        return ToolOutcome.success(
            "${OperatorText.count(hits.size, "hit")} for ${q(query)}${if (hits.size >= max) " (the limit; there may be more)" else ""}:\n$lines",
            buildJsonArray {
                hits.forEach { h ->
                    addJsonObject {
                        put("path", h.path.value)
                        h.line?.let { put("line", it) }
                        h.excerpt?.let { put("excerpt", it) }
                    }
                }
            },
        )
    }
}

/** workspace.write */
internal class WorkspaceWrite(private val d: OperatorToolDependencies) : OperatorTool(
    "workspace.write", "Write a workspace file",
    "Creates a text file in the workspace (missing folders are created), or replaces an existing one when \"overwrite\" is true; " +
        "the replaced file is kept in the workspace trash. Use it for txt, md, csv, json and html documents.",
    objectSchema("path", "content") {
        stringProp("path", "The file to write, e.g. \"reports/summary.md\".")
        stringProp("content", "The complete text of the file.")
        boolProp("overwrite", "True to replace an existing file. Default false: an existing file is left alone and the call fails, unless this objective wrote it.")
    },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val args = Args(arguments)
        val path = args.entryPath("path")
        val content = args.text("content", d.limits.maxWriteChars, required = false) ?: throw ToolCallRejected("\"content\" is required.")
        val bytes = content.toByteArray(Charsets.UTF_8)
        val before = WorkspaceStates.of(d.workspace, path)
        // A file this objective wrote itself may be replaced without "overwrite", as a script may (bench p9: one wasted call each time).
        val own = before.exists && d.taskFiles.owns(TaskFiles.scopeOf(context), path)
        val overwrite = args.bool("overwrite", false) || own
        val details = listOf("File: ${q(path.value)} in the workspace", "New content: ${size(bytes.size.toLong())}, ${preview(content)}")
        return when {
            before.isFolder -> assessment("Write ${q(path.value)}", failing("${q(path.value)} is a folder; choose a file name."), details)
            // Emptying a file this objective did not write loses the owner's text from view (bench p9, run 3): never by a write.
            before.exists && !own && bytes.isEmpty() && (before.sizeBytes ?: 1L) > 0L -> assessment(
                "Write ${q(path.value)}",
                failing("Writing no text would empty ${q(path.value)}; nothing was written. Read it with workspace_read, or write the full new text."),
                details,
            )
            // Bench p12, run 1: the same script written 3 times, each answered "Replaced" with another copy in the trash.
            before.exists && before.sizeBytes == bytes.size.toLong() && WorkspaceStates.sha256(d.workspace, path) == WorkspaceStates.sha256(bytes) -> assessment(
                "Write ${q(path.value)} (it already has exactly this text)",
                prepared(check = { before.changeTo(WorkspaceStates.of(d.workspace, path), q(path.value)) }) {
                    ToolOutcome.success(unchanged(path.value), buildJsonObject { put(UNCHANGED, true) })
                },
                details,
            )
            before.exists && !overwrite -> assessment(
                "Write ${q(path.value)}",
                failing("${q(path.value)} already exists; nothing was written. Pass \"overwrite\": true to replace it, or choose another name."),
                details,
            )
            else -> {
                val replaced = if (before.exists) 1 else 0
                val risk = BulkRule.risk(d, context, replaced)
                val newFolder = if (before.exists) null else WorkspaceStates.firstMissingFolder(d.workspace, path)
                assessment(
                    if (before.exists) "Replace the workspace file ${q(path.value)} (${size(before.sizeBytes)}) with new text (${size(bytes.size.toLong())}); " +
                        "the current file goes to the workspace trash"
                    else "Create the workspace file ${q(path.value)} (${size(bytes.size.toLong())})",
                    prepared(check = { before.changeTo(WorkspaceStates.of(d.workspace, path), q(path.value)) }) { ctx ->
                        BulkRule.take(d, ctx, replaced, risk)?.let { return@prepared ToolOutcome.failure(it) }
                        when (val r = d.workspace.write(path, bytes, overwrite = before.exists)) {
                            is DocResult.Ok -> {
                                // What the task wrote itself: a later edit of exactly this version does not keep it again.
                                d.ownVersions.wrote(OwnVersions.author(ctx), path, WorkspaceStates.sha256(bytes), r.value.sizeBytes, r.value.modifiedAt, d.clock.now())
                                d.taskFiles.wrote(TaskFiles.scopeOf(ctx), path)
                                newFolder?.let { d.taskFiles.madeFolder(TaskFiles.scopeOf(ctx), it) }
                                ToolOutcome.success(
                                    if (before.exists) "Replaced ${q(path.value)} (${size(r.value.sizeBytes)}); the previous version is in the workspace trash (workspace_restore lists it)."
                                    else "Created ${q(path.value)} (${size(r.value.sizeBytes)}).",
                                )
                            }
                            else -> ToolOutcome.failure(OperatorText.problem(r, "Writing ${q(path.value)}"))
                        }
                    },
                    details + listOfNotNull(
                        if (before.exists) KEPT_IN_TRASH else null,
                        BulkRule.detail(d, context, replaced),
                    ),
                    risk = risk,
                )
            }
        }
    }

    companion object {
        /** The start of a text for a details line, exact. */
        fun preview(text: String, chars: Int = 300): String =
            if (text.length <= chars) "text: ${com.aicontrolcenter.core.operator.PreviewText.quoted(text)}"
            else "starting: ${com.aicontrolcenter.core.operator.PreviewText.quoted(text.take(chars))} (+${text.length - chars} more characters)"

        /** The details line of a call that replaces a workspace file. */
        const val KEPT_IN_TRASH = "The file it replaces is kept in the workspace trash, from where it can be restored."

        /** The data key of a write that found the file already as asked: nothing was written ([com.aicontrolcenter.framework.orchestration.ChangeLedger]). */
        const val UNCHANGED = "unchanged"

        /** The answer to a write of the text the file already has: shorter than "Replaced ...", and no copy goes to the trash. */
        fun unchanged(path: String): String = "Nothing changed: ${q(path)} already has exactly this text."
    }
}

/** workspace.append */
internal class WorkspaceAppend(private val d: OperatorToolDependencies) : OperatorTool(
    "workspace.append", "Add to a workspace file",
    "Adds text at the end of a workspace file, creating it if it does not exist. Include a line break at the start or end if you need one.",
    objectSchema("path", "content") {
        stringProp("path", "The file, e.g. \"log.md\".")
        stringProp("content", "The text to add.")
    },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val args = Args(arguments)
        val path = args.entryPath("path")
        val content = args.text("content", d.limits.maxWriteChars)!!
        val bytes = content.toByteArray(Charsets.UTF_8)
        val before = WorkspaceStates.of(d.workspace, path)
        val details = listOf("File: ${q(path.value)} in the workspace", "Added: ${size(bytes.size.toLong())}, ${WorkspaceWrite.preview(content)}")
        if (before.isFolder) return assessment("Add text to ${q(path.value)}", failing("${q(path.value)} is a folder."), details)
        val newFolder = if (before.exists) null else WorkspaceStates.firstMissingFolder(d.workspace, path)
        return assessment(
            if (before.exists) "Add ${size(bytes.size.toLong())} of text to the end of the workspace file ${q(path.value)}"
            else "Create the workspace file ${q(path.value)} with ${size(bytes.size.toLong())} of text",
            prepared(check = { before.changeTo(WorkspaceStates.of(d.workspace, path), q(path.value)) }) { ctx ->
                when (val r = d.workspace.append(path, bytes)) {
                    is DocResult.Ok -> {
                        // Only a file this call created becomes the objective's: adding to the owner's file leaves it the owner's.
                        if (!before.exists) {
                            d.taskFiles.wrote(TaskFiles.scopeOf(ctx), path)
                            newFolder?.let { d.taskFiles.madeFolder(TaskFiles.scopeOf(ctx), it) }
                        }
                        ToolOutcome.success("Added ${size(bytes.size.toLong())} to ${q(path.value)}; it now has ${size(r.value.sizeBytes)}.")
                    }
                    else -> ToolOutcome.failure(OperatorText.problem(r, "Adding to ${q(path.value)}"))
                }
            },
            details,
        )
    }
}

/** workspace.replace_text */
internal class WorkspaceReplaceText(private val d: OperatorToolDependencies) : OperatorTool(
    "workspace.replace_text", "Edit a workspace file",
    "Replaces every occurrence of an exact piece of text in a workspace text file. With \"expected_count\", nothing changes unless " +
        "exactly that many occurrences are found. The version from before the edit is kept in the workspace trash; a version the " +
        "same task wrote itself in the last ${ConsequentialControls.BULK_WINDOW_MS / 60_000} minutes is not kept again, unless " +
        "workspace_export shared it since.",
    objectSchema("path", "find", "replace") {
        stringProp("path", "The text file.")
        stringProp("find", "The exact text to find (case-sensitive).")
        stringProp("replace", "The text to put in its place; may be empty.")
        intProp("expected_count", "Optional: how many occurrences you expect.", 1, 100_000)
    },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val args = Args(arguments)
        val path = args.entryPath("path")
        val find = args.text("find", 10_000)!!
        val replacement = args.string("replace") ?: throw ToolCallRejected("\"replace\" is required.")
        if (replacement.length > d.limits.maxWriteChars) throw ToolCallRejected("\"replace\" is longer than ${d.limits.maxWriteChars} characters.")
        val expected = args.optionalInt("expected_count", 1..100_000)
        val details = listOf("File: ${q(path.value)} in the workspace", "Find: ${q(find)}", "Replace with: ${q(replacement)}")
        val summary = "Replace ${q(find)} with ${q(replacement)} in the workspace file ${q(path.value)}"
        val before = WorkspaceStates.of(d.workspace, path, hashUpTo = d.limits.maxCopyBytes)
        if (!before.exists || before.isFolder) return assessment(summary, failing("There is no file ${q(path.value)}."), details)
        val fileSize = before.sizeBytes ?: 0
        if (fileSize > d.limits.maxEditBytes) {
            return assessment(summary, failing("${q(path.value)} is larger than ${size(d.limits.maxEditBytes)}, too large to edit this way."), details)
        }
        val text = (d.workspace.read(path, 0, fileSize.coerceAtLeast(1)) as? DocResult.Ok)?.value?.bytes
            ?.let { OperatorText.decodeText(it, cutAtEnd = false) }
            ?: return assessment(summary, failing("${q(path.value)} is not a text file that can be edited."), details)
        val count = text.windowedCount(find)
        return when {
            count == 0 -> assessment(summary, failing("${q(find)} does not occur in ${q(path.value)}; nothing was changed."), details)
            expected != null && count != expected ->
                assessment(summary, failing("${q(find)} occurs ${OperatorText.count(count, "time")} in ${q(path.value)}, not $expected; nothing was changed."), details)
            else -> {
                val risk = BulkRule.risk(d, context, 1)
                // The version being edited is kept in the trash, unless it is one this same task wrote itself a short while ago.
                val ownNow = d.ownVersions.isOwn(OwnVersions.author(context), path, before, d.clock.now())
                assessment(
                    "Replace ${OperatorText.count(count, "occurrence")} of ${q(find)} with ${q(replacement)} in the workspace file ${q(path.value)}" +
                        if (ownNow) "" else "; the version before the edit is kept in the workspace trash",
                    prepared(check = { before.changeTo(WorkspaceStates.of(d.workspace, path, hashUpTo = d.limits.maxCopyBytes), q(path.value)) }) { ctx ->
                        BulkRule.take(d, ctx, 1, risk)?.let { return@prepared ToolOutcome.failure(it) }
                        val author = OwnVersions.author(ctx)
                        // Decided again now: the minutes may have passed while the owner was asked.
                        val own = before.sha256?.takeIf { d.ownVersions.isOwn(author, path, before, d.clock.now()) }
                        // And once more when the workspace has the change lock: this call waits for it as long as a shell command
                        // runs, and meanwhile workspace_export (which does not wait) may have handed this version to another app.
                        var keptAfterAll = false
                        val stillOwn = { d.ownVersions.isOwn(author, path, before, d.clock.now()).also { if (!it) keptAfterAll = true } }
                        when (val r = d.workspace.replaceText(path, find, replacement, expectedCount = count, ownVersionSha256 = own, stillOwn = stillOwn)) {
                            is DocResult.Ok -> {
                                remember(author, path, text.replace(find, replacement))
                                ToolOutcome.success(
                                    "Replaced ${OperatorText.count(r.value, "occurrence")} in ${q(path.value)}. " +
                                        if (own == null || keptAfterAll) "The version from before this edit is in the workspace trash (workspace_restore lists it)."
                                        else "The version from before this edit was one ${ctx.agent.name} wrote itself minutes ago, so it was not kept again.",
                                )
                            }
                            else -> ToolOutcome.failure(OperatorText.problem(r, "Editing ${q(path.value)}"))
                        }
                    },
                    details + listOfNotNull(if (ownNow) ownVersion(context) else KEPT_IN_TRASH, BulkRule.detail(d, context, 1)),
                    risk = risk,
                )
            }
        }
    }

    /** Notes the version the edit produced as the task's own, when the file now is what the edit made of the text it was checked with. */
    private suspend fun remember(author: String, path: RelativePath, updated: String) {
        val bytes = updated.toByteArray(Charsets.UTF_8)
        val now = try {
            WorkspaceStates.of(d.workspace, path)
        } catch (e: ToolCallRejected) {
            // The edit is done; a file that cannot be looked at any more is simply not remembered.
            EntryState.ABSENT
        }
        if (now.exists && !now.isFolder && now.sizeBytes == bytes.size.toLong()) {
            d.ownVersions.wrote(author, path, WorkspaceStates.sha256(bytes), now.sizeBytes, now.modifiedAt, d.clock.now())
        } else {
            d.ownVersions.forget(path)
        }
    }

    private fun ownVersion(context: ToolContext): String =
        "The version before this edit is one ${context.agent.name} wrote itself less than ${ConsequentialControls.BULK_WINDOW_MS / 60_000} minutes ago" +
            "${if (context.taskId != null) " in this task" else ""}, so it is not kept again. Versions it did not write itself are kept in the workspace trash."

    companion object {
        /** The details line of an edit that keeps the version it replaces. */
        const val KEPT_IN_TRASH = "The version before this edit is kept in the workspace trash, from where it can be restored."
    }

    private fun String.windowedCount(find: String): Int {
        var count = 0
        var at = indexOf(find)
        while (at >= 0) {
            count++
            at = indexOf(find, at + find.length)
        }
        return count
    }
}

/** workspace.edit: several exact find/replace edits of one text file, all applied together or none. */
internal class WorkspaceEdit(private val d: OperatorToolDependencies) : OperatorTool(
    "workspace.edit", "Edit a workspace file in places",
    "Changes a workspace text file with exact find/replace pairs, in order, all or none. Each \"find\" must occur exactly once " +
        "(add a nearby line to make it unique); otherwise nothing changes and the answer says which edit failed.",
    objectSchema("path", "edits") {
        stringProp("path", "The text file, e.g. \"main.py\".")
        putJsonObject("edits") {
            put("type", "array")
            put("maxItems", MAX_EDITS)
            put("description", "The changes, in order.")
            putJsonObject("items") {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("find") { put("type", "string"); put("description", "Exact text now in the file.") }
                    putJsonObject("replace") { put("type", "string"); put("description", "Its new text; may be empty.") }
                }
                putJsonArray("required") { add("find"); add("replace") }
                put("additionalProperties", false)
            }
        }
    },
) {
    /** One requested change. */
    data class Edit(val find: String, val replace: String)

    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val args = Args(arguments)
        val path = args.entryPath("path")
        val edits = edits(args)
        val details = listOf("File: ${q(path.value)} in the workspace") + edits.mapIndexed { i, e ->
            "Edit ${i + 1}: find ${WorkspaceWrite.preview(e.find, 200)}; replace with ${WorkspaceWrite.preview(e.replace, 200)}"
        }
        val summary = "Make ${OperatorText.count(edits.size, "edit")} in the workspace file ${q(path.value)}"
        val before = WorkspaceStates.of(d.workspace, path, hashUpTo = d.limits.maxCopyBytes)
        if (!before.exists || before.isFolder) {
            val hint = WorkspaceHints.similarNames(d.workspace, path, DocResult.NotFound(path.value))
            return assessment(summary, failing("There is no file ${q(path.value)}.$hint"), details)
        }
        val fileSize = before.sizeBytes ?: 0
        if (fileSize > d.limits.maxEditBytes) {
            return assessment(summary, failing("${q(path.value)} is larger than ${size(d.limits.maxEditBytes)}, too large to edit this way."), details)
        }
        val text = (d.workspace.read(path, 0, fileSize.coerceAtLeast(1)) as? DocResult.Ok)?.value?.bytes
            ?.let { OperatorText.decodeText(it, cutAtEnd = false) }
            ?: return assessment(summary, failing("${q(path.value)} is not a text file that can be edited."), details)
        val applied = when (val r = apply(text, edits, path.value)) {
            is Applied.Done -> r
            is Applied.Problem -> return assessment(summary, failing(r.message), details)
        }
        if (applied.text == text) {
            return assessment(summary, prepared { ToolOutcome.success("No change: the edits leave ${q(path.value)} as it was.") }, details)
        }
        if (applied.text.toByteArray(Charsets.UTF_8).size > d.limits.maxEditBytes) {
            return assessment(summary, failing("After these edits ${q(path.value)} would be larger than ${size(d.limits.maxEditBytes)}; nothing was changed."), details)
        }
        val risk = BulkRule.risk(d, context, 1)
        val ownNow = d.ownVersions.isOwn(OwnVersions.author(context), path, before, d.clock.now())
        return assessment(
            summary + if (ownNow) "" else "; the version before the edit is kept in the workspace trash",
            prepared(check = { before.changeTo(WorkspaceStates.of(d.workspace, path, hashUpTo = d.limits.maxCopyBytes), q(path.value)) }) { ctx ->
                BulkRule.take(d, ctx, 1, risk)?.let { return@prepared ToolOutcome.failure(it) }
                val author = OwnVersions.author(ctx)
                val own = before.sha256?.takeIf { d.ownVersions.isOwn(author, path, before, d.clock.now()) }
                var keptAfterAll = false
                val stillOwn = { d.ownVersions.isOwn(author, path, before, d.clock.now()).also { if (!it) keptAfterAll = true } }
                // The whole file as it was checked is replaced by the whole edited file: when anything changed it in
                // between, nothing matches and nothing is written.
                when (val r = d.workspace.replaceText(path, text, applied.text, expectedCount = 1, ownVersionSha256 = own, stillOwn = stillOwn)) {
                    is DocResult.Ok -> {
                        rememberVersion(author, path, applied.text)
                        val at = applied.lines.distinct()
                        ToolOutcome.success(
                            "Edited ${q(path.value)}: ${OperatorText.count(edits.size, "change")} (at line${if (at.size == 1) "" else "s"} " +
                                at.joinToString(", ") + "); it now has ${OperatorText.count(NumberedLines.split(applied.text).size, "line")}. " +
                                if (own == null || keptAfterAll) "The version before is in the workspace trash." else "",
                            buildJsonObject {
                                put("path", path.value)
                                put("edits", edits.size)
                            },
                        )
                    }
                    else -> ToolOutcome.failure(OperatorText.problem(r, "Editing ${q(path.value)}"))
                }
            },
            details + listOfNotNull(if (ownNow) null else WorkspaceReplaceText.KEPT_IN_TRASH, BulkRule.detail(d, context, 1)),
            risk = risk,
        )
    }

    private suspend fun rememberVersion(author: String, path: RelativePath, updated: String) {
        val bytes = updated.toByteArray(Charsets.UTF_8)
        val now = try {
            WorkspaceStates.of(d.workspace, path)
        } catch (e: ToolCallRejected) {
            EntryState.ABSENT
        }
        if (now.exists && !now.isFolder && now.sizeBytes == bytes.size.toLong()) {
            d.ownVersions.wrote(author, path, WorkspaceStates.sha256(bytes), now.sizeBytes, now.modifiedAt, d.clock.now())
        } else {
            d.ownVersions.forget(path)
        }
    }

    private fun edits(args: Args): List<Edit> {
        val raw = args.element("edits") ?: throw ToolCallRejected("\"edits\" is required.")
        if (raw !is JsonArray || raw.isEmpty()) throw ToolCallRejected("\"edits\" must be a list of {\"find\": ..., \"replace\": ...}.")
        if (raw.size > MAX_EDITS) throw ToolCallRejected("\"edits\" may hold at most $MAX_EDITS edits; make several calls.")
        return raw.mapIndexed { i, item ->
            val o = item as? JsonObject ?: throw ToolCallRejected("Edit ${i + 1} must be {\"find\": ..., \"replace\": ...}.")
            val find = (o["find"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw ToolCallRejected("Edit ${i + 1} has no \"find\" text.")
            val replace = (o["replace"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw ToolCallRejected("Edit ${i + 1} has no \"replace\" text (use \"\" to delete).")
            if (find.isEmpty()) throw ToolCallRejected("Edit ${i + 1}: \"find\" is empty.")
            if (find.length > MAX_FIND) throw ToolCallRejected("Edit ${i + 1}: \"find\" is longer than $MAX_FIND characters.")
            if (replace.length > d.limits.maxWriteChars) throw ToolCallRejected("Edit ${i + 1}: \"replace\" is longer than ${d.limits.maxWriteChars} characters.")
            Edit(find, replace)
        }
    }

    internal sealed interface Applied {
        /** The edited [text], and the line each edit landed on in it. */
        data class Done(val text: String, val lines: List<Int>) : Applied

        data class Problem(val message: String) : Applied
    }

    companion object {
        const val MAX_EDITS = 20
        const val MAX_FIND = 10_000

        /** [edits] applied in order to [original]; a [Applied.Problem] names the first that does not match exactly once. */
        fun apply(original: String, edits: List<Edit>, name: String): Applied {
            var text = original
            val at = ArrayList<Int>()
            for ((i, e) in edits.withIndex()) {
                val which = if (edits.size == 1) "The edit" else "Edit ${i + 1} of ${edits.size}"
                val first = text.indexOf(e.find)
                if (first < 0) return Applied.Problem("$which: its \"find\" text is not in ${q(name)}; nothing was changed." + nearest(text, e.find))
                val second = text.indexOf(e.find, first + 1)
                if (second >= 0) {
                    val lines = occurrences(text, e.find).take(4).map { NumberedLines.lineAt(text, it) }
                    val count = occurrences(text, e.find).size
                    return Applied.Problem(
                        "$which: its \"find\" text occurs $count times in ${q(name)} (lines ${lines.joinToString(", ")}${if (count > lines.size) ", ..." else ""}); " +
                            "include a nearby line so it occurs once. Nothing was changed.",
                    )
                }
                text = text.substring(0, first) + e.replace + text.substring(first + e.find.length)
                at += NumberedLines.lineAt(text, first)
            }
            return Applied.Done(text, at)
        }

        private fun occurrences(text: String, find: String): List<Int> {
            val found = ArrayList<Int>()
            var i = text.indexOf(find)
            while (i >= 0) {
                found += i
                i = text.indexOf(find, i + 1)
            }
            return found
        }

        /** " The closest line is 14: ..." for the first non-blank line of [find], when one is close enough to help. */
        internal fun nearest(text: String, find: String): String {
            val wanted = find.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return ""
            val lines = NumberedLines.split(text)
            if (lines.isEmpty() || lines.size > 20_000) return ""
            // Spaces at the start or end of a line are the usual reason a copied line does not match.
            lines.indexOfFirst { it.trim() == wanted }.takeIf { it >= 0 }?.let { i ->
                return " Line ${i + 1} matches if spaces are ignored: ${q(lines[i].take(200))}. Copy the text exactly, spaces included."
            }
            val probe = wanted.take(200)
            val cap = maxOf(3, probe.length / 2)
            var best = -1
            var bestDistance = Int.MAX_VALUE
            for ((i, line) in lines.withIndex()) {
                val candidate = line.trim().take(200)
                if (candidate.isEmpty()) continue
                val distance = EditDistance.of(probe, candidate, cap)
                if (distance < bestDistance) {
                    best = i
                    bestDistance = distance
                }
            }
            if (best < 0 || bestDistance > cap) return ""
            return " The closest line is ${best + 1}: ${q(lines[best].take(200))}."
        }
    }
}

/** workspace.make_folder */
internal class WorkspaceMakeFolder(private val d: OperatorToolDependencies) : OperatorTool(
    "workspace.make_folder", "Make a workspace folder",
    "Creates a folder in the workspace, with any missing parent folders. An existing folder is left as it is.",
    objectSchema("path") { stringProp("path", "The folder, e.g. \"projects/trip\".") },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val path = Args(arguments).entryPath("path")
        val before = WorkspaceStates.of(d.workspace, path)
        val summary = "Create the workspace folder ${q(path.value)}"
        return when {
            before.exists && !before.isFolder -> assessment(summary, failing("A file called ${q(path.value)} already exists."))
            before.exists -> assessment(summary, prepared { ToolOutcome.success("The folder ${q(path.value)} already exists.") })
            else -> assessment(
                summary,
                prepared(check = { before.changeTo(WorkspaceStates.of(d.workspace, path), q(path.value)) }) { ctx ->
                    val made = WorkspaceStates.firstMissingFolder(d.workspace, path.child("x")) ?: path
                    when (val r = d.workspace.makeFolder(path)) {
                        is DocResult.Ok -> {
                            d.taskFiles.madeFolder(TaskFiles.scopeOf(ctx), made)
                            ToolOutcome.success("Created the folder ${q(path.value)}.")
                        }
                        else -> ToolOutcome.failure(OperatorText.problem(r, "Creating ${q(path.value)}"))
                    }
                },
            )
        }
    }
}

/** workspace.move */
internal class WorkspaceMove(private val d: OperatorToolDependencies) : OperatorTool(
    "workspace.move", "Move or rename in the workspace",
    "Moves or renames a file or folder inside the workspace. \"to\" is the new full path, not a folder to move into. " +
        "An existing file at \"to\" is replaced only with \"overwrite\": true (it is kept in the workspace trash); a folder is never replaced.",
    objectSchema("from", "to") {
        stringProp("from", "What to move, e.g. \"draft.md\".")
        stringProp("to", "Its new path, e.g. \"archive/2025/draft.md\".")
        boolProp("overwrite", "True to replace an existing file at \"to\". Default false.")
    },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val args = Args(arguments)
        val from = args.entryPath("from")
        val to = args.entryPath("to")
        val overwrite = args.bool("overwrite", false)
        if (from == to) throw ToolCallRejected("\"from\" and \"to\" are the same path.")
        if (to.value.startsWith(from.value + "/")) throw ToolCallRejected("A folder cannot be moved into itself.")
        val source = WorkspaceStates.of(d.workspace, from, tree = true)
        val target = WorkspaceStates.of(d.workspace, to)
        val verb = if (from.parent == to.parent) "Rename" else "Move"
        val summary = "$verb ${q(from.value)} to ${q(to.value)} in the workspace"
        val details = listOf("From: ${q(from.value)}, ${WorkspaceStates.describe(source)}", "To: ${q(to.value)}, now ${WorkspaceStates.describe(target)}")
        return when {
            !source.exists -> assessment(summary, failing("There is nothing at ${q(from.value)}."), details)
            target.exists && (!overwrite || target.isFolder || source.isFolder) -> assessment(
                summary,
                failing("${q(to.value)} already exists; nothing was moved." + if (!overwrite && !target.isFolder && !source.isFolder) " Pass \"overwrite\": true to replace that file." else ""),
                details,
            )
            else -> {
                // At most one file is replaced; it is kept in the trash and counted by the bulk rule.
                val replaced = if (target.exists) 1 else 0
                val risk = BulkRule.risk(d, context, replaced)
                assessment(
                    summary + if (replaced == 1) ", replacing the file there (${size(target.sizeBytes)}), which goes to the workspace trash" else "",
                    prepared(check = {
                        source.changeTo(WorkspaceStates.of(d.workspace, from, tree = true), q(from.value))
                            ?: target.changeTo(WorkspaceStates.of(d.workspace, to), q(to.value))
                    }) { ctx ->
                        BulkRule.take(d, ctx, replaced, risk)?.let { return@prepared ToolOutcome.failure(it) }
                        when (val r = d.workspace.move(from, to, overwrite = target.exists)) {
                            is DocResult.Ok -> ToolOutcome.success(
                                "Moved ${q(from.value)} to ${q(to.value)}." + if (replaced == 1) " The file it replaced is in the workspace trash." else "",
                            )
                            else -> ToolOutcome.failure(OperatorText.problem(r, "Moving ${q(from.value)}"))
                        }
                    },
                    details + listOfNotNull(if (replaced == 1) WorkspaceWrite.KEPT_IN_TRASH else null, BulkRule.detail(d, context, replaced)),
                    risk = risk,
                )
            }
        }
    }
}

/** workspace.trash */
internal class WorkspaceTrash(private val d: OperatorToolDependencies) : OperatorTool(
    "workspace.trash", "Move to the workspace trash",
    "Moves files or folders of the workspace to its trash, from where workspace_restore can bring them back. " +
        "It runs without asking the owner.",
    objectSchema("paths") { stringArrayProp("paths", "The files or folders to trash, e.g. [\"old.md\", \"drafts\"].", 100) },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val raw = Args(arguments).strings("paths", 100, RelativePath.MAX_LENGTH) ?: throw ToolCallRejected("\"paths\" is required.")
        if (raw.isEmpty()) throw ToolCallRejected("\"paths\" is empty.")
        val paths = raw.map { Args.entryPathOf(it, "paths") }.distinct()
        paths.firstOrNull { p -> paths.any { other -> other != p && p.value.startsWith(other.value + "/") } }?.let { inner ->
            throw ToolCallRejected("${q(inner.value)} is inside another path of the list; list only the outer one.")
        }
        val states = paths.map { it to WorkspaceStates.of(d.workspace, it, tree = true) }
        val files = states.sumOf { (_, s) -> if (s.isFolder) s.tree?.files ?: 0 else if (s.exists) 1 else 0 }
        val bytes = states.sumOf { (_, s) -> if (s.isFolder) s.tree?.bytes ?: 0 else s.sizeBytes ?: 0 }
        val details = states.map { (p, s) -> "${q(p.value)}: ${WorkspaceStates.describe(s)}" }
        val summary = "Move ${OperatorText.count(paths.size, "item")} (${OperatorText.count(files, "file")}, ${size(bytes)}) to the workspace trash"
        states.firstOrNull { !it.second.exists }?.let { (p, _) -> return assessment(summary, failing("There is nothing at ${q(p.value)}; nothing was trashed."), details) }
        val risk = BulkRule.risk(d, context, files)
        return assessment(
            summary,
            prepared(check = {
                states.firstNotNullOfOrNull { (p, s) -> s.changeTo(WorkspaceStates.of(d.workspace, p, tree = true), q(p.value)) }
            }) { ctx ->
                BulkRule.take(d, ctx, files, risk)?.let { return@prepared ToolOutcome.failure(it) }
                val done = ArrayList<TrashItem>()
                for ((p, _) in states) {
                    when (val r = d.workspace.trash(p)) {
                        is DocResult.Ok -> done += r.value
                        else -> return@prepared ToolOutcome.failure(
                            "Moved ${done.size} of ${paths.size} to the trash${trashed(done)}; then stopped. " + OperatorText.problem(r, "Trashing ${q(p.value)}"),
                        )
                    }
                }
                ToolOutcome.success(
                    "Moved ${OperatorText.count(done.size, "item")} to the trash${trashed(done)}.",
                    buildJsonArray { done.forEach { addJsonObject { put("id", it.id); put("originalPath", it.originalPath) } } },
                )
            },
            details + listOfNotNull(BulkRule.detail(d, context, files)),
            risk = risk,
        )
    }

    private fun trashed(items: List<TrashItem>): String =
        if (items.isEmpty()) "" else " (" + items.joinToString(", ") { "${q(it.originalPath)} as ${it.id}" } + ")"
}

/** workspace.restore */
internal class WorkspaceRestore(private val d: OperatorToolDependencies) : OperatorTool(
    "workspace.restore", "Restore from the workspace trash",
    "Puts an item from the workspace trash back where it was. Call without \"id\" to list the trash.",
    objectSchema { stringProp("id", "The trash item's id, from the list.") },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val id = Args(arguments).string("id")?.trim()
        // Looking changes nothing: neither the listing nor the leftovers figure tidies the trash (an assessment has no side effects).
        if (id.isNullOrEmpty()) {
            // The leftovers first: that look waits for a change under way, so the listing after it shows where it ended.
            val (leftovers, looked) = TrashText.leftoversNow(d.workspace)
            val items = (d.workspace.listTrash() as? DocResult.Ok)?.value.orEmpty()
            // Listing the trash is a read; nothing is restored.
            return assessment("List the workspace trash", prepared { ToolOutcome.success(TrashText.list(items, leftovers, looked)) }, risk = RiskLevel.MODIFYING)
        }
        val items = (d.workspace.listTrash() as? DocResult.Ok)?.value.orEmpty()
        val item = items.firstOrNull { it.id == id } ?: run {
            val (leftovers, looked) = TrashText.leftoversNow(d.workspace)
            return assessment("Restore trash item ${q(id)}", failing("There is no item ${q(id)} in the trash. ${TrashText.list(items, leftovers, looked)}"))
        }
        val original = RelativePath.parse(item.originalPath) as? RelativePath.Check.Valid
            ?: return assessment("Restore trash item ${q(id)}", failing("The trash record of ${q(id)} is damaged."))
        val target = WorkspaceStates.of(d.workspace, original.path)
        val summary = "Restore ${q(item.originalPath)} (${if (item.isFolder) "folder" else "file"}, ${size(item.sizeBytes)}) from the workspace trash" +
            if (item.recovered) " to the top of the workspace (where it was before is not known)" else ""
        if (target.exists) return assessment(summary, failing("Something is at ${q(item.originalPath)} now; move it away first."))
        return assessment(
            summary,
            prepared(check = {
                val still = (d.workspace.listTrash() as? DocResult.Ok)?.value?.firstOrNull { it.id == id }
                when {
                    still != item -> "the trash item ${q(id)} is gone or changed"
                    else -> target.changeTo(WorkspaceStates.of(d.workspace, original.path), q(item.originalPath))
                }
            }) {
                when (val r = d.workspace.restore(id)) {
                    is DocResult.Ok -> ToolOutcome.success("Restored ${q(item.originalPath)}.")
                    else -> ToolOutcome.failure(OperatorText.problem(r, "Restoring ${q(item.originalPath)}"))
                }
            },
        )
    }
}

/** Trash descriptions. */
internal object TrashText {
    fun line(item: TrashItem): String =
        "${item.id}: ${q(item.originalPath)} (${if (item.isFolder) "folder" else "file"}, ${size(item.sizeBytes)}), trashed ${Instant.ofEpochMilli(item.trashedAt)}" +
            if (item.recovered) "; found without its record, so where it was is not known: it is restored to the top of the workspace" else ""

    /**
     * The trash in words. [leftoverBytes]: what lies under the trash folder without being an item
     * ([Workspace.trashLeftovers]); with any of it, of whatever size, the trash is never called
     * empty. Nor is it when the leftovers were not [looked] at (a shell command held the
     * workspace): then only what is listed is said.
     */
    fun list(items: List<TrashItem>, leftoverBytes: Long? = null, looked: Boolean = true): String = when {
        items.isEmpty() && leftoverBytes == null -> if (looked) "The workspace trash is empty." else "The workspace trash lists no items."
        items.isEmpty() -> "The workspace trash lists no items. ${leftovers(leftoverBytes!!, also = false)}"
        else -> "The workspace trash holds ${OperatorText.count(items.size, "item")}:\n" + items.joinToString("\n") { line(it) } +
            (leftoverBytes?.let { "\n" + leftovers(it, also = true) } ?: "")
    }

    /**
     * What an agent is told about leftovers: they exist, cannot be restored, and only the owner
     * clears them. Their size is named when they have one, never "0 bytes".
     */
    fun leftovers(bytes: Long, also: Boolean): String =
        "It ${if (also) "also " else ""}holds leftovers of a change that was interrupted${if (bytes > 0) " (${size(bytes)})" else ""}. " +
            "They cannot be restored, and only the owner can delete them: with \"Empty the trash\" on the Workspace trash screen."

    /**
     * The leftovers figure for a tool, and whether it was really looked for.
     * [Workspace.trashLeftovers] answers null both when nothing lies there and when it did not
     * look because a shell command held the workspace. A command that ran at any moment of the
     * look was running before it, or is still running afterwards, or has raised the change
     * counter since (it raises it when it starts and before it stops being "running"). So a null
     * with none of these was a look that found nothing, and only then may the trash be called
     * empty; otherwise only what is listed is said.
     */
    suspend fun leftoversNow(workspace: Workspace): Pair<Long?, Boolean> {
        val before = workspace.changeCount()
        val runningBefore = workspace.commandRunning()
        val bytes = workspace.trashLeftovers()
        val looked = bytes != null || (!runningBefore && !workspace.commandRunning() && workspace.changeCount() == before)
        return bytes to looked
    }

    /** " 1 item that arrived meanwhile was kept.", or nothing when [count] is 0: what emptying did not delete because it was not listed when it was approved. */
    fun keptMeanwhile(count: Int): String =
        if (count == 0) "" else " ${OperatorText.count(count, "item")} that arrived meanwhile ${if (count == 1) "was" else "were"} kept."
}

/** workspace.empty_trash: the owner's alone ([com.aicontrolcenter.framework.tools.OwnerOnlyTools]); no agent is offered it. */
internal class WorkspaceEmptyTrash(private val d: OperatorToolDependencies) : OperatorTool(
    "workspace.empty_trash", "Empty the workspace trash",
    "Deletes items in the workspace trash for good: the ones named, or all that are listed when it is checked. It runs without asking the owner.",
    objectSchema { stringArrayProp("ids", "Trash item ids to delete. Omit to empty the whole trash.", 500) },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val ids = Args(arguments).strings("ids", 500, 64)?.map { it.trim() }?.toSet()
        val items = when (val r = d.workspace.listTrash()) {
            is DocResult.Ok -> r.value
            else -> throw ToolCallRejected(OperatorText.problem(r, "Reading the trash"))
        }
        val chosen = if (ids == null) items else items.filter { it.id in ids }
        val unknown = ids.orEmpty() - chosen.map { it.id }.toSet()
        val bytes = chosen.sumOf { it.sizeBytes ?: 0 }
        val summary = "Delete permanently ${OperatorText.count(chosen.size, "item")} (${size(bytes)}) from the workspace trash"
        val details = chosen.map { TrashText.line(it) }
        return when {
            unknown.isNotEmpty() -> assessment(summary, failing("The trash has no item ${unknown.joinToString(", ") { q(it) }}; nothing was deleted."), details)
            // Not empty while leftovers of an interrupted change are in it; those are the owner's to clear, on their own screen.
            chosen.isEmpty() -> {
                val (leftovers, looked) = TrashText.leftoversNow(d.workspace)
                assessment(
                    summary,
                    failing(
                        leftovers?.let { "The trash lists no items to delete. ${TrashText.leftovers(it, also = false)}" }
                            ?: if (looked) "The trash is empty; nothing to delete." else "The trash lists no items to delete.",
                    ),
                    details,
                )
            }
            else -> {
                val chosenIds = chosen.map { it.id }.toSet()
                assessment(
                    summary,
                    prepared(check = {
                        val now = (d.workspace.listTrash() as? DocResult.Ok)?.value?.filter { it.id in chosenIds }.orEmpty()
                        if (now.toSet() == chosen.toSet()) null else "the trash items to delete are no longer as they were"
                    }) {
                        // Only the items the approval listed, also when the whole trash was asked for: under the change lock
                        // exactly these are deleted, and what arrived in the trash after the owner was asked stays.
                        when (val r = d.workspace.emptyTrash(chosenIds)) {
                            is DocResult.Ok -> {
                                val kept = if (ids != null) 0 else (d.workspace.listTrash() as? DocResult.Ok)?.value?.count { it.id !in chosenIds } ?: 0
                                // Where the deleted items were: the task's record says "deleted for good" (bench p12, run 7).
                                ToolOutcome.success(
                                    "Deleted ${OperatorText.count(r.value, "item")} from the trash for good.${TrashText.keptMeanwhile(kept)}",
                                    buildJsonObject { putJsonArray(DELETED_FOR_GOOD_KEY) { chosen.forEach { add(it.originalPath) } } },
                                )
                            }
                            else -> ToolOutcome.failure(OperatorText.problem(r, "Emptying the trash"))
                        }
                    },
                    details,
                    risk = RiskLevel.CONSEQUENTIAL,
                )
            }
        }
    }
}

/** The data key of workspace.empty_trash's answer: where each item deleted for good was ([TrashItem.originalPath]). */
internal const val DELETED_FOR_GOOD_KEY = "deleted"

/** workspace.export */
internal class WorkspaceExport(private val d: OperatorToolDependencies) : OperatorTool(
    "workspace.export", "Share a workspace file",
    "Opens Android's share screen for a workspace file, so the owner can send or save it with an app they pick. Nothing is sent by itself. " +
        "The receiving app gets the file, so this is blocked in local-only mode.",
    objectSchema("path") {
        stringProp("path", "The file to share.")
        stringProp("app", "Optional package name of the app to share to, e.g. \"com.google.android.gm\". Omit to let the owner pick.")
    },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val args = Args(arguments)
        val path = args.entryPath("path")
        val app = args.string("app")?.trim()?.ifEmpty { null }?.also(AppTools::checkPackageName)
        if (app != null && d.protectedPackages().isProtected(app)) throw ToolCallRejected("$app is a protected app; files are not shared to it.")
        val before = WorkspaceStates.of(d.workspace, path, hashUpTo = d.limits.maxCopyBytes)
        val goesTo = "${q(path.name)} to ${app ?: "the app you choose"}"
        val summary = "Open the share screen for the workspace file ${q(path.value)} (${size(before.sizeBytes)})" + (app?.let { " with $it" } ?: "")
        val details = listOf("File: ${q(path.value)}, ${WorkspaceStates.describe(before)}", "You complete or cancel the sharing in the app.")
        if (!before.exists || before.isFolder) return assessment(summary, failing("There is no file ${q(path.value)}."), details, dataGoesTo = goesTo)
        if (before.sha256 == null) return assessment(summary, failing("${q(path.value)} is larger than ${size(d.limits.maxCopyBytes)} and is not shared."), details, dataGoesTo = goesTo)
        return assessment(
            summary,
            prepared(check = { before.changeTo(WorkspaceStates.of(d.workspace, path, hashUpTo = d.limits.maxCopyBytes), q(path.value)) }) { ctx ->
                val file = when (val r = d.workspace.resolve(path)) {
                    is DocResult.Ok -> r.value
                    else -> return@prepared ToolOutcome.failure(OperatorText.problem(r, "Sharing ${q(path.value)}"))
                }
                val result = d.apps.shareFile(file, MimeTypes.of(path.name), app)
                // Another app has this version now (or gets it when the owner taps Android's notification): it is no longer
                // only the task's own draft, so the task's next edit keeps it in the trash like any other version.
                if (result == AppActionResult.Started || result is AppActionResult.Deferred) d.ownVersions.forget(path)
                // The receiving app can read the file from now on: logged as data leaving, by name and size, never its content.
                AppTools.logHandOver(
                    d, ctx, result, "Workspace file handed to another app",
                    "the workspace file ${q(path.value)} (${size(before.sizeBytes)})",
                    AppTools.shareTarget(app?.let { AppTools.launchable(d, it) }, app),
                    AppTools.shareEgress(app, "a workspace file shared by an agent", before.sizeBytes ?: 0L),
                )
                AppTools.answer(result, "The share screen for ${q(path.value)} opened; the owner completes it there.")
            },
            details,
            dataGoesTo = goesTo,
        )
    }
}
