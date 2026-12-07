package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.tasks.ReviewDecision
import com.aicontrolcenter.core.tasks.ReviewVerdict
import com.aicontrolcenter.core.tasks.TaskRecord

/** What happens to a reviewed result next. */
internal sealed interface ReviewStep {
    data object Accept : ReviewStep

    /** The author revises; the task goes back to its queue in [round]. */
    data class Revise(val round: Int) : ReviewStep

    /** The author starts over as [attempt] (rejected result). */
    data class NewAttempt(val attempt: Int) : ReviewStep

    /** The Director decides; [why] is what the arbitration brief tells it. */
    data class Arbitrate(val why: String) : ReviewStep

    /**
     * The result is used as it is, with the reviewer's open points ([ReviewSteps.STILL_CONCERNS]): another round would
     * make no progress ([why]). Not a count: the review asked again for what it asked before ([SameConcern]).
     */
    data class AcceptWithConcerns(val why: String) : ReviewStep
}

/**
 * Decides what a verdict leads to, from the stored task and the verdict alone, so the decision
 * is the same however often it is made (after a restart, for example).
 *
 *  - Approved: the result is accepted.
 *  - Revise: the author revises. There is no count of rounds by default (the owner's decision of
 *    5 December 2026; [maxRevisionRounds] is [com.aicontrolcenter.core.tasks.ObjectiveLimits.NO_COUNT_LIMIT]).
 *    When the reviewer raises again what it raised in an earlier round, in whatever words ([SameConcern]),
 *    another round makes no progress: the result is used with the reviewer's concerns
 *    ([ReviewStep.AcceptWithConcerns]; bench 2026-12-06, three of eight objectives never ended). When an
 *    older limit of rounds, if one is given, is used up, the Director arbitrates.
 *  - Rejected: a new attempt with the issues. When the reviewer rejects it again for the same
 *    reasons, or an older limit of attempts is used up, the Director arbitrates.
 *  - An unreadable verdict counts as "revise" once; a second one goes to the Director.
 *
 * [work] is the task before [verdict] was added to its reviews.
 */
internal object ReviewPolicy {
    /** Opens the summary of a verdict recorded for an answer that could not be read. */
    const val UNREADABLE_PREFIX = "The review could not be read"

    fun next(work: TaskRecord, verdict: ReviewVerdict, unreadable: Boolean, maxRevisionRounds: Int, maxTaskAttempts: Int): ReviewStep {
        if (unreadable && work.reviews.any { it.summary.startsWith(UNREADABLE_PREFIX) }) {
            return ReviewStep.Arbitrate("the reviewer's answer could not be read twice, so the review cannot settle it.")
        }
        return when (verdict.decision) {
            ReviewDecision.APPROVED -> ReviewStep.Accept
            ReviewDecision.REVISE -> {
                // Any earlier round, not just the last: a reviewer going round a circle of requests is stopped too.
                val asked = work.reviews.filter { it.decision == ReviewDecision.REVISE }
                when {
                    !unreadable && asked.isNotEmpty() && SameConcern.repeats(asked, verdict, work.completionCriteria) ->
                        ReviewStep.AcceptWithConcerns("the reviewer raised again what it raised before")
                    work.revisionRound >= maxRevisionRounds ->
                        ReviewStep.Arbitrate("the result was revised $maxRevisionRounds times, the limit, and the reviewer still asks for changes.")
                    else -> ReviewStep.Revise(work.revisionRound + 1)
                }
            }
            ReviewDecision.REJECTED -> {
                val rejected = work.reviews.filter { it.decision == ReviewDecision.REJECTED }
                when {
                    !unreadable && rejected.any { sameIssues(it.issues, verdict.issues) } ->
                        ReviewStep.Arbitrate("the reviewer rejected the result again for the same reasons, so another attempt would not settle it.")
                    work.attempt + 1 < maxTaskAttempts -> ReviewStep.NewAttempt(work.attempt + 1)
                    else -> ReviewStep.Arbitrate("the reviewer rejected the result and no attempts are left.")
                }
            }
        }
    }

    private fun sameIssues(before: List<String>, now: List<String>): Boolean {
        if (before.isEmpty() || now.isEmpty()) return false
        return TeamGuards.similar(before.joinToString(" "), now.joinToString(" "))
    }

    /**
     * Whether a work run of [task] may ask the owner (`team.ask_owner`): not while it answers a review (bench 2026-12-06,
     * run 7: a reviewer's demand made the worker ask the owner for something only the app knew). What the reviewer asks
     * for is the author's to do or to explain. The owner is still asked before texts, calls, email, payments and dangerous
     * settings: that is the permission broker's, not this tool's.
     */
    fun ownerQuestionsAllowed(task: TaskRecord): Boolean =
        task.reviews.lastOrNull()?.decision.let { it == null || it == ReviewDecision.APPROVED }
}

