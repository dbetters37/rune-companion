package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskStatus

/** What the app found for a file name, read from the workspace by the app itself. */
internal enum class FileState { PRESENT, EMPTY, MISSING, UNKNOWN }

/**
 * Before a task's result is accepted, the app checks what it can check itself, with no model call (bench runs 1, 2, 6:
 * final answers that claimed a script nobody saved, or work nobody ran):
 *  - every file the task's completion criteria say is to be created or saved, and every file the result says it saved,
 *    exists and is not empty (unless this task itself moved or trashed it). A bare name the task wrote in a folder
 *    ("summary.md" for "reports/summary.md") is looked for where it wrote it; a file the criteria only name (an input,
 *    a file in the owner's folder) is not required;
 *  - for code work, by an agent that can run code, code ran without an error after its last change;
 *  - a result that says files or folders were made, moved, merged or the like ([claimsChanges]) comes from a task that
 *    changed some file or folder, or ran code (bench p9, run 7: a hand-in claimed 4 new folders and merged files after
 *    every change had failed).
 * On a miss the worker gets ONE follow-up in the same conversation ([followUp]); after a second miss the result is used,
 * marked [NOT_VERIFIED] with what is missing. Never more: no loop.
 */
internal object ProofCheck {

    /**
     * What is missing for [task]'s [result], as sentences the worker and the owner can read; empty when everything the app
     * can check is there. [canRunCode]: the agent has a tool that runs code apart from this app's data. [probe] reads a
     * workspace file's state (UNKNOWN when the app cannot look). [othersChanged]: another task of the objective changed
     * files or ran code, so a result that reports changes may be telling of theirs.
     */
    suspend fun missing(
        task: TaskRecord,
        result: String,
        ledger: ChangeLedger,
        canRunCode: Boolean,
        othersChanged: Boolean = false,
        probe: suspend (String) -> FileState,
    ): List<String> {
        val problems = ArrayList<String>()
        val removed = ledger.removed()
        val criteria = task.completionCriteria.joinToString("\n")
        val required = LinkedHashMap<String, Boolean>() // name -> claimed by the result (true) or only named in the criteria (false)
        criteria.split(SENTENCE).filter { MUST_EXIST.containsMatchIn(it) }.forEach { c -> outputFiles(c).forEach { required[it] = false } }
        claimedFiles(result).forEach { required[it] = true }
        // Bench p12, run 4: the owner's "groceries.txt" was grocery-list.txt; the worker said so, and was sent to look again.
        val notThere = if (ledger.changedSomething()) saidNotThere(result) else emptySet()
        for ((name, claimed) in required) {
            if (name in removed || ledger.wroteToFolder(name)) continue
            val written = ledger.writtenAs(name)
            if (!claimed && written == null && notThere.any { it.equals(name, ignoreCase = true) }) continue
            when (probe(written ?: name)) {
                FileState.PRESENT -> Unit
                FileState.EMPTY -> problems += "\"$name\" is empty."
                FileState.MISSING -> problems += "\"$name\" does not exist."
                // The app cannot look: a file the result claims must at least be in this task's record of what it wrote.
                FileState.UNKNOWN -> if (claimed && written == null) problems += "\"$name\" was not saved by this task."
            }
        }
        if (!othersChanged && !ledger.changedSomething() && claimsChanges(result)) problems += CHANGED_NOTHING
        if (canRunCode && isCodeWork(task, ledger) && !ledger.ranAfterLastChange()) {
            val change = ledger.lastCodeChange()
            val lastRun = ledger.runs.lastOrNull()
            problems += when {
                ledger.runs.isEmpty() -> "No code was run."
                change != null && lastRun != null && lastRun.ok -> "\"${change.to ?: change.path}\" changed after the code last ran; run it again."
                lastRun?.error == ChangeLedger.STILL_RUNNING -> "The last run had not ended: check the job until it has ended."
                else -> "The last run failed${lastRun?.error?.let { ": $it" } ?: "."}".trimEnd('.') + "."
            }
        } else if (canRunCode) {
            // Bench p10, run 2: the code that worked ran inline; the saved program had failed and was never fixed.
            ledger.unprovenProgram()?.let { problems += notRunAsFile(it) }
        }
        return problems.distinct().take(MAX_PROBLEMS)
    }

