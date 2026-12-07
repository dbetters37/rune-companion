package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.operator.CommandLimits
import com.aicontrolcenter.core.operator.CommandOutcome
import com.aicontrolcenter.core.operator.DocResult
import com.aicontrolcenter.core.operator.OwnerAskRules
import com.aicontrolcenter.core.operator.RelativePath
import com.aicontrolcenter.core.operator.Workspace
import com.aicontrolcenter.framework.operator.OperatorText.q
import com.aicontrolcenter.framework.operator.OperatorText.size
import kotlinx.coroutines.sync.withLock
import java.util.Base64

/**
 * The "project mirror" of `termux.run` (WP-C, 7 December 2026): Python, Node or shell code an agent wrote in the
 * workspace runs in Termux, with no new permission and no shared storage.
 *
 *  1. Before a run, the app copies the project's files (a workspace folder; "." is the top level, its files only) that
 *     changed since it last copied them into `~/aicc/<objective>/<project>` in Termux's own home, through Termux's
 *     official RUN_COMMAND intent, as base64 on standard input ([TermuxScripts.push]). Files it copied before and that
 *     are gone from the workspace are removed there.
 *  2. The command runs in that folder ([TermuxScripts.run]), under `timeout`, its standard input closed.
 *  3. Then the app lists the folder ([TermuxScripts.manifest]: path, size, SHA-256, never following a link) and copies
 *     the files that are new or changed, small and text, back into the same workspace folder ([TermuxScripts.fetch]),
 *     each checked against its SHA-256, through [Workspace.write] (its limits apply, and a replaced file is kept in the
 *     workspace trash). Larger or binary files are listed, not copied.
 *
 * Nothing is written outside the project folder on either side: workspace paths are [RelativePath]s inside the
 * project, and on Termux's side every path is quoted and any symbolic link on the way into the folder is removed before
 * a write and refused for a read. The boundary that protects this app's data is Android's: Termux is another app, so
 * what runs there runs as another Linux user and cannot read this app's private files, whatever it does.
 *
 * Long jobs ([start] with background): the command runs detached and writes a log in the folder; [check] reports
 * whether it ended, the end of its log, and copies files back once it has. Kept in memory: after the app restarts, a
 * job's id is unknown (the job itself goes on in Termux).
 */
internal class TermuxProjects(private val d: OperatorToolDependencies, val caps: MirrorCaps = MirrorCaps()) {
    /** Size caps of one run's copies. */
    data class MirrorCaps(
        val maxPushFileBytes: Long = 512L * 1024,
        val maxPushTotalBytes: Long = 1024L * 1024,
        val maxPushFiles: Int = 300,
        /** Base64 characters per RUN_COMMAND call (the intent's text stays well under Termux's and Android's limits). */
        val maxChunkChars: Int = 40_000,
        val maxPullFileBytes: Long = 256L * 1024,
        val maxPullTotalBytes: Long = 1024L * 1024,
        val maxPullFiles: Int = 50,
        val maxListed: Int = 500,
        /** How long one of the app's own copy calls may take. */
        val copyTimeoutMs: Long = 30_000,
    )

    /** A file of the project in the workspace: its path inside the project, the full workspace path and its size. */
    data class LocalFile(val rel: String, val path: RelativePath, val sizeBytes: Long, val modifiedAt: Long?)

    /** What one run, start or check did, for the tool's answer. */
    data class Report(
        val outcome: CommandOutcome?,
        val folder: String,
        val pushed: List<String> = emptyList(),
        val notPushed: List<String> = emptyList(),
        val pulled: List<String> = emptyList(),
        val notPulled: List<String> = emptyList(),
        val problem: String? = null,
        val jobId: String? = null,
        val jobLog: String? = null,
        val jobRunning: Boolean? = null,
    )

    private class Mirror {
        /** Path inside the project -> SHA-256 of what Termux's copy holds as far as this app knows. */
        val known = HashMap<String, String>()
    }

    private class Job(val id: String, val scope: String, val project: RelativePath, val startedAt: Long)