/** What a review round looked at: the result's text and the fingerprint of the workspace files ([ReviewEvidence]). */
internal data class ReviewedState(val result: String, val files: String, val hadFiles: Boolean)

/**
 * Whether the author changed anything material since the last review asked for changes. "Material" is decided without a
 * model: the files read for the review are byte for byte the same, the result states the same numbers and names the same
 * files, takes out no content word it had, and adds at most a few ([NEW_WORDS], or [NEW_WORDS_WITH_FILES] when the work is
 * in files, whose words then matter less), none of which answers the review: a word the review's [issues] used is an
 * answer ("Mention whether parking is available." answered by "Parking is available nearby.", review of 7 December 2026).
 * A reworded "I checked again, it is right" is no progress; an added sentence or a removed claim is. A rewording that is
 * not caught here goes to the reviewer once more, where [SameConcern] ends it.
 */
internal object ReviewProgress {
    const val NEW_WORDS = 3
    const val NEW_WORDS_WITH_FILES = 6

    fun unchanged(before: ReviewedState, now: ReviewedState, issues: List<String> = emptyList()): Boolean {
        if (before.files != now.files) return false
        if (Words.normal(before.result) == Words.normal(now.result)) return true
        if (Words.numbers(before.result) != Words.numbers(now.result)) return false
        if (Words.fileNames(before.result) != Words.fileNames(now.result)) return false
        val old = Words.stems(before.result)
        val new = Words.stems(now.result)
        if (!new.containsAll(old)) return false
        val added = new - old
        if (issues.isNotEmpty() && added.any { it in Words.stems(issues.joinToString(" ")) }) return false
        return added.size <= if (now.hadFiles) NEW_WORDS_WITH_FILES else NEW_WORDS
    }
}

/**
 * Whether a reviewer raises the same concern again in other words (bench 2026-12-06: run 3's two rounds overlapped by
 * 41 % of their words, below the 80 % that [TeamGuards.similar] needs, and never ended). Without a model call, two issues
 * are one concern when:
 *  - both ask for material or proof instead of naming a fault ("not provided", "cannot verify", "provide the contents" ...;
 *    not a plain "is missing", which names what is missing, review of 7 December 2026), or
 *  - they point at the same things (files, numbers, quoted text, completion criteria) and share some content words; when
 *    the only things both point at are files, they must share half of their words besides the files' names, or
 *  - most content words of the shorter one, stemmed, are in the other.
 * A verdict repeats an earlier one when each of its issues is a concern raised before; one new issue is progress.
 */
internal object SameConcern {
    private const val ANCHORS = 0.5
    private const val SOME_WORDS = 0.34
    private const val ANCHORED_WORDS = 0.5
    private const val WORDS = 0.6
    private const val CRITERION = 0.5

    private val ASKS_FOR_EVIDENCE = Regex(
        "(?i)(not (been )?provided|wasn'?t provided|weren'?t provided|cannot (be )?verif|can'?t (be )?verif|" +
            "could not (be )?verif|unable to verif|impossible to verif|not possible to verif|prevent\\w* verif|no way to verif|" +
            "(provide|show|include|share) (us |me )?(the )?(actual |full |original )?(content|contents|text|file|files|data|source)|" +
            "initial (state|contents?)|source material|without (access|seeing)|cannot (be )?(fact-)?checked|cannot see)",
    )

    fun repeats(earlier: List<ReviewVerdict>, now: ReviewVerdict, criteria: List<String>): Boolean {
        val issues = now.issues.ifEmpty { listOf(now.summary) }
        val before = earlier.flatMap { it.issues.ifEmpty { listOf(it.summary) } }
        return issues.isNotEmpty() && before.isNotEmpty() && issues.all { issue -> before.any { same(it, issue, criteria) } }
    }

    fun same(a: String, b: String, criteria: List<String> = emptyList()): Boolean {
        val x = strip(a)
        val y = strip(b)
        if (TeamGuards.similar(x, y)) return true
        if (asksForEvidence(x) && asksForEvidence(y)) return true
        val sx = Words.stems(x)
        val sy = Words.stems(y)
        // A file's own name is not a shared word: every issue about count.js says "count" (review of 7 December 2026).
        val names = Words.stems((Words.fileNames(x) + Words.fileNames(y)).joinToString(" ") { it.replace('.', ' ') })
        val shared = overlap(sx, sy)
        val sharedBesidesNames = overlap(sx - names, sy - names)
        val ax = anchors(x, criteria)
        val ay = anchors(y, criteria)
        val common = ax.intersect(ay)
        if (ax.isNotEmpty() && ay.isNotEmpty() && common.size.toDouble() / ax.union(ay).size >= ANCHORS) {
            // The same number, quote or criterion with some shared words is one concern; the same file alone is not: two
            // faults of one program both name it, so they must share half of their other words.
            if (common.any { !it.startsWith("file:") } && shared >= SOME_WORDS) return true
            if (sharedBesidesNames >= ANCHORED_WORDS) return true
        }
        return sharedBesidesNames >= WORDS
    }