    /** A code file changed while the agent had no way to run it: said on the result, without a follow-up that could not help. */
    fun unrunCode(ledger: ChangeLedger, canRunCode: Boolean): String? =
        if (!canRunCode && ledger.lastCodeChange() != null) "its code was not run: this agent cannot run code." else null

    /**
     * The one follow-up after a miss: what is not done, and to do it now. When code is to be run, it says where: only a
     * run apart from this app's data counts ([ChangeLedger.CODE_RUNNERS]; about 12 tokens more).
     */
    fun followUp(problems: List<String>): String = buildString {
        append(OrchestrationProtocol.TASK).append('\n')
        append("The app checked your work. Not done yet:\n")
        problems.forEach { append("- ").append(it).append('\n') }
        append("Do it now with your tools, then answer with the task's complete result.\n")
        if (problems.any { p -> CODE_PROBLEMS.any { p.startsWith(it) } || "run it again" in p || "run the file" in p }) append(RUN_WHERE).append('\n')
    }

    /** A saved program with no clean run as a file ([ChangeLedger.unprovenProgram]): about 35 tokens, only in a follow-up. */
    fun notRunAsFile(file: String): String =
        "\"$file\" did not run cleanly as a file: the run that worked was code not saved in it. Save the code that worked as $file and run the file."

    /** Where code is run for the check (the app's own shell does not count). */
    const val RUN_WHERE = "Run code only with scripts_run_js or termux_run."

    private val CODE_PROBLEMS = listOf("No code was run", "The last run")

    /** [result] with the app's note that [problems] were found after the follow-up. */
    fun marked(result: String, problems: List<String>): String = "${result.trimEnd()}\n\n[$NOT_VERIFIED ${problems.joinToString(" ")}]"

    /** The app's note on [task]'s result when it was used unverified ([marked]), or null. */
    fun notVerified(task: TaskRecord): String? =
        task.result?.lineSequence()?.lastOrNull { it.startsWith("[$NOT_VERIFIED") }?.removePrefix("[$NOT_VERIFIED")?.removeSuffix("]")?.trim()

    /**
     * Code work: the task's words ask for a script, a program or code to be written, fixed or run, it names a code file,
     * or this task changed a code file.
     */
    fun isCodeWork(task: TaskRecord, ledger: ChangeLedger? = null): Boolean {
        val text = "${task.title}\n${task.instructions}\n${task.completionCriteria.joinToString("\n")}"
        return WorkNeeds.codeWork(text) || ledger?.lastCodeChange() != null
    }

    /**
     * File names in [text]: "name.ext" with a known extension, optionally in folders ("notes/todo.txt"). Not a library's
     * name ("Node.js", "Vue.js": [LIBRARIES]) or a numbered part ("section 2.c").
     */
    fun namedFiles(text: String): Set<String> =
        FILE_NAME.findAll(text).map { ChangeLedger.clean(it.groupValues[1]) }.filter { !it.startsWith("http") && !notAFile(it) }.toCollection(LinkedHashSet())

    /**
     * The files a must-exist criterion asks to be there: its [namedFiles] without the ones it names as a source (bench p12,
     * run 4: "count.txt exists and contains the integer count of items from groceries.txt" required groceries.txt). A source
     * is a name right after "from", "of", "read", "using", "based on" (or "in" with no write verb before it: "the lines in
     * notes.txt", not "saved in report.md"), and a name joined to a source by "and", "or" or a comma.
     */
    fun outputFiles(criterion: String): Set<String> {
        val out = LinkedHashSet<String>()
        var from = 0
        var lastWasSource = false
        for (m in FILE_NAME.findAll(criterion)) {
            val name = ChangeLedger.clean(m.groupValues[1])
            val before = criterion.substring(from, m.range.first)
            from = m.range.last + 1
            if (name.startsWith("http") || notAFile(name)) continue
            val source = SOURCE_BEFORE.containsMatchIn(before) ||
                (IN_BEFORE.containsMatchIn(before) && !WRITE_IN.containsMatchIn(before) && !BE_IN.containsMatchIn(before)) ||
                (lastWasSource && JOINED.matches(before))
            lastWasSource = source
            if (!source) out += name
        }
        return out
    }

