package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskStatus

/** What the app found for a file name, read from the workspace by the app itself. */
internal enum class FileState { PRESENT, EMPTY, MISSING, UNKNOWN }

/**
 * Before a task's result is accepted, the app checks what it can check itself, with no model call (bench runs 1, 2, 6:
 * final answers that claimed a script nobody saved, or work nobody ran):
 *  - every file named in the task's completion criteria, and every file the result says it saved, exists and is not
 *    empty (unless this task itself moved or trashed it);
 *  - for code work, by an agent that can run code, code ran without an error after its last change.
 * On a miss the worker gets ONE follow-up in the same conversation ([followUp]); after a second miss the result is used,
 * marked [NOT_VERIFIED] with what is missing. Never more: no loop.
 */
internal object ProofCheck {

    /**
     * What is missing for [task]'s [result], as sentences the worker and the owner can read; empty when everything the app
     * can check is there. [canRunCode]: the agent has a tool that runs code apart from this app's data. [probe] reads a
     * workspace file's state (UNKNOWN when the app cannot look).
     */
    suspend fun missing(
        task: TaskRecord,
        result: String,
        ledger: ChangeLedger,
        canRunCode: Boolean,
        probe: suspend (String) -> FileState,
    ): List<String> {
        val problems = ArrayList<String>()
        val removed = ledger.removed()
        val criteria = task.completionCriteria.joinToString("\n")
        val required = LinkedHashMap<String, Boolean>() // name -> claimed by the result (true) or only named in the criteria (false)
        namedFiles(criteria).forEach { required[it] = false }
        claimedFiles(result).forEach { required[it] = true }
        for ((name, claimed) in required) {
            if (name in removed || ledger.wroteToFolder(name)) continue
            when (probe(name)) {
                FileState.PRESENT -> Unit
                FileState.EMPTY -> problems += "\"$name\" is empty."
                FileState.MISSING -> problems += "\"$name\" does not exist."
                // The app cannot look: a file the result claims must at least be in this task's record of what it wrote.
                FileState.UNKNOWN -> if (claimed && !ledger.wrote(name)) problems += "\"$name\" was not saved by this task."
            }
        }
        if (canRunCode && isCodeWork(task, ledger) && !ledger.ranAfterLastChange()) {
            val change = ledger.lastCodeChange()
            val lastRun = ledger.runs.lastOrNull()
            problems += when {
                ledger.runs.isEmpty() -> "No code was run."
                change != null && lastRun != null && lastRun.ok -> "\"${change.to ?: change.path}\" changed after the code last ran; run it again."
                lastRun?.error == ChangeLedger.STILL_RUNNING -> "The last run had not ended: check the job until it has ended."
                else -> "The last run failed${lastRun?.error?.let { ": $it" } ?: "."}".trimEnd('.') + "."
            }
        }
        return problems.distinct().take(MAX_PROBLEMS)
    }

    /** A code file changed while the agent had no way to run it: said on the result, without a follow-up that could not help. */
    fun unrunCode(ledger: ChangeLedger, canRunCode: Boolean): String? =
        if (!canRunCode && ledger.lastCodeChange() != null) "its code was not run: this agent cannot run code." else null

    /** The one follow-up after a miss: what is not done, and to do it now. */
    fun followUp(problems: List<String>): String = buildString {
        append(OrchestrationProtocol.TASK).append('\n')
        append("The app checked your work. Not done yet:\n")
        problems.forEach { append("- ").append(it).append('\n') }
        append("Do it now with your tools, then answer with the task's complete result.\n")
    }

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
        return WorkNeeds.code(text) || ledger?.lastCodeChange() != null
    }

    /** File names in [text]: "name.ext" with a known extension, optionally in folders ("notes/todo.txt"). */
    fun namedFiles(text: String): Set<String> =
        FILE_NAME.findAll(text).map { ChangeLedger.clean(it.groupValues[1]) }.filter { !it.startsWith("http") }.toCollection(LinkedHashSet())

    /**
     * The files a result says it saved: names in a line or sentence that says so ("saved", "wrote", "created" …) and
     * does not deny it ("could not", "does not exist" …). A file it only read or could not find is not a claim.
     */
    fun claimedFiles(result: String): Set<String> =
        result.split(SENTENCE).filter { CLAIM.containsMatchIn(it) && !DENIAL.containsMatchIn(it) }.flatMap { namedFiles(it) }.toCollection(LinkedHashSet())

    const val NOT_VERIFIED = "Not verified by the app:"
    const val MAX_PROBLEMS = 6

    private val EXTENSIONS = (
        ChangeLedger.CODE_EXTENSIONS + setOf("txt", "md", "markdown", "csv", "tsv", "json", "html", "htm", "xml", "yaml", "yml", "ini", "cfg", "toml", "log", "svg", "pdf", "docx", "xlsx", "pptx", "png", "jpg", "jpeg", "gif", "webp", "ics", "vcf", "zip")
        ).sortedByDescending { it.length }.joinToString("|")
    private val FILE_NAME = Regex("(?<![\\w/.@:-])((?:[\\w-][\\w.-]*/)*[\\w-][\\w.-]*\\.(?:$EXTENSIONS))(?![\\w/-])", RegexOption.IGNORE_CASE)
    private val SENTENCE = Regex("(?<=[.!?])\\s+|\\n+")
    private val CLAIM = Regex("\\b(saved|wrote|written|created|stored|generated|updated|exported|put (?:it |them )?(?:in|into)|is in|are in|contains|now holds)\\b", RegexOption.IGNORE_CASE)
    private val DENIAL = Regex("\\b(not|couldn't|could not|didn't|did not|doesn't|does not|no such|missing|unable|failed|cannot|can't|instead of)\\b", RegexOption.IGNORE_CASE)
}

/** What a task's words ask for, as the selector and the proof check read them. */
internal object WorkNeeds {
    private val FILE_WORDS = Regex("\\b(save|saves|saved|saving|file|files|folder|folders|workspace)\\b", RegexOption.IGNORE_CASE)
    private val CODE_WORDS = Regex(
        "\\b(script|scripts|program|programs|programming|coding|debug|debugging)\\b|\\b(write|writes|fix|fixes|run|runs|test|tests)\\b[^.\\n]{0,20}\\bcode\\b",
        RegexOption.IGNORE_CASE,
    )

    /** The task works with files: it says so, or names a file. */
    fun files(text: String): Boolean = FILE_WORDS.containsMatchIn(text) || ProofCheck.namedFiles(text).isNotEmpty()

    /** The task writes, fixes or runs code: it says so, or names a code file. */
    fun code(text: String): Boolean = CODE_WORDS.containsMatchIn(text) || ProofCheck.namedFiles(text).any { ChangeLedger.isCodeFile(it) }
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
            val facts = ledgers(task)?.summary()?.takeIf { it.isNotEmpty() }
            when {
                task.status == TaskStatus.COMPLETED -> {
                    val unverified = ProofCheck.notVerified(task)
                    if (facts != null || unverified != null) worthTelling = true
                    done += "- $title" + (facts?.let { ": $it" } ?: "") + (unverified?.let { ". Not verified: $it" } ?: "")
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

    const val HEADER = "**Checked by the app** (facts from the task records, not the team's words)"
    const val SEPARATOR = "\n\n---\n\n"
    private const val MAX_LINES = 10
    private const val MAX_LINE_CHARS = 400
}