    private fun overlap(a: Set<String>, b: Set<String>): Double =
        if (a.isEmpty() || b.isEmpty()) 0.0 else a.intersect(b).size.toDouble() / minOf(a.size, b.size)

    fun asksForEvidence(issue: String): Boolean = ASKS_FOR_EVIDENCE.containsMatchIn(issue)

    /** Files, numbers, quoted text and the completion criteria [issue] is about. */
    fun anchors(issue: String, criteria: List<String>): Set<String> {
        val out = HashSet<String>()
        Words.fileNames(issue).forEach { out += "file:$it" }
        Words.numbers(issue).forEach { out += "n:$it" }
        Words.quotes(issue).forEach { out += "q:${Words.normal(it)}" }
        val stems = Words.stems(issue)
        criteria.forEachIndexed { i, criterion ->
            val c = Words.stems(criterion)
            if (c.isNotEmpty() && c.intersect(stems).size.toDouble() / c.size >= CRITERION) out += "c:$i"
        }
        return out
    }

    private fun strip(issue: String) = issue.trim().removePrefix(FactCheck.FACT_ISSUE).trim()
}

/** Small word tools for comparing what reviewers and authors wrote, without a model. */
internal object Words {
    private val NUMBER = Regex("(?<![\\p{L}\\d])\\d[\\d,]*(?:\\.\\d+)?")
    private val WORD = Regex("\\p{L}[\\p{L}'’]*")
    private val FILE = Regex("[\\w-]+\\.(?:txt|md|markdown|csv|tsv|json|js|mjs|py|html?|xml|ya?ml|kt|java|sh|log|css|ts)\\b", RegexOption.IGNORE_CASE)
    private val QUOTE = Regex("\"([^\"]{3,200})\"|“([^”]{3,200})”|(?<![\\p{L}\\d])'([^']{3,200})'(?![\\p{L}\\d])")
    private val SUFFIXES = listOf("ations", "ation", "ings", "ing", "edly", "ies", "ied", "ed", "es", "ly", "ment", "s", "e")
    val STOP = setOf(
        "the", "and", "for", "are", "but", "not", "you", "all", "any", "can", "had", "has", "have", "her", "his", "its", "was", "were",
        "will", "with", "this", "that", "these", "those", "there", "their", "them", "they", "then", "than", "from", "into", "onto",
        "about", "which", "what", "when", "where", "while", "who", "whom", "why", "how", "does", "did", "doing", "done", "been", "being",
        "also", "only", "just", "more", "most", "some", "such", "each", "every", "other", "very", "should", "would", "could", "must",
        "may", "might", "shall", "our", "your", "yours", "out", "over", "under", "again", "once", "here", "both", "same", "own",
        "result", "results", "task", "tasks", "author", "operator", "agent", "reviewer", "review", "please", "make", "sure", "ensure",
        "need", "needs", "it's", "don't", "doesn't", "isn't", "aren't", "because", "since", "still", "already",
    )

    fun normal(text: String): String = text.lowercase().replace(Regex("\\s+"), " ").trim()

    /** The numbers in [text], without thousands commas or a zero fraction: "$4,540.00" is "4540". */
    fun numbers(text: String): Set<String> = NUMBER.findAll(text).map { m ->
        val plain = m.value.replace(",", "").trimEnd('.')
        if ('.' in plain) plain.trimEnd('0').trimEnd('.') else plain
    }.filter { it.isNotEmpty() }.toSet()

    /** The words of [text], lower-cased. */
    fun tokens(text: String): Set<String> = WORD.findAll(text.lowercase()).map { it.value.trim('\'', '’') }.toSet()

    fun fileNames(text: String): Set<String> = FILE.findAll(text).map { it.value.lowercase() }.toSet()

    fun quotes(text: String): List<String> =
        QUOTE.findAll(text).map { m -> m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty().trim() }.filter { it.isNotEmpty() }.toList()

    /** The content words of [text], stemmed roughly ("verified", "verifying" and "verify" share "verif"). */
    fun stems(text: String): Set<String> = WORD.findAll(text.lowercase()).map { it.value.trim('\'', '’') }
        .filter { it.length >= 3 && it !in STOP }.map(::stem).toSet()

    fun stem(word: String): String {
        var w = word
        for (suffix in SUFFIXES) {
            if (w.length - suffix.length >= 4 && w.endsWith(suffix)) {
                w = w.dropLast(suffix.length)
                break
            }
        }
        return if (w.endsWith("i") || w.endsWith("y")) w.dropLast(1).ifEmpty { w } else w
    }
}
