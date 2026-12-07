package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.tasks.ReviewDecision

/**
 * The reviewer's fact-check pass (5 December 2026): after the criteria review, a result that states checkable facts is
 * checked a second time with a brief that asks only whether each factual statement is true ([BriefWriter.factCheck]).
 *
 * Since the task bench of 6 December 2026 (three of eight objectives never ended, each on a fact check that could not
 * see the files, or invented an error):
 *  - it runs only when the result (or a file the task wrote) states facts worth checking: arithmetic, amounts of money,
 *    units, or a public-world fact ([worthChecking]), not merely a digit in a to-do list;
 *  - its "revise" counts only for an issue that quotes a statement of the result and gives a different value
 *    ([concrete]); a "revise" without one, and a "cant_check", are notes and never override the criteria review;
 *  - it sees the files the task touched ([ReviewEvidence]), so "the source was not provided" has no cause.
 */
internal object FactCheck {
    private val CODE_BLOCK = Regex("```.*?```", RegexOption.DOT_MATCHES_ALL)
    private val INLINE_CODE = Regex("`[^`\\n]*`")
    private val MASKS = listOf(
        // File names and paths, list numbers, counters like "(2)", clock times, ordinals, sizes, "Day 2".
        Regex("[\\w./-]*\\w\\.[A-Za-z][A-Za-z0-9]{0,5}\\b"),
        Regex("(?m)^\\s*(\\d+[.)]|[-*•+])\\s"),
        Regex("\\(\\d{1,3}\\)"),
        Regex("(?i)\\b\\d{1,2}(:\\d{2})?\\s*(am|pm)\\b|\\b\\d{1,2}:\\d{2}\\b"),
        Regex("(?i)\\b\\d+(st|nd|rd|th)\\b"),
        Regex("(?i)\\b\\d+(\\.\\d+)?\\s*(bytes?|kb|mb|gb)\\b"),
        Regex("(?i)\\b(step|day|week|part|round|item|task|option|version|v)\\s*\\d+\\b"),
    )
    private val ARITHMETIC = Regex("\\d\\s*([+×*/÷=]|\\sx\\s)\\s*[$€£]?\\s*\\d")
    private val MONEY = Regex("(?i)[$€£¥]\\s?\\d|\\d\\s?(dollars?|euros?|pounds sterling|usd|eur|gbp|cents?)\\b")
    private val UNITS = Regex("(?i)\\d\\s?(°|degrees?|percent\\b|%|km\\b|kilomet|miles?\\b|kg\\b|kilos?\\b|lbs?\\b|ft\\b|feet\\b|metres?\\b|meters?\\b|celsius|fahrenheit|calories|kcal|litres?|liters?)")
    private val AMOUNT = Regex("(?i)\\b(million|billion|thousand|total|sum|average|subtotal|altogether|in all|per (year|month|week|day|person|meal|hour)|a (year|month|week)|annual|yearly|monthly|weekly|left ?over|remaining|savings?|costs?|price|budget|population)\\b")
    private val PUBLIC = Regex("(?i)\\b(capital|population|founded|born|died|invented|discovered|elevation|height|tallest|largest|smallest|longest|highest|president|prime minister|king|queen|located|opened|built|released|published|launched|won|elected|signed|happened|began|ended|wrote|written)\\b")
    private val NUMBER = Regex("(?<![\\p{L}\\d])\\d")
    private val MONTH_OR_YEAR = Regex("(?i)\\b(january|february|march|april|may|june|july|august|september|october|november|december|1[0-9]{3}|20[0-9]{2})\\b")
    private val NAME = Regex("\\b\\p{Lu}\\p{Ll}{2,}")
    private val CORRECTION = Regex("(?i)(should be|should read|is actually|actually is|correct (value |answer |figure |total |number )?is|instead of|→|->|=>)")

    /**
     * Whether [text] (a result, with the text of the files the task wrote) states facts worth a fact check: a sum or
     * other arithmetic, an amount of money, a unit or a percentage, a number next to an amount word ("total", "per
     * month"), or a public-world statement (a capital, a population, a date of something that happened). Code, headings,
     * file names, list numbers, clock times, ordinals and sizes are not facts here. A to-do list or a folder listing has
     * none, and its fact check would be a call for nothing.
     */
    fun worthChecking(text: String): Boolean {
        var t = CODE_BLOCK.replace(text, " ")
        t = INLINE_CODE.replace(t, " ")
        t = t.lineSequence().filterNot { it.trimStart().startsWith("#") || it.trimStart().startsWith("[") }.joinToString("\n")
        for (mask in MASKS) t = mask.replace(t, " ")
        for (sentence in t.split(Regex("[!?\\n]|\\.(\\s|$)"))) {
            if (ARITHMETIC.containsMatchIn(sentence) || MONEY.containsMatchIn(sentence) || UNITS.containsMatchIn(sentence)) return true
            val number = NUMBER.containsMatchIn(sentence)
            if (number && AMOUNT.containsMatchIn(sentence)) return true
            if (PUBLIC.containsMatchIn(sentence) && (number || MONTH_OR_YEAR.containsMatchIn(sentence) || NAME.containsMatchIn(sentence))) return true
        }
        return false
    }

