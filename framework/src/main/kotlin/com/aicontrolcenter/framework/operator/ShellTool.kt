package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.operator.CommandOutcome
import com.aicontrolcenter.core.operator.CommandTurn
import com.aicontrolcenter.core.operator.DocResult
import com.aicontrolcenter.core.operator.OwnerAskRules
import com.aicontrolcenter.core.operator.RelativePath
import com.aicontrolcenter.core.tools.ActionAssessment
import com.aicontrolcenter.core.tools.OwnerAsk
import com.aicontrolcenter.core.tools.RiskLevel
import com.aicontrolcenter.core.tools.ToolContext
import com.aicontrolcenter.core.tools.ToolOutcome
import com.aicontrolcenter.framework.operator.OperatorText.q
import kotlinx.serialization.json.JsonObject

/**
 * scripts.run_shell
 *
 * Two things hold for every command, however it is written:
 *  - nothing else changes the workspace between the question to the owner and the end of the
 *    command (the workspace's change counter and change lock, [Workspace.runCommand]);
 *  - everything the command starts is stopped when it ends (the runner, [com.aicontrolcenter.core.operator.ShellRunner]).
 *
 * A third thing holds for one form of command only, the plain `sh file [arguments]`
 * ([ShellPlainForm]): the approval shows that file as the script the command runs, and it is.
 *
 * Everything else the approval shows about scripts is help for the owner, on a best-effort
 * basis ([ShellCommands]): a shell language cannot be read completely, so what the reader finds
 * in any other command, and inside a script, is shown as a reading ("Seems to run …") after a
 * line that says so, and a name it only finds mentioned is listed without its text. The reader
 * also refuses many commands it cannot read well, before anyone is asked; that is help too, not
 * a promise that every doubtful command is refused.
 */
