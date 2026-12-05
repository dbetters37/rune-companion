package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.tasks.ReviewDecision

/**
 * The reviewer's fact-check pass (5 December 2026): after the criteria review, a result that states facts is checked a
 * second time with a brief that asks only whether each factual statement is true ([BriefWriter.factCheck]). The result
 * passes only when both passes approve; the issues of both go back to the author in one revision.
 */
internal object FactCheck {
    private val CODE_BLOCK = Regex("```.*?```", RegexOption.DOT_MATCHES_ALL)
    private val SENTENCE_END = Regex("[.!?:;\\n]")
    private val WORD = Regex("[\\p{L}][\\p{L}'’-]*")
    private val MONTHS = setOf(
        "january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december",
    )

    /**
     * Whether [result] states facts that can be right or wrong: a number, a month, or a name (a capitalised word inside
     * a sentence). Code blocks and headings are left out. A result that only says what was done ("Saved the list as
     * packing.md.") has none, and its fact check would be a call for nothing.
     */
    fun statesFacts(result: String): Boolean {
        val text = CODE_BLOCK.replace(result, " ")
            .lineSequence().filterNot { it.trimStart().startsWith("#") || it.trimStart().startsWith("[") }.joinToString("\n")
        if (text.any { it.isDigit() }) return true
        for (sentence in text.split(SENTENCE_END)) {
            val words = WORD.findAll(sentence).map { it.value }.toList()
            if (words.any { it.lowercase() in MONTHS }) return true
            if (words.drop(1).any { it.length > 1 && it[0].isUpperCase() && it.drop(1).any(Char::isLowerCase) }) return true
        }
        return false
    }

    /**
     * One verdict from the criteria review and the fact check. Approved only when both approve. The fact check's
     * "rejected" means the result is about something else, which is the criteria review's question: it counts as
     * "revise" there, so a slip of the second pass never throws a result away. An unreadable fact check leaves the
     * criteria verdict as it is, with a note.
     */
    fun combine(criteria: VerdictReading.Read, facts: VerdictReading?): VerdictReading.Read {
        val read = when (facts) {
            null -> return criteria
            is VerdictReading.Unreadable -> return criteria.copy(summary = "${criteria.summary} $UNREADABLE (${facts.why}).")
            is VerdictReading.Read -> facts
        }
        val factDecision = if (read.decision == ReviewDecision.REJECTED) ReviewDecision.REVISE else read.decision
        val decision = listOf(criteria.decision, factDecision).maxBy { severity(it) }
        val issues = criteria.issues + read.issues.map { "$FACT_ISSUE $it" }
        val summary = if (read.decision == ReviewDecision.APPROVED) "${criteria.summary} $FACTS_HOLD"
        else "${criteria.summary} $FACT_SUMMARY ${read.summary}"
        return VerdictReading.Read(decision, summary, if (decision == ReviewDecision.APPROVED) emptyList() else issues)
    }

    /** The statements the fact check could not confirm ("notes"), at most [MAX_NOTES], each cut short. */
    fun notes(answer: String): List<String> {
        val json = JsonReply.firstObject(answer) ?: return emptyList()
        return json.field("notes", "not_confirmed", "unconfirmed").texts().map { it.trim().take(MAX_NOTE) }.filter { it.isNotEmpty() }.take(MAX_NOTES)
    }

    private const val MAX_NOTES = 5
    private const val MAX_NOTE = 300

    private fun severity(decision: ReviewDecision) = when (decision) {
        ReviewDecision.APPROVED -> 0
        ReviewDecision.REVISE -> 1
        ReviewDecision.REJECTED -> 2
    }

    /** Opens an issue the fact check found. */
    const val FACT_ISSUE = "Fact:"

    /** Opens the fact check's summary in the combined one. */
    const val FACT_SUMMARY = "Fact check:"

    /** Said when the fact check found no error. */
    const val FACTS_HOLD = "Fact check: no factual error found."

    /** Said when the fact check's answer could not be read. */
    const val UNREADABLE = "The fact check's answer could not be read"

    /** Opens the statements a web search could not confirm, in the summary. */
    const val NOT_CONFIRMED = "Not confirmed by a web search:"

    /** Said when the fact check could not be done at all; the criteria review decides alone. */
    const val NOT_DONE = "The fact check could not be done"
}