    /** What the fact check found, read and weighed. */
    sealed interface Reading {
        data class Approved(val summary: String) : Reading

        /** Statements quoted with a different value ([concrete]): the only kind that sends a result back. */
        data class Mismatch(val summary: String, val issues: List<String>) : Reading

        /** It could not check something, or doubted without naming a wrong value: a note, never a revision. */
        data class CantCheck(val summary: String) : Reading

        data class Unreadable(val why: String) : Reading
    }

    /**
     * Reads the fact check's [answer] against the [result] and the [evidence] it was shown: "approved"; "cant_check"
     * (or "can't check", "unverifiable" ...); "revise" or "rejected" with the issues that are [concrete], or, when none
     * is, a can't-check.
     */
    fun read(answer: String, result: String, evidence: String = "", agents: Set<String> = emptySet()): Reading {
        VerdictParser.cantCheck(answer)?.let { return Reading.CantCheck(it) }
        return when (val v = VerdictParser.review(answer)) {
            is VerdictReading.Unreadable -> Reading.Unreadable(v.why)
            is VerdictReading.Read -> when (v.decision) {
                ReviewDecision.APPROVED -> Reading.Approved(v.summary)
                else -> {
                    val kept = v.issues.ifEmpty { listOf(v.summary) }.filter { concrete(it, result, evidence, agents) }
                    if (kept.isEmpty()) Reading.CantCheck(v.summary) else Reading.Mismatch(v.summary, kept)
                }
            }
        }
    }

    /**
     * Whether [issue] names a concrete, recomputed mismatch: it points at a statement of [result] (quotes it, or names a
     * number or a name it states) AND gives a value the result does not state (a number, a quoted correction, a name, or
     * a value after "should be"). "The total equals 4540, but the result claims $4540" names no other value; "the source
     * was not provided" points at nothing: neither is a mismatch.
     *
     * Bench p11, run 3: "summary.txt ... by Operator (Agent 2ca97aa8) omits the introductory line "..." (id="b7a0c05f")" went
     * back as a must-fix only because the app's own block and agent ids, and an agent's name, were new to the result. Ids
     * and hashes and the team's [agents] are no evidence of anything, and an issue that only says something is left out
     * ("omits", "is missing", "does not include") is a can't-check, unless it names a number the result does not state or
     * corrects a value ("should be 4540").
     */
    fun concrete(issue: String, result: String, evidence: String = "", agents: Set<String> = emptySet()): Boolean {
        val text = withoutIds(issue.trim().removePrefix(FACT_ISSUE).trim(), agents)
        if (OMISSION.containsMatchIn(text) && (Words.numbers(text) - Words.numbers(result)).isEmpty() && !correctsAValue(text, Words.numbers(result), Words.tokens(result))) return false
        val known = Words.normal("$result\n$evidence")
        val resultNumbers = Words.numbers(result)
        val resultWords = Words.tokens(result)
        val quotes = Words.quotes(text)
        val anchoredQuotes = quotes.filter { Words.normal(it) in known }
        val anchored = anchoredQuotes.isNotEmpty() || Words.numbers(text).any { it in resultNumbers } || names(text).any { it in resultWords }
        if (!anchored) return false
        var rest = text
        anchoredQuotes.forEach { rest = rest.replace(it, " ") }
        val newNumber = (Words.numbers(rest) - resultNumbers).isNotEmpty()
        if (SameConcern.asksForEvidence(text) && !newNumber) return false
        val newQuote = quotes.any { Words.normal(it) !in known }
        val newName = names(rest).any { it !in resultWords }
        val corrected = correctsAValue(rest, resultNumbers, resultWords)
        return newNumber || newQuote || newName || corrected
    }

