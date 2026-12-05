package com.aicontrolcenter.core.operator

/** One search result: a page's title, its address and a short piece of its text. */
data class WebSearchHit(val title: String, val url: String, val snippet: String)

/** The outcome of [WebSearcher.search]. */
sealed interface WebSearchResult {
    /** [engine] names the search engine for the owner and the agent ("Wikipedia", "Brave Search"). */
    data class Found(val engine: String, val hits: List<WebSearchHit>) : WebSearchResult

    /** Not searched, or the search failed: why, in plain words. */
    data class Failed(val reason: String) : WebSearchResult
}

/**
 * A web search by a SEARCH ENGINE: words in, a list of pages out. Never an AI answer engine: the on-phone team uses no
 * outside AI (the owner's rule), and a search engine's results are pages, not answers. Implementations log every request
 * that leaves the phone with its search words; local-only mode is the broker's.
 */
fun interface WebSearcher {
    suspend fun search(query: String, maxResults: Int): WebSearchResult
}

/**
 * Search words as they may leave the phone. A model writes them from a task's result, which can hold the owner's own
 * details: an email address, a web address with a token in it, a phone or card number. Those are removed, along with
 * any run of 7 or more digits (with any spaces, dots, dashes or slashes between them: phone and card numbers, network
 * addresses) and characters that are not letters, digits or
 * plain punctuation. What is left is cut to [MAX_CHARS] at a word boundary.
 */
object SearchWords {
    const val MAX_CHARS = 120

    private val EMAIL = Regex("[\\p{L}\\p{N}._%+-]+@[\\p{L}\\p{N}.-]+\\.[\\p{L}]{2,}")
    private val URL = Regex("(?i)\\b(?:https?://|ftp://|www\\.)\\S+")
    private val LONG_DIGITS = Regex("(?:\\d[\\s./-]*){6,}\\d")
    private val ALLOWED = Regex("[^\\p{L}\\p{N}\\s.,'’()&:/-]")
    private val SPACES = Regex("\\s+")

    /** [words] cleaned; empty when nothing searchable is left. */
    fun clean(words: String): String {
        var text = EMAIL.replace(words, " ")
        text = URL.replace(text, " ")
        // Spaces are made single before the numbers are looked for, so "4111  1111" is still one number.
        text = SPACES.replace(text, " ")
        text = LONG_DIGITS.replace(text, " ")
        text = ALLOWED.replace(text, " ")
        text = SPACES.replace(text, " ").trim()
        if (text.length > MAX_CHARS) text = text.take(MAX_CHARS).substringBeforeLast(' ').trim()
        return if (text.any { it.isLetterOrDigit() }) text else ""
    }
}

/** The log's words for a search request that left the phone ([com.aicontrolcenter.core.activity.EgressInfo.purpose]). */
object WebSearchEgress {
    const val PURPOSE = "web search request (the search words and standard headers)"
}