internal class ScriptsRunShell(private val d: OperatorToolDependencies) : OperatorTool(
    "scripts.run_shell", "Run a shell command",
    // Kept under 1024 characters: some providers refuse a longer tool description.
    "Runs one command with Android's shell (/system/bin/sh, toybox tools) as this ordinary app, in a workspace folder, with a " +
        "time limit. It runs without asking the owner, unless the owner turned asking on. Android's system commands do not work " +
        "for an app and are refused: am, pm, cmd, monkey, input, settings, svc, wm, dumpsys, content, screencap. Instead use " +
        "apps_open to open an app, apps_open_link for a link, apps_list for installed apps, and screen_read, screen_tap and " +
        "screen_type to use an app's screen. A command that failed is refused if repeated unchanged in the same task. It can use " +
        "the internet, so it is blocked in local-only mode. One command runs at a time: while another runs, it is refused. " +
        "Everything the command starts is stopped when it ends. Run a script as \"sh file arguments\", with \"directory\" instead of cd. " +
        "Commands it cannot read well are refused with the reason: a script missing, outside the workspace (also ~ and \$HOME) or " +
        "named at run time; cd or PATH before a relative script; alias.",
    objectSchema("command") {
        stringProp("command", "The command line, e.g. \"ls -la && wc -l notes.md\".")
        stringProp("directory", "Workspace folder to run in. Default: the top level.")
        intProp("timeout_ms", "Time limit. Default 30000.", 1_000, 55_000)
    },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val args = Args(arguments)
        val command = args.text("command", 8_000)!!
        ScriptTools.requireExact("command", command)
        args.string("directory")?.let { ScriptTools.requireExact("directory", it) }
        val dir = args.path("directory", RelativePath.ROOT)
        val limits = ScriptTools.limits(d, args)
        // Owner's report of 5 December 2026: the same failing command, again and again. Refused before anything else is done.
        val failedScope = "shell|" + FailedCommands.taskOf(context) + "|" + dir.value
        d.failedCommands.refusal(failedScope, command, d.workspace.changeCount(), limits.timeoutMs, d.clock.now(), "nothing in the workspace has changed")
            ?.let { throw CommandRefused(it, ShellSystemCommands.FAILED_BEFORE_CODE) }
        // The owner's decision of 5 December 2026: no question per command, unless the owner turned "Ask me before each shell command" on.
        val ownerAsks = d.settings().askBeforeEachShellCommand
        // Read before anything of the workspace is looked at: the command runs only if nothing changed the workspace
        // through this app from here until it has ended (G1), however the command names what it runs.
        val seen = d.workspace.changeCount()
        val summary = "Run the shell command ${q(command)} in ${OperatorText.path(dir)}"
        val details = listOf(
            "Command: ${q(command)}",
            "Folder: ${OperatorText.path(dir)}",
            "Time limit: ${limits.timeoutMs / 1000} s. Everything the command starts is stopped when it ends, at the limit or when you stop it.",
            "It runs as this app: it can read and change everything this app can, including the workspace and this app's own data.",
            "It can use the internet: whatever it can read, it can send anywhere.",
            ANY_FILE,
        )
        val before = WorkspaceStates.of(d.workspace, dir)
        if (!dir.isRoot && (!before.exists || !before.isFolder)) return assessment(summary, failing("There is no workspace folder ${q(dir.value)}."), details, dataGoesTo = GOES_TO)
        // A script that cannot be shown and pinned, and a command the reader cannot read well enough, are refused here, before anyone is asked.
        val found = namedFiles(command, dir)
        // R1: only for the plain form is a file shown as the script this command runs.
        val plain = ShellPlainForm.script(command, dir, d.workspace)
        // Phase 6 (D11, rule 15): one shell command at a time, from the question to the end. The broker takes the one
        // slot after the permission is settled and before the owner is asked (an agent without the permission learns
        // nothing of other commands); the executor gives it back when the call ends. A command assessed while another
        // one waits or runs is refused there, before anyone is asked.
        val slot = ShellSlot(d)
        // A command that sends a text, places a call or sends an email (mail programs, Termux:API helpers) always asks.
        val message = OwnerAskRules.forCommand(found.programs, command)
        val ask = message?.ask ?: if (ownerAsks) OwnerAsk.OWNER_SETTING else null
        return assessment(
            summary,
            risk = if (ask != null) RiskLevel.CONSEQUENTIAL else spec.risk,
            ask = ask,
            prepared = prepared(beforeAsked = { slot.take() }, ended = { slot.giveBack() }, check = {
                val now = WorkspaceStates.of(d.workspace, dir)
                // First the counter: any change through this app since the question was put, to a file the command names or not.
                if (d.workspace.changeCount() != seen) WORKSPACE_CHANGED
                else if (!dir.isRoot && !(now.exists && now.isFolder)) "the folder ${q(dir.value)} is gone"
                // Then, as a second check, every file the command names must be as the owner saw it.
                else found.named.firstNotNullOfOrNull { n -> n.state.changeTo(stateOrGone(n.path), q(n.path.value)) }
                    ?: found.pins.firstNotNullOfOrNull { it() }
            }) { ctx ->
                var ran: CommandOutcome? = null
                // Taken already when the broker asked; taken here when the call was authorised without asking (it holds it).
                val tookHere = !slot.taken
                slot.take()?.let { return@prepared ToolOutcome.failure(it) }
                // The last check and the run are one step: the workspace holds every other change back from the moment it
                // has compared the counter until the command has ended, and it tells the owner's screens when it has.
                val turn = try {
                    d.workspace.runCommand(seen) {
                        val folder = when (val r = d.workspace.resolve(dir)) {
                            is DocResult.Ok -> r.value
                            else -> return@runCommand ToolOutcome.failure(OperatorText.problem(r, "Running in ${OperatorText.path(dir)}"))
                        }
                        d.egress.handedOver(
                            ctx, "Shell command run (it can use the internet)",
                            "A shell command ran that can reach the internet; anything it read may have been sent: ${q(command.take(300))}",
                            OperatorEgress.toHost(null, "a shell command, which can use the network"),
                        )
                        val outcome = d.shell.run(command, folder, limits)
                        ran = outcome
                        ScriptTools.answer(outcome)
                    }
                } finally {
                    // Not through the executor (no callEnded will come): given back here.
                    if (tookHere) slot.giveBack()
                }
                // Noted once the command has ended, with the workspace's counter as it is now: the same text is refused while it stays.
                ran?.let { d.failedCommands.ended(failedScope, command, it, d.workspace.changeCount(), limits.timeoutMs, d.clock.now()) }
                when (turn) {
                    is CommandTurn.Changed -> ToolOutcome.changedSinceApproved(WORKSPACE_CHANGED)
                    is CommandTurn.Ran -> ScriptTools.deniedFirst(ran, turn.overLimit?.let { turn.result.copy(content = turn.result.content + "\nNote: $it") } ?: turn.result)
                }
            },
            details = details + preview(found, plain) + listOfNotNull(message?.let { "Asked because ${it.reason}." }),
            dataGoesTo = GOES_TO,
        )
    }

    /**
     * A workspace file or folder the command names, as it was when the owner was asked.
     *
     * @property runBy the script that names it, when the command itself does not
     * @property shown false for a script too many steps from the command to be shown: it is pinned, and the owner is told to read it
     * @property mentioned the reader only found its name inside other text (in quotes, after `=`), never as a word of a command: it is
     *   pinned and listed, and its text is not shown as a script's
     */
    private class Named(
        val path: RelativePath,
        val state: EntryState,
        val asScript: Boolean,
        val text: String?,
        val runBy: RelativePath?,
        val shown: Boolean,
        var mentioned: Boolean,
    )

    /** What was found for one command: the entries, further checks that must still hold when it runs, and notes for the owner. */
    private class Found(val named: List<Named>, val pins: List<suspend () -> String?>, val notes: List<String>, val programs: List<String> = emptyList())

    /**
     * One text that was read: the command line ([file] null) or a script it runs, with what
     * decides whether the relative names in it are certain. A text is unsettled when it changes
     * folder or the way names are looked up itself, when a script it reads into itself (`.`,
     * `source`) does, or when the text that runs it is: the shell it runs in starts where that
     * one stands (from any of them, when several texts run it). A script that is run as a
     * program of its own changes nothing for the text that runs it.
     */
    private class Text(val file: RelativePath?, val level: Int) {
        var changes: Boolean = false

        /** The texts that run it; one script may be run from several. */
        val parents = ArrayList<Text>()
        val readIn = ArrayList<Text>()

        /** A script it reads into itself could not be read here, so what that changes is unknown. */
        var readInUnread = false

        /** The scripts it names by a relative path, as written. */
        val relativeScripts = ArrayList<String>()

        /** Scripts may read each other in, in a circle: each text is looked at once ([seen]). */
        private fun changesItsShell(seen: MutableSet<Text>): Boolean =
            seen.add(this) && (changes || readInUnread || readIn.any { it.changesItsShell(seen) })

        fun unsettled(seen: MutableSet<Text> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())): Boolean =
            seen.add(this) && (changesItsShell(java.util.Collections.newSetFromMap(java.util.IdentityHashMap())) || parents.any { it.unsettled(seen) })
    }

    /** A file by its content (larger files by size and time), a folder by what is in it (the first entries, bounded). */
    private suspend fun stateOf(path: RelativePath): EntryState {
        val stat = WorkspaceStates.of(d.workspace, path, hashUpTo = MAX_HASH_BYTES)
        return if (stat.isFolder) stat.copy(tree = WorkspaceStates.treeOf(d.workspace, path, d.limits.maxCountedEntries)) else stat
    }

    /** [stateOf] for the check before running: an entry that can no longer be looked at (it became a link) counts as gone. */
    private suspend fun stateOrGone(path: RelativePath): EntryState = try {
        stateOf(path)
    } catch (e: ToolCallRejected) {
        EntryState.ABSENT
    }

    /** The workspace root as a command may spell it: its absolute path, and that path with every link resolved. */
    private suspend fun roots(): List<String> {
        val root = (d.workspace.resolve(RelativePath.ROOT) as? DocResult.Ok)?.value?.file ?: return emptyList()
        return listOfNotNull(root.absolutePath, runCatching { root.canonicalPath }.getOrNull()).distinct()
    }

    /**
     * The workspace entries [command] names (from [dir]), each with its state; scripts with their
     * text when it is short enough to show. The scripts a shown shell script runs are followed
     * the same way for [MAX_FOLLOWED] levels, and those one level further are pinned without
     * being shown.
     *
     * This is a reading, and it is shown as one ([preview]). The command is refused when it,
     * or a script it seems to run: runs a script that cannot be resolved to an existing regular
     * file in the workspace; has something the reader cannot read well enough (a doubt of the
     * reader); names a script by a relative path while the folder or the way names are looked
     * up is not settled at that point; or uses a name reference while a shell is started.
     *
     * @throws ToolCallRejected with a message the model can act on
     */
    private suspend fun namedFiles(command: String, dir: RelativePath): Found {
        val places = ShellCommands.Places(roots(), dir)
        val named = LinkedHashMap<RelativePath, Named>()
        val pins = ArrayList<suspend () -> String?>()
        val notes = ArrayList<String>()
        val texts = ArrayList<Text>()
        val programs = ArrayList<String>()
        // R3: a name reference in one text and a shell started in another (the command and a script it runs) count together.
        var nameReference = false
        var startsShell = false

        fun reading(text: String, node: Text, everyWord: Boolean): ShellCommands.Reading {
            val reading = ShellCommands.read(text, places, everyWord)
            // Owner's report of 5 December 2026: Android's system commands fail for an app. Said first, with the tool that fits.
            ShellSystemCommands.find(reading.programs)?.let { program ->
                val where = node.file?.let { " (in the script ${q(it.value)}, which the command runs)" }.orEmpty()
                throw CommandRefused(ShellSystemCommands.refusal(program).replaceFirst("Not run:", "Not run$where:"), ShellSystemCommands.SYSTEM_COMMAND_CODE)
            }
            reading.doubts.firstOrNull()?.let { throw ToolCallRejected(doubtRefusal(it, node.file)) }
            node.changes = reading.unsettledBy != null
            texts += node
            programs += reading.programs.map { it.name }
            nameReference = nameReference || reading.nameReference
            startsShell = startsShell || reading.startsShell
            return reading
        }

        val top = Text(null, 0)
        // The text of each script that was read, so that a script named a second time is tied to the text that names it too.
        val nodes = HashMap<RelativePath, Text>()
        // What is still to be read: the names of a text, and the text they come from.
        val queue = ArrayDeque(listOf(reading(command, top, everyWord = true) to top))
        var scripts = 0
        while (queue.isNotEmpty()) {
            val (reading, node) = queue.removeFirst()
            val runBy = node.file
            for (name in reading.names.sortedByDescending { (if (it.must) 2 else 0) + (if (it.asScript) 1 else 0) }) {
                name.problem?.let { throw ToolCallRejected(refusal(name.raw, it, runBy)) }
                var exists = false
                for (target in name.targets) {
                    val paths = when (target) {
                        is ShellCommands.Target.Entry -> listOf(target.path)
                        // Only a script's pattern is expanded; other patterns are left to the command, as before.
                        is ShellCommands.Target.Pattern -> if (!name.asScript) continue else {
                            val matches = expand(target) ?: if (name.must) throw ToolCallRejected(refusal(name.raw, "it matches too many files to show", runBy)) else continue
                            // A pattern that matches nothing is handed to the shell as it is written: what then runs is not known here.
                            if (matches.isEmpty() && name.must) throw ToolCallRejected(refusal(name.raw, "no workspace file matches it", runBy))
                            pins += { if (expand(target) == matches) null else "the files that match ${q(target.text)} changed" }
                            if (matches.isEmpty()) notes += "No file matches ${q(target.text)} now."
                            matches
                        }
                    }
                    // "sub/../x" means "x" only while "sub" really is a folder.
                    val notFolder = target.crossed.firstOrNull { !isFolder(it) }
                    if (notFolder != null) {
                        if (name.must) throw ToolCallRejected(refusal(name.raw, "it goes through ${q(notFolder.value)}, which is not a folder in the workspace", runBy))
                        continue
                    }
                    target.crossed.forEach { folder -> pins += { if (isFolder(folder)) null else "the folder ${q(folder.value)} changed" } }
                    for (path in paths) {
                        val known = named[path]
                        if (known != null && (known.asScript || !name.asScript)) {
                            // Seen before, perhaps only as a name that was allowed to be missing: the script a shell runs is not.
                            if (name.must && !known.state.exists) throw ToolCallRejected(refusal(name.raw, "there is no such file in the workspace", runBy))
                            if (name.must && known.state.isFolder) throw ToolCallRejected(refusal(name.raw, "it is a folder", runBy))
                            exists = exists || known.state.exists
                            // Found as a word of a command after all: no longer only mentioned.
                            if (name.asScript && !name.incidental) known.mentioned = false
                            // Seen before. If a shell runs it from here too, this text is tied to it as well.
                            if (name.asScript && name.shell && known.asScript) {
                                val read = nodes[path]
                                when {
                                    read != null -> {
                                        read.parents += node
                                        if (name.sourced) node.readIn += read
                                    }
                                    // It was seen as something else (a program file of awk, say), so its own scripts were not looked for.
                                    known.text != null && node.level <= MAX_FOLLOWED -> {
                                        val child = Text(path, node.level + 1).also { it.parents += node }
                                        nodes[path] = child
                                        if (name.sourced) node.readIn += child
                                        queue += reading(known.text, child, everyWord = false) to child
                                    }
                                    name.sourced -> node.readInUnread = true
                                }
                            }
                            continue
                        }
                        // Names that are only pinned may be left out past the limit; a script never is: then nothing runs.
                        if (!name.asScript && named.size >= MAX_ENTRIES) continue
                        if (name.asScript && ++scripts > MAX_SCRIPTS) {
                            throw ToolCallRejected(
                                "The command runs or names more than $MAX_SCRIPTS scripts, more than can be shown to the owner and checked, so nothing was run. " +
                                    "Run fewer scripts in one command.",
                            )
                        }
                        val state = try {
                            stateOf(path)
                        } catch (e: ToolCallRejected) {
                            if (name.must) throw ToolCallRejected(refusal(name.raw, "it is a link or cannot be read as a workspace file", runBy))
                            continue
                        }
                        // The script a shell runs must be there to be shown: one that is missing is not waved through.
                        if (name.must && !state.exists) throw ToolCallRejected(refusal(name.raw, "there is no such file in the workspace", runBy))
                        if (name.must && state.isFolder) throw ToolCallRejected(refusal(name.raw, "it is a folder", runBy))
                        if (!state.exists && name.onlyExisting) continue
                        exists = exists || state.exists
                        val script = name.asScript && !state.isFolder
                        val text = if (script && state.exists && (state.sizeBytes ?: Long.MAX_VALUE) <= MAX_SCRIPT_BYTES) {
                            (d.workspace.read(path, 0, MAX_SCRIPT_BYTES) as? DocResult.Ok)?.value?.bytes?.let { OperatorText.decodeText(it, cutAtEnd = false) }
                        } else null
                        named[path] = Named(path, state, script, text, runBy, shown = node.level <= MAX_FOLLOWED, mentioned = name.incidental)
                        // The scripts this one runs in turn.
                        if (script && name.shell && text != null && node.level <= MAX_FOLLOWED) {
                            val child = Text(path, node.level + 1).also { it.parents += node }
                            nodes[path] = child
                            if (name.sourced) node.readIn += child
                            queue += reading(text, child, everyWord = false) to child
                        } else if (script && name.sourced) {
                            node.readInUnread = true
                        }
                    }
                }
                // A word that was only found inside other text counts as a script's name when there is such a file.
                if (name.asScript && name.relative && (exists || !name.incidental)) node.relativeScripts += name.raw
            }
        }
        // Last, with every script read: where the folder or the look-up of names is not certain, a relative name is not either.
        for (node in texts) {
            if (node.relativeScripts.isNotEmpty() && node.unsettled()) throw ToolCallRejected(unsettledRefusal(node.relativeScripts.first(), node.file))
        }
        if (nameReference && startsShell) throw ToolCallRejected(doubtRefusal(ShellCommands.DOUBT_NAME_REFERENCE, null))
        return Found(named.values.toList(), pins, notes, programs.distinct())
    }

    private suspend fun isFolder(path: RelativePath): Boolean = path.isRoot || (d.workspace.stat(path) as? DocResult.Ok)?.value?.isFolder == true

    /** The entries [pattern] matches now, sorted; null when there are more than [MAX_MATCHES]. */
    private suspend fun expand(pattern: ShellCommands.Target.Pattern): List<RelativePath>? {
        var found = listOf(pattern.base)
        for (segment in pattern.segments) {
            val next = ArrayList<RelativePath>()
            for (folder in found) {
                if (segment.isPattern) {
                    val entries = (d.workspace.list(folder) as? DocResult.Ok)?.value ?: continue
                    entries.filter { segment.matches(it.name) }.forEach { next += it.path }
                } else {
                    val child = (RelativePath.parse(if (folder.isRoot) segment.text else folder.value + "/" + segment.text) as? RelativePath.Check.Valid)?.path ?: continue
                    if (d.workspace.stat(child) is DocResult.Ok) next += child
                }
                if (next.size > MAX_MATCHES) return null
            }
            found = next
        }
        return found.sortedBy { it.value }
    }

    private fun subject(runBy: RelativePath?) = if (runBy == null) "The command" else "The script ${q(runBy.value)}, which the command runs,"

    private fun refusal(raw: String, problem: String, runBy: RelativePath?): String {
        val what = if (raw.isEmpty()) "a script" else "${q(raw)} as a script"
        return (if (runBy == null) "The command runs $what" else "The script ${q(runBy.value)}, which the command runs, runs $what in turn") +
            ", but $problem. So it could not be shown to the owner or checked before it runs, and nothing was run. " +
            "Name the script by its plain path inside the workspace, for example \"sh tools/tidy.sh\"."
    }

    private fun doubtRefusal(doubt: String, runBy: RelativePath?): String =
        "${subject(runBy)} $doubt. Nothing was run: this tool cannot read that well enough to show the owner which scripts would run. " +
            "Write it more plainly; a script is best run as \"sh file\"."

    /** The advice comes early: the executor hands the model only the first few hundred characters of a refusal. */
    private fun unsettledRefusal(raw: String, runBy: RelativePath?): String =
        "${subject(runBy)} names the script ${q(raw)} by a relative path, but it also changes folder (cd, pushd, find -execdir) or sets PATH, " +
            "CDPATH, ENV, HOME or IFS, itself or in a script it reads in or was started from. So use the \"directory\" argument instead of cd, " +
            "and name the script from the working folder. Nothing was run: which file that name means is only known when the command runs."

    /**
     * Details lines: what the reader found, worded by how sure it is (R1 of round 4).
     *
     * Only the script of a plain-form command ([plain], [ShellPlainForm]) is shown as a fact:
     * `Script "x" (n bytes), all of it: "…"`. Every other script the reader found, in a command
     * that is not of the plain form or inside a script at any level, is a reading and worded as
     * one (`Seems to run "x" …`), after a fixed line that says so. A name that was only found
     * mentioned is never shown with its text: it is listed with the other names, which are all
     * checked again before the command runs.
     */
    private fun preview(found: Found, plain: RelativePath?): List<String> {
        // A script that is only named inside a file the reader found mentioned is not shown with its text either.
        val byPath = found.named.associateBy { it.path }
        fun mentioned(n: Named, steps: Int = 0): Boolean = n.mentioned || (steps <= MAX_FOLLOWED + 1 && n.runBy?.let { byPath[it] }?.let { mentioned(it, steps + 1) } == true)
        val scripts = found.named.filter { it.asScript && !mentioned(it) }
        // The plain form's script, named by the command itself. If the reader did not find it as that, nothing is called certain.
        val certain = plain?.let { p -> scripts.firstOrNull { it.path == p && it.runBy == null && it.state.exists } }
        val lines = ArrayList<String>()
        var shown = 0

        /** [n]'s line: [fact] for the plain form's script, a reading for every other one. */
        fun line(n: Named, fact: Boolean, hidden: Boolean): String {
            val size = OperatorText.size(n.state.sizeBytes)
            val name = q(n.path.value)
            val by = n.runBy?.let { ", named in ${q(it.value)}" }.orEmpty()
            val start = if (fact) "Script $name ($size)" else "Seems to run $name ($size)$by;"
            val that = if (fact) "" else " that file"
            return when {
                !n.state.exists -> "Seems to run $name$by, which does not exist now."
                hidden -> "$start$that is not shown here. Read it in Workspace before you approve."
                n.text == null && (n.state.sizeBytes ?: 0) > MAX_SCRIPT_BYTES -> "$start$that is too long to show here. Read it in Workspace before you approve."
                n.text == null -> "$start$that is not text, so it cannot be shown. Deny unless you know what it is."
                shown + n.text.length <= MAX_SCRIPT_CHARS -> {
                    shown += n.text.length
                    if (fact) "$start, all of it: ${q(n.text)}" else "$start all of that file: ${q(n.text)}"
                }
                else -> {
                    val room = (MAX_SCRIPT_CHARS - shown).coerceAtLeast(MIN_SCRIPT_CHARS)
                    shown += room
                    (if (fact) "$start, the first $room of ${n.text.length} characters: " else "$start the first $room of ${n.text.length} characters of that file: ") +
                        "${q(n.text.take(room))} The rest is not shown here. Read the whole file in Workspace before you approve."
                }
            }
        }

        val readings = scripts.filter { it !== certain }
        if (certain == null) {
            lines += NOT_PLAIN
            if (readings.isEmpty()) lines += NO_SCRIPT
        } else {
            lines += line(certain, fact = true, hidden = false)
            if (readings.isNotEmpty()) lines += IN_TURN
        }
        val before = if (certain == null) 0 else 1
        for ((index, n) in readings.withIndex()) lines += line(n, fact = false, hidden = !n.shown || index + before >= MAX_SHOWN)
        lines += found.notes
        val others = found.named.filter { it !in scripts }
        if (others.isNotEmpty()) {
            val listed = others.take(MAX_LISTED).joinToString(", ") { "${q(it.path.value)} (${WorkspaceStates.describe(it.state)})" }
            lines += "Workspace files and folders it names: $listed" + (if (others.size > MAX_LISTED) " and ${others.size - MAX_LISTED} more" else "") + "."
        }
        lines += "If anything in the workspace changes before it runs, it does not run."
        return lines
    }

    private companion object {
        /** Shown as the destination: the command can reach the network. */
        const val GOES_TO = "any address the command connects to (it can use the internet)"

        /** True whatever the reader found, and said in every approval. */
        const val ANY_FILE = "A shell command can run any file in the workspace. Only the scripts found in the command are shown here."

        /** R1: said right after [ANY_FILE] for every command that is not of the plain form ([ShellPlainForm]). */
        const val NOT_PLAIN = "This is not a plain \"sh file\" command, so the app cannot be sure which files it runs. What follows is its best reading."

        /** R1: said after [NOT_PLAIN] when the reading has nothing to show, so that "what follows" is not followed by silence. */
        const val NO_SCRIPT = "It found no script in this command, which does not mean that none runs."

        /** R1: said after the script of a plain-form command, before what that script names in turn. */
        const val IN_TURN = "Scripts that script seems to run in turn (best reading):"

        /**
         * What the model is told when the change counter moved; it completes "Nothing was done: … since this action was checked
         * and approved. Look again and ask anew if it is still needed." A command that was running then must have ended first (R5).
         */
        const val WORKSPACE_CHANGED = "something in the workspace changed (a file was written, moved or removed by a tool, an agent or the owner, or " +
            "another shell command ran; if another shell command was running, wait until it has ended)"

        /** R5: the refusal of a command asked for while another one runs. Nobody is asked for it. */
        const val MAX_SCRIPT_BYTES = 64L * 1024
        /** Files up to this size are pinned by their content, larger ones by size and time. */
        const val MAX_HASH_BYTES = 8L * 1024 * 1024
        /** Script text shown in one approval, all scripts together. */
        const val MAX_SCRIPT_CHARS = 16_000
        const val MIN_SCRIPT_CHARS = 2_000
        const val MAX_LISTED = 30
        /** How many levels of scripts run by a shown script are shown too; one level further is pinned only. */
        const val MAX_FOLLOWED = 2
        /** Scripts shown in one approval; the rest are pinned and the owner is told to read them. */
        const val MAX_SHOWN = 12
        /** Entries that are not scripts pinned for one command. */
        const val MAX_ENTRIES = 300
        /** Scripts shown or pinned for one command; with more, it is refused. */
        const val MAX_SCRIPTS = 60
        /** Most files one script pattern may match. */
        const val MAX_MATCHES = 50
    }
}

/**
 * One shell command call's hold on the workspace's one command slot (Phase 6, D11, rule 15): a
 * token of its own, taken at most once ([take], again harmless), given back once ([giveBack]).
 */
internal class ShellSlot(private val d: OperatorToolDependencies) {
    private val token = "shell-" + java.util.UUID.randomUUID().toString()

    /** Whether this call holds the slot now. */
    @Volatile var taken: Boolean = false
        private set

    /** Takes the slot; null when this call holds it now, else why not ([ScriptsRunShell.SLOT_TAKEN]). */
    fun take(): String? {
        val refusal = d.workspace.reserveCommand(token)
        if (refusal != null) return SLOT_TAKEN
        taken = true
        return null
    }

    /** Gives the slot back if this call holds it. Quick and never throws. */
    fun giveBack() {
        if (!taken) return
        taken = false
        d.workspace.releaseReservation(token)
    }

    companion object {
        /** Why a shell command was refused before the owner was asked: the one slot is taken (D11, rule 15). */
        const val SLOT_TAKEN =
            "Another shell command is running or waits for the owner's answer. Shell commands run one at a time. Nothing was asked and " +
                "nothing was run. Ask again when it has ended."
    }
}