    /** "... should be 4540" / "is actually Paris": a value after a correction word that [result] does not state. */
    private fun correctsAValue(text: String, resultNumbers: Set<String>, resultWords: Set<String>): Boolean =
        CORRECTION.find(text)?.let { m ->
            val after = text.substring(m.range.last + 1).take(60).split(Regex("[.;,\\n]")).first()
            (Words.numbers(after) - resultNumbers).isNotEmpty() || names(after).any { it !in resultWords }
        } ?: false

    /** An issue that says only that something is left out. */
    private val OMISSION = Regex(
        "(?i)\\b(omits|omitted|omitting|is missing|are missing|missing|leaves out|left out|does not include|doesn't include|did not include|" +
            "does not contain|doesn't contain|does not mention|doesn't mention|not included|not mentioned|lacks)\\b",
    )

    /** The app's block and agent ids ("b7a0c05f", id="..."), hashes, and "Agent 2ca97aa8": never a fact of the result. */
    private val ID = Regex("(?i)\\b(?:id|agent|block)\\s*[=:]?\\s*[\"']?(?=[0-9a-f-]*\\d)[0-9a-f-]{6,}[\"']?|[\"']?\\b(?=[0-9a-f]*\\d)(?=[0-9a-f]*[a-f])[0-9a-f]{6,}\\b[\"']?")

    /** [issue] without ids and hashes ([ID]) and without the team's agent names (and the word "agent"). */
    private fun withoutIds(issue: String, agents: Set<String>): String {
        var t = ID.replace(issue, " ")
        for (name in agents + "Agent") if (name.isNotBlank()) t = t.replace(Regex("(?i)\\b${Regex.escape(name.trim())}\\b"), " ")
        return t
    }

    /** Capitalised words of [text] that can be names (lower-cased), without the words that open a sentence. */
    private fun names(text: String): Set<String> =
        NAME.findAll(text).map { it.value.lowercase() }.filter { it !in Words.STOP && it !in OPENERS }.toSet()

    private val OPENERS = setOf("if", "its", "however", "fact", "check", "note", "total", "sum", "file", "files", "yes", "no", "correct", "wrong")

    /**
     * One verdict from the criteria review and the fact check: a [Reading.Mismatch] makes it "revise" (the issues of
     * both go back in one revision); anything else leaves the criteria review's decision as it is, with a word in the
     * summary. An approving review is never overturned by a doubt.
     */
    fun combine(criteria: VerdictReading.Read, facts: Reading?): VerdictReading.Read = when (facts) {
        null -> criteria
        is Reading.Unreadable -> criteria.copy(summary = "${criteria.summary} $UNREADABLE (${facts.why}).")
        is Reading.Approved -> criteria.copy(summary = "${criteria.summary} $FACTS_HOLD")
        is Reading.CantCheck -> criteria.copy(summary = "${criteria.summary} $COULD_NOT_CHECK ${facts.summary.take(MAX_NOTE)}".trimEnd())
        is Reading.Mismatch -> {
            val decision = if (criteria.decision == ReviewDecision.REJECTED) ReviewDecision.REJECTED else ReviewDecision.REVISE
            VerdictReading.Read(decision, "${criteria.summary} $FACT_SUMMARY ${facts.summary}", criteria.issues + facts.issues.map { "$FACT_ISSUE $it" })
        }
    }

    /** The statements the fact check could not confirm ("notes"), at most [MAX_NOTES], each cut short. */
    fun notes(answer: String): List<String> {
        val json = JsonReply.firstObject(answer) ?: return emptyList()
        return json.field("notes", "not_confirmed", "unconfirmed").texts().map { it.trim().take(MAX_NOTE) }.filter { it.isNotEmpty() }.take(MAX_NOTES)
    }

    private const val MAX_NOTES = 5
    private const val MAX_NOTE = 300

    /** Opens an issue the fact check found. */
    const val FACT_ISSUE = "Fact:"

    /** Opens the fact check's summary in the combined one. */
    const val FACT_SUMMARY = "Fact check:"

    /** Said when the fact check found no error. */
    const val FACTS_HOLD = "Fact check: no factual error found."

    /** Said when the fact check could not check everything, or doubted without naming a wrong value. */
    const val COULD_NOT_CHECK = "Fact check: could not check everything (not an error):"

    /** Said when the fact check's answer could not be read. */
    const val UNREADABLE = "The fact check's answer could not be read"

    /** Opens the statements a web search could not confirm, in the summary. */
    const val NOT_CONFIRMED = "Not confirmed by a web search:"

    /** Said when the fact check could not be done at all; the criteria review decides alone. */
    const val NOT_DONE = "The fact check could not be done"
}