    /**
     * File names [result] says are not there or were used under another name: a name followed, before the next name, by
     * "does not exist", "was not found" and the like, or right after "could not find", "no file named", "not" or "instead
     * of" ("named grocery-list.txt (not groceries.txt)").
     */
    fun saidNotThere(result: String): Set<String> {
        val names = LinkedHashSet<String>()
        result.split(SENTENCE).forEach { sentence ->
            val found = FILE_NAME.findAll(sentence).toList()
            found.forEachIndexed { i, m ->
                val name = ChangeLedger.clean(m.groupValues[1])
                val before = sentence.substring(if (i == 0) 0 else found[i - 1].range.last + 1, m.range.first)
                val after = sentence.substring(m.range.last + 1, found.getOrNull(i + 1)?.range?.first ?: sentence.length)
                if (NOT_THERE.containsMatchIn(after) || NOT_THERE_BEFORE.containsMatchIn(before) || NOT_NAME.containsMatchIn(before)) names += name
            }
        }
        return names
    }

    /** A name that looks like a file and is not one: a library ("Node.js") or a numbered part ("2.c"). */
    private fun notAFile(name: String): Boolean {
        if ('/' in name) return false
        val stem = name.substringBeforeLast('.').lowercase()
        val ext = name.substringAfterLast('.').lowercase()
        return (ext == "js" && stem in LIBRARIES) || stem.none { it.isLetter() }
    }

    /** Libraries and frameworks named "X.js" that are not files of a task. */
    private val LIBRARIES = setOf(
        "node", "vue", "react", "next", "nuxt", "express", "three", "chart", "d3", "angular", "ember", "backbone", "moment",
        "p5", "alpine", "solid", "socket", "deno", "bun", "meteor", "knockout", "preact", "nest", "electron", "jquery",
    )

    /**
     * The files a result says it saved: names in a line or sentence that says so ("saved", "wrote", "created" …) and
     * does not deny it ("could not", "does not exist" …). A file it only read or could not find is not a claim.
     */
    fun claimedFiles(result: String): Set<String> =
        result.split(SENTENCE).filter { CLAIM.containsMatchIn(it) && !DENIAL.containsMatchIn(it) }.flatMap { namedFiles(it) }.toCollection(LinkedHashSet())

    /**
     * The result says files or folders were changed ("Created 4 category folders", "Merged the duplicate files", "Notes
     * folder organized into ..."), in a sentence that does not deny it.
     */
    fun claimsChanges(result: String): Boolean =
        result.split(SENTENCE).any { (CHANGE_CLAIM.containsMatchIn(it) || FOLDER_CHANGED.containsMatchIn(it)) && !DENIAL.containsMatchIn(it) }

    const val CHANGED_NOTHING = "The result says files or folders were changed, but this task changed none."
    const val NOT_VERIFIED = "Not verified by the app:"
    const val MAX_PROBLEMS = 6

    private val EXTENSIONS = (
        ChangeLedger.CODE_EXTENSIONS + setOf("txt", "md", "markdown", "csv", "tsv", "json", "html", "htm", "xml", "yaml", "yml", "ini", "cfg", "toml", "log", "svg", "pdf", "docx", "xlsx", "pptx", "png", "jpg", "jpeg", "gif", "webp", "ics", "vcf", "zip")
        ).sortedByDescending { it.length }.joinToString("|")
    private val FILE_NAME = Regex("(?<![\\w/.@:-])((?:[\\w-][\\w.-]*/)*[\\w-][\\w.-]*\\.(?:$EXTENSIONS))(?![\\w/-])", RegexOption.IGNORE_CASE)
    private val SENTENCE = Regex("(?<=[.!?])\\s+|\\n+")