    private val mirrors = object : LinkedHashMap<String, Mirror>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Mirror>?): Boolean = size > 100
    }
    private val jobs = object : LinkedHashMap<String, Job>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Job>?): Boolean = size > 200
    }
    private var jobCount = 0
    private val lock = kotlinx.coroutines.sync.Mutex()

    /** The project folder's files in the workspace, in a stable order: recursive, or the top level's files only for the root. */
    suspend fun localFiles(project: RelativePath): List<LocalFile> {
        val found = ArrayList<LocalFile>()
        val queue = ArrayDeque(listOf(project))
        while (queue.isNotEmpty() && found.size < caps.maxListed) {
            val dir = queue.removeFirst()
            val entries = (d.workspace.list(dir) as? DocResult.Ok)?.value ?: continue
            for (e in entries) {
                if (e.name.startsWith(Workspace.TRASH_FOLDER) || e.name in SKIPPED_FOLDERS) continue
                if (e.mimeType == LocalWorkspace.LINK_MIME) continue
                if (e.isFolder) {
                    if (!project.isRoot) queue.addLast(e.path)
                    continue
                }
                val rel = if (project.isRoot) e.path.value else e.path.value.removePrefix(project.value + "/")
                found += LocalFile(rel, e.path, e.sizeBytes ?: 0, e.modifiedAt)
                if (found.size >= caps.maxListed) break
            }
        }
        return found.sortedBy { it.rel }
    }

    /** A fingerprint of [files] (names, sizes, times): a run approved for one state of the project runs only on that state. */
    fun fingerprint(files: List<LocalFile>): String =
        WorkspaceStates.sha256(files.joinToString("\n") { "${it.rel}|${it.sizeBytes}|${it.modifiedAt}" }.toByteArray())

    /**
     * Why running code from the project asks the owner, or null: a text file it would copy names a program that sends a
     * text, places a call or sends an email ([OwnerAskRules.forCommand]). The command is checked by the tool itself.
     */
    suspend fun askFor(files: List<LocalFile>): OwnerAskRules.Asked? {
        for (f in files) {
            if (f.sizeBytes > caps.maxPushFileBytes) continue
            val text = (d.workspace.read(f.path, 0, f.sizeBytes.coerceAtLeast(1)) as? DocResult.Ok)?.value?.bytes
                ?.let { OperatorText.decodeText(it, cutAtEnd = false) } ?: continue
            OwnerAskRules.forCommand(emptyList(), text)?.let { asked ->
                return asked.copy(reason = "the file ${q(f.path.value)} it runs from names a program that sends a text, places a call or shares with another app")
            }
        }
        return null
    }

    /** Runs [command] in [project]'s Termux folder (copies first, copies back after), or starts it as a background job. */
    suspend fun run(scope: String, project: RelativePath, command: String, limits: CommandLimits, background: Boolean): Report = lock.withLock {
        val folder = TermuxScripts.folderOf(scope, project)
        val mirror = mirrors.getOrPut("$scope|${project.value}") { Mirror() }
        val pushed = push(folder, project, mirror) ?: return@withLock Report(null, folder, problem = lastPushProblem)
        if (background) {
            val id = "j${++jobCount}"
            jobs[id] = Job(id, scope, project, d.clock.now())
            val outcome = d.termux.run(TermuxScripts.start(folder, id, command), CommandLimits(caps.copyTimeoutMs, 4_000))
            val started = outcome is CommandOutcome.Finished && outcome.exitCode == 0 && "AICC_STARTED" in outcome.stdout
            if (!started) jobs.remove(id)
            return@withLock Report(
                outcome.takeUnless { started }, folder, pushed.first, pushed.second,
                problem = if (started) null else setupProblem(outcome, "start the job"), jobId = id.takeIf { started }, jobRunning = started,
            )
        }
        val wait = limits.copy(timeoutMs = limits.timeoutMs + GRACE_MS)
        val outcome = d.termux.run(TermuxScripts.run(folder, command, limits.timeoutMs), wait)
        if (outcome is CommandOutcome.Finished && outcome.exitCode == TermuxScripts.SETUP_FAILED && TermuxScripts.SETUP_MARK in outcome.stderr) {
            return@withLock Report(null, folder, pushed.first, pushed.second, problem = "The project folder could not be set up in Termux: ${outcome.stderr.take(300).trim()}")
        }
        // A command still running in Termux (this app stopped waiting) may still be writing: nothing is copied back then.
        if (outcome !is CommandOutcome.Finished) return@withLock Report(outcome, folder, pushed.first, pushed.second)
        val (pulled, notPulled, problem) = pull(scope, folder, project, mirror)
        Report(outcome, folder, pushed.first, pushed.second, pulled, notPulled, problem)
    }

    /** Where background job [id] stands: running or ended (with its exit code), the end of its log; files come back once it ended. */
    suspend fun check(scope: String, id: String, stop: Boolean, limits: CommandLimits): Report = lock.withLock {
        val job = jobs[id]?.takeIf { it.scope == scope }
            ?: return@withLock Report(null, "", problem = "There is no job ${q(id)} in this objective (jobs are forgotten when the app restarts).")
        val folder = TermuxScripts.folderOf(scope, job.project)
        val outcome = d.termux.run(TermuxScripts.check(folder, id, stop, limits.maxOutputChars), CommandLimits(caps.copyTimeoutMs, limits.maxOutputChars * 2 + 2_000))
        if (outcome !is CommandOutcome.Finished || outcome.exitCode != 0) {
            return@withLock Report(outcome, folder, problem = setupProblem(outcome, "look at the job"), jobId = id)
        }
        val status = TermuxScripts.readCheck(outcome.stdout)
            ?: return@withLock Report(null, folder, problem = "Termux's answer about the job could not be read.", jobId = id)
        val log = status.log
        if (status.exitCode == null) return@withLock Report(null, folder, jobId = id, jobLog = log, jobRunning = true)
        jobs.remove(id)
        val mirror = mirrors.getOrPut("$scope|${job.project.value}") { Mirror() }
        val (pulled, notPulled, problem) = pull(scope, folder, job.project, mirror)
        Report(
            CommandOutcome.Finished(status.exitCode, log, "", truncated = status.cut, durationMs = d.clock.now() - job.startedAt),
            folder, pulled = pulled, notPulled = notPulled, problem = problem, jobId = id, jobLog = log, jobRunning = false,
        )
    }

    private var lastPushProblem: String? = null

    /** Copies what changed; (copied, not copied) or null when copying failed ([lastPushProblem] says why). */
    private suspend fun push(folder: String, project: RelativePath, mirror: Mirror): Pair<List<String>, List<String>>? {
        val files = localFiles(project)
        val notCopied = ArrayList<String>()
        val wanted = ArrayList<Pair<LocalFile, ByteArray>>()
        var total = 0L
        for (f in files) {
            if (f.sizeBytes > caps.maxPushFileBytes) {
                notCopied += "${f.path.value} (${size(f.sizeBytes)}, over ${size(caps.maxPushFileBytes)})"
                continue
            }
            val bytes = (d.workspace.read(f.path, 0, f.sizeBytes.coerceAtLeast(1)) as? DocResult.Ok)?.value?.bytes ?: continue
            if (mirror.known[f.rel] == WorkspaceStates.sha256(bytes)) continue
            if (wanted.size >= caps.maxPushFiles || total + bytes.size > caps.maxPushTotalBytes) {
                notCopied += "${f.path.value} (over the ${size(caps.maxPushTotalBytes)} copied per run)"
                continue
            }
            total += bytes.size
            wanted += f to bytes
        }
        val present = files.mapTo(HashSet()) { it.rel }
        val removed = mirror.known.keys.filter { it !in present }.sorted()
        for (batch in TermuxScripts.batches(wanted.map { (f, b) -> f.rel to b }, caps.maxChunkChars)) {
            val script = TermuxScripts.push(folder, batch, emptyList())
            val outcome = d.termux.run(script, CommandLimits(caps.copyTimeoutMs, 4_000))
            if (outcome !is CommandOutcome.Finished || outcome.exitCode != 0) {
                lastPushProblem = setupProblem(outcome, "copy the project's files to Termux")
                return null
            }
            for ((rel, bytes) in batch) mirror.known[rel] = WorkspaceStates.sha256(bytes)
        }
        if (removed.isNotEmpty()) {
            val outcome = d.termux.run(TermuxScripts.push(folder, emptyList(), removed), CommandLimits(caps.copyTimeoutMs, 4_000))
            if (outcome is CommandOutcome.Finished && outcome.exitCode == 0) removed.forEach { mirror.known.remove(it) }
        }
        return wanted.map { it.first.path.value } to notCopied
    }

    /** Lists the folder in Termux and copies new or changed small text files back: (copied, not copied, problem). */
    private suspend fun pull(scope: String, folder: String, project: RelativePath, mirror: Mirror): Triple<List<String>, List<String>, String?> {
        val listing = d.termux.run(TermuxScripts.manifest(folder, project.isRoot, caps.maxListed, caps.maxPullFileBytes), CommandLimits(caps.copyTimeoutMs, 200_000))
        if (listing !is CommandOutcome.Finished || listing.exitCode != 0) {
            return Triple(emptyList(), emptyList(), "The files in Termux could not be listed, so none was copied back.")
        }
        val manifest = TermuxScripts.readManifest(listing.stdout)
            ?: return Triple(emptyList(), emptyList(), "Termux's list of files could not be read, so none was copied back.")
        val notCopied = ArrayList<String>()
        val candidates = ArrayList<TermuxScripts.Entry>()
        var total = 0L
        for (e in manifest.entries) {
            if (e.sha256 != null && mirror.known[e.rel] == e.sha256) continue
            val target = targetOf(project, e.rel)
            if (target == null) {
                notCopied += "${e.rel} (a name the workspace cannot take)"
                continue
            }
            when {
                e.sha256 == null || e.sizeBytes > caps.maxPullFileBytes -> notCopied += "${target.value} (${size(e.sizeBytes)}, over ${size(caps.maxPullFileBytes)})"
                candidates.size >= caps.maxPullFiles || total + e.sizeBytes > caps.maxPullTotalBytes -> notCopied += "${target.value} (over the ${size(caps.maxPullTotalBytes)} copied back per run)"
                else -> {
                    candidates += e
                    total += e.sizeBytes
                }
            }
        }
        if (manifest.more) notCopied += "(more than ${caps.maxListed} files in the folder; the rest were not looked at)"
        val copied = ArrayList<String>()
        for (batch in TermuxScripts.fetchBatches(candidates, caps.maxChunkChars)) {
            val answer = d.termux.run(TermuxScripts.fetch(folder, batch.map { it.rel }), CommandLimits(caps.copyTimeoutMs, caps.maxChunkChars * 2 + 10_000))
            val got = (answer as? CommandOutcome.Finished)?.takeIf { it.exitCode == 0 }?.let { TermuxScripts.readFetched(it.stdout) }.orEmpty()
            for (e in batch) {
                val target = targetOf(project, e.rel)!!
                val bytes = got[e.rel]
                when {
                    bytes == null -> notCopied += "${target.value} (it could not be read in Termux)"
                    WorkspaceStates.sha256(bytes) != e.sha256 -> notCopied += "${target.value} (it did not arrive whole, or changed meanwhile)"
                    OperatorText.decodeText(bytes, cutAtEnd = false) == null -> {
                        notCopied += "${target.value} (not text)"
                    }
                    else -> {
                        val exists = (d.workspace.stat(target) as? DocResult.Ok)?.value
                        if (exists?.isFolder == true) {
                            notCopied += "${target.value} (a folder of that name is in the workspace)"
                            continue
                        }
                        when (val w = d.workspace.write(target, bytes, overwrite = exists != null)) {
                            is DocResult.Ok -> {
                                copied += target.value
                                mirror.known[e.rel] = e.sha256!!
                                d.taskFiles.wrote(scope, target)
                            }
                            else -> notCopied += "${target.value} (${OperatorText.problem(w, "writing it").substringAfter(": ")})"
                        }
                    }
                }
            }
        }
        return Triple(copied, notCopied, null)
    }

    private fun targetOf(project: RelativePath, rel: String): RelativePath? {
        val joined = if (project.isRoot) rel else project.value + "/" + rel
        val path = (RelativePath.parse(joined) as? RelativePath.Check.Valid)?.path ?: return null
        if (path.isRoot || path.segments.any { it.startsWith(Workspace.TRASH_FOLDER) }) return null
        if (!project.isRoot && !path.value.startsWith(project.value + "/")) return null
        if (project.isRoot && path.segments.size != 1) return null
        return path
    }

    private fun setupProblem(outcome: CommandOutcome, what: String): String = when (outcome) {
        is CommandOutcome.Unavailable -> outcome.reason
        is CommandOutcome.Failed -> "Could not $what: ${outcome.reason}"
        is CommandOutcome.TimedOut -> "Could not $what: Termux did not answer in time."
        is CommandOutcome.Finished -> "Could not $what (exit code ${outcome.exitCode}): " + (outcome.stderr.ifBlank { outcome.stdout }).take(300).trim()
    }

    companion object {
        /** Folders that are never copied: tool caches and version-control data, often large and never the owner's files. */
        val SKIPPED_FOLDERS = setOf(".aicc", ".git", "node_modules", "__pycache__", ".venv", "venv", ".cache")

        /** Extra time the app waits beyond the command's own limit (Termux's start-up, the `timeout` grace). */
        const val GRACE_MS = 8_000L
    }
}