    /** A criterion that says a file is to be there: created, saved, written, produced (not one it is only to match or read). */
    private val MUST_EXIST = Regex(
        "\\b(save|saves|saved|saving|write|writes|written|wrote|create|creates|created|exist|exists|produce|produces|produced|" +
            "generate|generates|generated|output|outputs|export|exports|exported|is in the workspace|are in the workspace)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val CLAIM = Regex("\\b(saved|wrote|written|created|stored|generated|updated|exported|put (?:it |them )?(?:in|into)|is in|are in|contains|now holds)\\b", RegexOption.IGNORE_CASE)
    private const val CHANGE_VERBS = "created|made|moved|renamed|merged|deleted|removed|trashed|combined|consolidated|" +
        "organi[sz]ed|reorgani[sz]ed|sorted|grouped|archived|copied"

    /** A change verb, then at most three words (none of them "of", "in" …: "a summary of the files" is no change), then files or folders. */
    private val CHANGE_CLAIM = Regex(
        "\\b($CHANGE_VERBS)\\b(?:\\s+(?!(?:of|in|from|about|across|for|on|through|within|by|at|to|into)\\b)[\\w'-]+){0,3}\\s+(files?|folders?|directories|directory)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** "Notes folder organized into 4 categories": files or folders, then the change verb. */
    private val FOLDER_CHANGED = Regex("\\b(files?|folders?)\\s+(organi[sz]ed|reorgani[sz]ed|sorted|cleaned up|tidied|merged|renamed|moved)\\b", RegexOption.IGNORE_CASE)

    private const val QUOTE = "[`\"'(\\[*]*"

    /** Right before a source file's name: "from", "of", "read", "using", "based on" (a word such as "the" or "file" between). */
    private val SOURCE_BEFORE = Regex(
        "\\b(from|of|read|reads|reading|using|uses|based on|out of|taken from)\\s+(?:(?:the|a|an|its|their|this|that)\\s+)?(?:[\\w-]+\\s+)?(?:file\\s+)?$QUOTE$",
        RegexOption.IGNORE_CASE,
    )
    private val IN_BEFORE = Regex("\\b(in|inside|within)\\s+(?:(?:the|a|an|its|their|this|that)\\s+)?(?:file\\s+)?$QUOTE$", RegexOption.IGNORE_CASE)
    /** "saved in", "put the number in": a write verb, then at most four words (no "from" or "of": those name a source), then "in". */
    private val WRITE_IN = Regex(
        "\\b(save|saves|saved|saving|write|writes|written|wrote|writing|put|puts|store|stores|stored|record|records|recorded|create|creates|created|" +
            "output|outputs|export|exports|exported|place|places|placed|log|logs|logged|appear|appears)\\b" +
            "(?:\\s+(?!(?:from|of|using|reading)\\b)[\\w'-]+){0,4}?\\s+(?:in|inside|within)\\s+(?:(?:the|a|an|its|their|this|that)\\s+)?(?:file\\s+)?$QUOTE$",
        RegexOption.IGNORE_CASE,
    )
    private val JOINED = Regex("\\s*$QUOTE\\s*(,|and|or|,\\s*and|,\\s*or)\\s*$QUOTE\\s*", RegexOption.IGNORE_CASE)

    /** A sentence of a result that says a file is not there. */
    private val NOT_THERE = Regex(
        "\\b(does not exist|doesn't exist|did not exist|didn't exist|do not exist|don't exist|not found|no such file|no file (?:named|called)|" +
            "could not find|couldn't find|could not be found|couldn't be found|was not there|wasn't there|is not there|isn't there|is missing|was missing|nothing at)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** Right before a name: "could not find", "no file named", "nothing at". */
    private val NOT_THERE_BEFORE = Regex(
        "\\b(could not find|couldn't find|cannot find|can't find|did not find|didn't find|no file (?:named|called)|no such file|nothing at|not found:?)\\s+(?:(?:the|a)\\s+)?(?:file\\s+)?$QUOTE$",
        RegexOption.IGNORE_CASE,
    )

    /** "(not groceries.txt", "instead of groceries.txt": the name after it was not the one used. */
    private val NOT_NAME = Regex("\\b(?:not|instead of|rather than)\\s+(?:(?:the|a)\\s+)?(?:file\\s+)?$QUOTE$", RegexOption.IGNORE_CASE)

    /** "are in todo.txt", "is all in": where an output is to be, not a source. */
    private val BE_IN = Regex("\\b(is|are|be|been|was|were|go|goes|stay|stays|end up|ends up)\\s+(?:\\w+\\s+)?(?:in|inside|within)\\s+(?:(?:the|a|an)\\s+)?(?:file\\s+)?$QUOTE$", RegexOption.IGNORE_CASE)

    private val DENIAL = Regex("\\b(not|couldn't|could not|didn't|did not|doesn't|does not|no such|missing|unable|failed|cannot|can't|instead of)\\b", RegexOption.IGNORE_CASE)
}

/** What a task's words ask for, as the selector and the proof check read them. */
internal object WorkNeeds {
    /**
     * Words of work with files. "Save" counts only with where it goes ("save it to", "save the report as", "saved in"):
     * a plan that "saves the most money" is no file work (review of 7 December 2026).
     */
    private val FILE_WORDS = Regex(
        "\\b(file|files|folder|folders|workspace)\\b" +
            // "Save the list", "save it": saving a thing the work makes.
            "|\\bsav(?:e|ed|ing)\\s+(?:it|them|(?:the|a|an|my|your|this|that|these|those|a copy of the)\\s+(?:\\w+\\s+)?" +
            "(?:result|output|report|summary|list|answer|note|text|data|table|plan|script|code|program|copy|document|draft|page|letter|" +
            "email|essay|story|recipe|chart|log)s?)\\b" +
            // "saved as plan.md", "saves them to a file", "save it in the notes folder".
            "|\\bsav(?:e|es|ed|ing)\\s+(?:\\S+\\s+){0,3}?(?:to|as|in|into)\\s+(?:a |an |the |my |your )?(?:\\w+\\s+)?(?:file|folder|workspace|document|[\\w-]+\\.\\w{1,5})\\b",
        RegexOption.IGNORE_CASE,
    )
    private val CODE_WORDS = Regex(
        "\\b(coding|programming|debug|debugging)\\b|\\b(write|writes|fix|fixes|run|runs|test|tests)\\b[^.\\n]{0,20}\\bcode\\b",
        RegexOption.IGNORE_CASE,
    )

    /** "Script" and "program" have everyday senses (a video script, a training program): they count only with code around them. */
    private val SCRIPT = Regex("\\b(script|scripts|program|programs)\\b", RegexOption.IGNORE_CASE)
    private val SCRIPT_CONTEXT = Regex(
        "\\b(python|javascript|typescript|node\\.?js|nodejs|bash|shell|kotlin|java|ruby|perl|php|lua|rust|golang|termux)\\b|" +
            "\\b(run|runs|execute|executes|executing)\\b[^.\\n]{0,30}\\b(script|program)s?\\b|" +
            // Not "program ... run": "a training program for a 10k run" is no code.
            "\\b(script|program)s?\\b[^.\\n]{0,30}\\b(execute|executes|prints?|outputs?)\\b|" +
            "\\b(script|program)s?\\s+(that|which|to)\\s+(reads?|computes?|calculates?|parses?|prints?|counts?|converts?|renames?|" +
            "downloads?|generates?|processes|process|sorts?|lists?|checks?|finds?|extracts?|merges?|splits?|scrapes?|sums?|totals?|analy[sz]es?|plots?|charts?|tests?)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** The task works with files: it says so, or names a file. */
    fun files(text: String): Boolean = FILE_WORDS.containsMatchIn(text) || ProofCheck.namedFiles(text).isNotEmpty()

    /** The task writes, fixes or runs code: it says so, or names a code file. */
    fun code(text: String): Boolean =
        CODE_WORDS.containsMatchIn(text) || (SCRIPT.containsMatchIn(text) && SCRIPT_CONTEXT.containsMatchIn(text)) ||
            ProofCheck.namedFiles(text).any { ChangeLedger.isCodeFile(it) }

    /**
     * Code work that code can do here: [code], unless the task moves, sorts or organises files into folders ([moves]). Bench
     * p11, run 7: "Write a JavaScript script that moves files into the proposed categories" went to the Coder, whose sandbox
     * can read and write files but not move them or make folders (Termux works on copies of the objective's own files), and
     * the objective was stuck with nothing moved. Such a task is file work for an agent with the move tools.
     */
    fun codeWork(text: String): Boolean = code(text) && !moves(text)

    /**
     * The task moves, sorts or organises files into folders, or makes folders: "moves files into ...", "sort out my notes
     * folder", "organize the files", "group them into folders", "create subfolders", "file organization". Not "sort the
     * numbers", "read the files in the folder" or "save it in the notes folder" (a write makes its folders).
     */
    fun moves(text: String): Boolean = MOVES.containsMatchIn(text)

    private const val FILLER = "(?:\\s+(?!(?:of|from|about|for|on|with|by|at)\\b)[\\w'()!-]+){0,3}?"
    private val MOVES = Regex(
        // "moves files", "move the five notes", "relocate the photos".
        "\\b(?:move|moves|moving|relocate|relocates|relocating)$FILLER\\s+(?:files?|folders?|subfolders?|directories|directory|notes|documents|photos|pictures|images)\\b" +
            // "sort out my notes folder", "organize the files", "tidy up the downloads folder".
            "|\\b(?:sort|sorts|sorting|organi[sz]e|organi[sz]es|organi[sz]ing|reorgani[sz]e|reorgani[sz]es|reorgani[sz]ing|tidy|tidies|tidying|" +
            "clean up|cleans up|cleaning up|group|groups|grouping|categori[sz]e|categori[sz]es|categori[sz]ing|arrange|arranges|arranging)" +
            "$FILLER\\s+(?:files|folders?|subfolders?|directories|directory)\\b" +
            // "sort the notes by topic into folders".
            "|\\b(?:move|moves|moving|sort|sorts|sorting|organi[sz]\\w*|group\\w*|file|files|split|splits|splitting|categori[sz]\\w*)\\b[^.\\n]{0,60}?\\binto\\s+(?:\\w+\\s+){0,3}?(?:folders|subfolders|directories)\\b" +
            // "create subfolders", "make category folders" (one folder to save in is no folder work: a write makes it).
            "|\\b(?:make|makes|making|create|creates|creating)\\s+(?:[\\w-]+\\s+){0,3}?(?:folders|subfolders|directories)\\b" +
            "|\\b(?:file|files|folder|notes)\\s+(?:organi[sz]ation|reorgani[sz]ation)\\b|\\bfolder structure\\b",
        RegexOption.IGNORE_CASE,
    )
}

/**
 * Folder work planned as a script (bench p11, run 7): the plan's step is kept, re-routed to an agent with the workspace move
 * tools ([AgentSelector]), with one line of the app's on why, and without the completion criteria about the script (no
 * script is wanted). Only a step whose words ask for both code and folder work ([WorkNeeds.moves]) changes; about 28
 * tokens (estimator) in that task's brief, nothing anywhere else.
 */
internal object FolderWork {
    /** The line added to a re-routed step's instructions. */
    const val NOTE = "(App note: scripts cannot move files or make folders. Use workspace_make_folder and workspace_move, no script.)"

    private val SCRIPT_CRITERION = Regex("\\b(script|scripts|program|programs|code)\\b", RegexOption.IGNORE_CASE)

    /** True for a step planned as code that is folder work. */
    fun scripted(title: String, instructions: String): Boolean {
        val text = "$title\n$instructions"
        return WorkNeeds.moves(text) && WorkNeeds.code(text)
    }

    /** [task] as folder work when it was planned as a script, else as it is. */
    fun reroute(task: PlannedTask): PlannedTask {
        if (!scripted(task.title, task.instructions) || NOTE in task.instructions) return task
        val criteria = task.completionCriteria.filterNot { SCRIPT_CRITERION.containsMatchIn(it) }.ifEmpty { listOf(MOVED) }
        return task.copy(instructions = "${task.instructions.trimEnd()}\n$NOTE".take(PlanParser.MAX_INSTRUCTIONS), completionCriteria = criteria)
    }

    private const val MOVED = "The files are in their folders"
}

/**
 * The block the app puts first in the objective's final result: what was done and what was not, from the task states,
 * the app's checks and its records of files and code runs. Facts only, no model's words, so the final answer cannot
 * claim something that did not happen.
 */
internal object DoneBlock {
    /**
     * [planned]: the plan's work in order; [ledgers]: by task; [replacedBy]: a failed task's id to its replacements. Empty
     * when there is nothing to tell beyond the document: every task done, none unverified, no file changed or code run.
     */
    fun render(planned: List<TaskRecord>, ledgers: (TaskRecord) -> ChangeLedger?, replacedBy: Map<String, List<TaskRecord>>): String {
        val lines = ArrayList<String>()
        val done = ArrayList<String>()
        val notDone = ArrayList<String>()
        var worthTelling = false
        for (task in planned) {
            val title = "\"${DataBlock.cleanLabel(task.title.take(PlanParser.MAX_TITLE))}\""
            val ledger = ledgers(task)
            // Bench p10, run 8: a task that only read files showed a bare title, as if something were missing.
            val facts = ledger?.summary()?.ifEmpty { NOTHING_CHANGED }
            when {
                task.status == TaskStatus.COMPLETED -> {
                    val unverified = ProofCheck.notVerified(task)
                    // Bench p11, run 3: used with the reviewer's open points, the line said only which files it wrote.
                    val concerns = ReviewSteps.noteOn(task) != null
                    if (facts != null && facts != NOTHING_CHANGED || unverified != null || concerns) worthTelling = true
                    done += "- $title" + (facts?.let { ": $it" } ?: "") + (unverified?.let { ". Not verified: $it" } ?: "") + (if (concerns) OPEN_CONCERNS else "")
                }
                replacedBy[task.id.value].orEmpty().isNotEmpty() -> {
                    val by = replacedBy.getValue(task.id.value).joinToString(", ") { "\"${DataBlock.cleanLabel(it.title.take(PlanParser.MAX_TITLE))}\"" }
                    notDone += "- $title ${FinalDocument.whyNot(task).trimEnd('.')}; replaced by $by."
                }
                else -> notDone += "- $title ${FinalDocument.whyNot(task)}"
            }
        }
        if (notDone.isEmpty() && !worthTelling) return ""
        lines += HEADER
        if (done.isNotEmpty()) {
            lines += "Done:"
            lines += done.take(MAX_LINES)
            if (done.size > MAX_LINES) lines += "- and ${done.size - MAX_LINES} more"
        }
        if (notDone.isNotEmpty()) {
            lines += "Not done:"
            lines += notDone.take(MAX_LINES)
            if (notDone.size > MAX_LINES) lines += "- and ${notDone.size - MAX_LINES} more"
        }
        return lines.joinToString("\n") { StoredText.capChars(it, MAX_LINE_CHARS) }
    }

    /** Said of a done task whose record holds no change and no code run. */
    const val NOTHING_CHANGED = "no files changed"

    /** Ends the line of a done task used with its reviewer's open points ([ReviewSteps.noteOn]): for the owner only. */
    const val OPEN_CONCERNS = "; the reviewer still had concerns"

    const val HEADER = "**Checked by the app** (facts from the task records, not the team's words)"
    const val SEPARATOR = "\n\n---\n\n"
    private const val MAX_LINES = 10
    private const val MAX_LINE_CHARS = 400
}