/**
 * The bash scripts of [TermuxProjects], each sent on standard input of one RUN_COMMAND call (`bash -s` in Termux's
 * home). Every path is single-quoted ([sq]); every payload is base64 in a quoted here-document, so nothing an agent
 * wrote is read as shell code except the command itself, which runs as a file of its own.
 */
internal object TermuxScripts {
    /** The exit code of a script whose project folder could not be made or entered. */
    const val SETUP_FAILED = 97
    const val SETUP_MARK = "AICC_SETUP_FAILED"
    private const val END = "AICC_B64_END"

    /** One file as Termux lists it: path inside the project, size, SHA-256 (null: too large to hash). */
    data class Entry(val rel: String, val sizeBytes: Long, val sha256: String?)

    data class Manifest(val entries: List<Entry>, val more: Boolean)

    /** A job's state: [exitCode] null while it runs; the end of its log. */
    data class JobStatus(val exitCode: Int?, val log: String, val cut: Boolean)

    fun sq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun b64(bytes: ByteArray): String = Base64.getMimeEncoder(76, "\n".toByteArray()).encodeToString(bytes)

    private fun b64Line(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    /** `aicc/<objective>/<project>` under Termux's home; "_top" stands for the workspace's top level. */
    fun folderOf(scope: String, project: RelativePath): String {
        val objective = scope.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifEmpty { "_" }
        return "aicc/$objective/" + if (project.isRoot) "_top" else project.value
    }

    /**
     * Shell functions: [aicc_safe] removes any symbolic link on the way to a path (so a write lands inside the folder),
     * [aicc_nolink] fails when there is one (so a read never leaves it). Globbing is off while the path is split.
     */
    private val FUNCTIONS = """
        aicc_safe() { local acc="" part; local IFS=/; set -f; for part in ${'$'}1; do acc="${'$'}{acc:+${'$'}acc/}${'$'}part"; if [ -L "${'$'}acc" ]; then rm -f -- "${'$'}acc"; fi; done; set +f; }
        aicc_nolink() { local acc="" part; local IFS=/; set -f; for part in ${'$'}1; do acc="${'$'}{acc:+${'$'}acc/}${'$'}part"; if [ -L "${'$'}acc" ]; then set +f; return 1; fi; done; set +f; return 0; }
    """.trimIndent()

    /** Goes into the folder (made when missing, links on the way removed), or ends with [SETUP_FAILED]. */
    private fun enter(folder: String): String =
        "cd \"${'$'}HOME\" && aicc_safe ${sq(folder)} && mkdir -p ${sq("$folder/.aicc")} && cd ${sq(folder)} || { echo $SETUP_MARK >&2; exit $SETUP_FAILED; }"

    /** Writes [files] (path inside the folder, content) and removes [removed]. */
    fun push(folder: String, files: List<Pair<String, ByteArray>>, removed: List<String>): String = buildString {
        appendLine(FUNCTIONS)
        appendLine(enter(folder))
        appendLine("set -e")
        for ((rel, bytes) in files) {
            appendLine("aicc_safe ${sq(rel)}")
            rel.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let { appendLine("mkdir -p ${sq(it)}") }
            appendLine("base64 -d > .aicc/put.tmp <<'$END'")
            append(b64(bytes)).append('\n')
            appendLine(END)
            appendLine("rm -f -- ${sq(rel)}; mv -f .aicc/put.tmp ${sq(rel)}")
        }
        for (rel in removed) appendLine("aicc_safe ${sq(rel)}; rm -f -- ${sq(rel)}")
        appendLine("echo AICC_OK")
    }

    /** Runs [command] from a file in the folder, its input closed, stopped after [timeoutMs] when `timeout` is there. */
    fun run(folder: String, command: String, timeoutMs: Long): String = buildString {
        appendLine(FUNCTIONS)
        appendLine(enter(folder))
        writeCommand(this, ".aicc/cmd.sh", command)
        val seconds = (timeoutMs + 999) / 1000
        appendLine("if command -v timeout >/dev/null 2>&1; then timeout -k 5 $seconds bash .aicc/cmd.sh < /dev/null; else bash .aicc/cmd.sh < /dev/null; fi")
    }

    /** Starts [command] detached as job [id]: log in `.aicc/<id>.log`, exit code in `.aicc/<id>.exit`, pid in `.aicc/<id>.pid`. */
    fun start(folder: String, id: String, command: String): String = buildString {
        appendLine(FUNCTIONS)
        appendLine(enter(folder))
        writeCommand(this, ".aicc/$id.sh", command)
        appendLine("rm -f .aicc/$id.exit .aicc/$id.log")
        appendLine("nohup bash -c 'bash .aicc/$id.sh < /dev/null > .aicc/$id.log 2>&1; echo ${'$'}? > .aicc/$id.exit' > /dev/null 2>&1 < /dev/null &")
        appendLine("echo ${'$'}! > .aicc/$id.pid")
        appendLine("echo AICC_STARTED")
    }

    /** Reports job [id]: "AICC_JOB running" or "AICC_JOB ended <code>", then the last [tailChars] characters of its log, base64. */
    fun check(folder: String, id: String, stop: Boolean, tailChars: Int): String = buildString {
        appendLine(FUNCTIONS)
        appendLine("cd \"${'$'}HOME\" && aicc_nolink ${sq(folder)} && cd ${sq(folder)} || { echo $SETUP_MARK >&2; exit $SETUP_FAILED; }")
        if (stop) appendLine("if [ ! -f .aicc/$id.exit ] && [ -f .aicc/$id.pid ]; then p=${'$'}(cat .aicc/$id.pid); pkill -TERM -P \"${'$'}p\" 2>/dev/null; kill -TERM \"${'$'}p\" 2>/dev/null; sleep 1; [ -f .aicc/$id.exit ] || echo 143 > .aicc/$id.exit; fi")
        appendLine("if [ -f .aicc/$id.exit ]; then echo \"AICC_JOB ended ${'$'}(cat .aicc/$id.exit)\"; elif [ -f .aicc/$id.pid ] && kill -0 \"${'$'}(cat .aicc/$id.pid)\" 2>/dev/null; then echo 'AICC_JOB running'; else echo 'AICC_JOB ended -1'; fi")
        appendLine("s=${'$'}(stat -c %s .aicc/$id.log 2>/dev/null || echo 0); echo \"AICC_LOGSIZE ${'$'}s\"")
        appendLine("tail -c $tailChars .aicc/$id.log 2>/dev/null | base64 -w0; echo")
    }

    /** Lists the folder's files (links never followed; tool caches skipped): "F <sha256 or -> <size> <base64 path>", then END or MORE. */
    fun manifest(folder: String, topOnly: Boolean, max: Int, maxHashBytes: Long): String = buildString {
        appendLine(FUNCTIONS)
        appendLine("cd \"${'$'}HOME\" && aicc_nolink ${sq(folder)} && cd ${sq(folder)} || { echo AICC_NONE; exit 0; }")
        val prune = TermuxProjects.SKIPPED_FOLDERS.joinToString(" -o ") { "-name ${sq(it)}" }
        val depth = if (topOnly) "-maxdepth 1 " else ""
        appendLine("n=0")
        appendLine("find . $depth\\( $prune \\) -prune -o -type f -print0 2>/dev/null | { while IFS= read -r -d '' f; do")
        appendLine("  n=${'$'}((n+1)); if [ ${'$'}n -gt $max ]; then echo MORE; exit 0; fi")
        appendLine("  s=${'$'}(stat -c %s \"${'$'}f\" 2>/dev/null || wc -c < \"${'$'}f\")")
        appendLine("  if [ \"${'$'}s\" -le $maxHashBytes ]; then h=${'$'}(sha256sum < \"${'$'}f\" | cut -c1-64); else h=-; fi")
        appendLine("  printf 'F %s %s %s\\n' \"${'$'}h\" \"${'$'}s\" \"${'$'}(printf '%s' \"${'$'}{f#./}\" | base64 -w0)\"")
        appendLine("done; echo END; }")
    }

    /** Prints each of [rels] as "B <base64 path>" and its content in base64 on the next line, or "X <base64 path>" when it cannot be read safely. */
    fun fetch(folder: String, rels: List<String>): String = buildString {
        appendLine(FUNCTIONS)
        appendLine("cd \"${'$'}HOME\" && aicc_nolink ${sq(folder)} && cd ${sq(folder)} || { echo AICC_NONE; exit 0; }")
        for (rel in rels) {
            val name = b64Line(rel)
            appendLine("if aicc_nolink ${sq(rel)} && [ -f ${sq(rel)} ]; then echo 'B $name'; base64 -w0 < ${sq(rel)}; echo; else echo 'X $name'; fi")
        }
        appendLine("echo END")
    }

    private fun writeCommand(out: StringBuilder, file: String, command: String) {
        out.appendLine("base64 -d > $file <<'$END'")
        out.append(b64(command.toByteArray(Charsets.UTF_8))).append('\n')
        out.appendLine(END)
    }

    /** Groups [files] so that each group's base64 stays within [maxChars] (a larger file goes alone). */
    fun batches(files: List<Pair<String, ByteArray>>, maxChars: Int): List<List<Pair<String, ByteArray>>> =
        group(files, maxChars) { it.second.size.toLong() }

    fun fetchBatches(entries: List<Entry>, maxChars: Int): List<List<Entry>> = group(entries, maxChars) { it.sizeBytes }

    private fun <T> group(items: List<T>, maxChars: Int, sizeOf: (T) -> Long): List<List<T>> {
        val out = ArrayList<List<T>>()
        var current = ArrayList<T>()
        var chars = 0L
        for (item in items) {
            val cost = (sizeOf(item) + 2) / 3 * 4 + 200
            if (current.isNotEmpty() && chars + cost > maxChars) {
                out += current
                current = ArrayList()
                chars = 0
            }
            current += item
            chars += cost
        }
        if (current.isNotEmpty()) out += current
        return out
    }

    /** Reads [manifest]'s answer; null when it did not end as expected (cut off). "AICC_NONE": no folder, no files. */
    fun readManifest(stdout: String): Manifest? {
        val lines = stdout.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }.toList()
        if (lines.firstOrNull() == "AICC_NONE") return Manifest(emptyList(), false)
        val last = lines.lastOrNull() ?: return null
        if (last != "END" && last != "MORE") return null
        val entries = lines.filter { it.startsWith("F ") }.mapNotNull { line ->
            val parts = line.split(' ')
            if (parts.size != 4) return@mapNotNull null
            val rel = runCatching { String(Base64.getDecoder().decode(parts[3]), Charsets.UTF_8) }.getOrNull() ?: return@mapNotNull null
            val sizeBytes = parts[2].toLongOrNull() ?: return@mapNotNull null
            Entry(rel, sizeBytes, parts[1].takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } })
        }
        return Manifest(entries, last == "MORE")
    }

    /** Reads [fetch]'s answer: path -> bytes, for every file that came whole. */
    fun readFetched(stdout: String): Map<String, ByteArray> {
        val lines = stdout.lines()
        val out = HashMap<String, ByteArray>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("B ") && i + 1 < lines.size) {
                val rel = runCatching { String(Base64.getDecoder().decode(line.removePrefix("B ").trim()), Charsets.UTF_8) }.getOrNull()
                val bytes = runCatching { Base64.getDecoder().decode(lines[i + 1].trim()) }.getOrNull()
                if (rel != null && bytes != null) out[rel] = bytes
                i += 2
            } else {
                i++
            }
        }
        return out
    }

    /** Reads [check]'s answer, or null. */
    fun readCheck(stdout: String): JobStatus? {
        val lines = stdout.lines()
        val state = lines.firstOrNull { it.startsWith("AICC_JOB ") }?.removePrefix("AICC_JOB ")?.trim() ?: return null
        val size = lines.firstOrNull { it.startsWith("AICC_LOGSIZE ") }?.removePrefix("AICC_LOGSIZE ")?.trim()?.toLongOrNull() ?: 0
        val logIndex = lines.indexOfFirst { it.startsWith("AICC_LOGSIZE ") }
        val encoded = lines.getOrNull(logIndex + 1)?.trim().orEmpty()
        val log = runCatching { String(Base64.getDecoder().decode(encoded), Charsets.UTF_8) }.getOrDefault("")
        val code = if (state == "running") null else state.removePrefix("ended").trim().toIntOrNull() ?: -1
        return JobStatus(code, log, cut = size > log.toByteArray().size)
    }
}
