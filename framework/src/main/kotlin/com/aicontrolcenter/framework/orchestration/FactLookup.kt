package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.operator.SearchWords
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * The look-up before a fact check (5 December 2026). A model knows facts only up to its training, and a small model on
 * this phone knows few; so before the fact-check pass the checker names up to [MAX_CHECKS] statements it cannot be sure
 * of, with search words, in one JSON call without tools ([BriefWriter.lookup]). The app cleans the words
 * ([SearchWords.clean]: no email addresses, web addresses or long numbers leave the phone), runs `web.search` as the
 * reviewer through the normal executor and permission broker (so local-only mode blocks it and the log has each search
 * with its words), and puts at most [MAX_RESULT_CHARS] of what was found into the fact-check brief, framed as data.
 * A statement the model cannot know and the search does not confirm is a note, not a reason to revise.
 *
 * Privacy (bench 2026-12-06: the owner's note lines and file names went out as search words): only words of the
 * public world are searched. The look-up is skipped for work that read the owner's material ([PrivateWork], the
 * workspace included), and each check left is dropped when a word of it comes from the owner's files, notes or
 * the evidence shown to the reviewer without also being in the objective or in a web page the team read
 * ([publicOnly]). When in doubt, nothing is searched.
 */
internal object FactLookup {
    /** At most this many statements are looked up for one fact check. */
    const val MAX_CHECKS = 3

    /** Results per search. */
    const val RESULTS_PER_SEARCH = 2

    /** About 1,000 tokens of results in all (4 characters a token). */
    const val MAX_RESULT_CHARS = 4_000

    val SEARCH_TOOL = ToolId("web.search")
    const val SEARCH_FUNCTION = "web_search"

    /** One statement to look up and the words to search for. */
    data class Check(val fact: String, val search: String)

    /** The checks in the model's answer, with the words cleaned; checks with nothing searchable left are dropped. */
    fun checks(answer: String): List<Check> {
        val json = JsonReply.firstObject(answer) ?: return emptyList()
        val items = json.field("checks", "lookups", "facts") as? JsonArray ?: return emptyList()
        return items.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val words = SearchWords.clean(obj.field("search", "query", "words").text().orEmpty())
            if (words.isEmpty()) return@mapNotNull null
            Check(obj.field("fact", "statement", "claim").text().orEmpty().take(MAX_FACT_CHARS), words)
        }.distinctBy { it.search.lowercase() }.take(MAX_CHECKS)
    }

    /**
     * The [checks] whose search words carry nothing private: a word that is in [privateText] (workspace files, the owner's
     * notes, anything the reviewer was shown from the workspace) and not in [publicText] (the objective, which the owner
     * typed, and the text of web pages the team read) drops the whole check. Short common words do not count.
     */
    fun publicOnly(checks: List<Check>, publicText: String, privateText: String): List<Check> {
        if (privateText.isBlank()) return checks
        val public = searchTokens(publicText)
        val private = searchTokens(privateText)
        return checks.filter { check -> searchTokens(check.search).none { it in private && it !in public } }
    }

    /** The words and numbers of [text] that can identify something: lower-cased, at least 3 letters or any number. */
    fun searchTokens(text: String): Set<String> =
        TOKEN.findAll(text.lowercase()).map { it.value }.filter { (it.length >= 3 || it.any(Char::isDigit)) && it !in Words.STOP }.toSet()

    private val TOKEN = Regex("[\\p{L}\\p{N}]+")

    /** The `web.search` call for [check], numbered [n]. */
    fun call(check: Check, n: Int): ToolCallRequest = ToolCallRequest(
        "lookup-$n", SEARCH_FUNCTION,
        buildJsonObject {
            put("query", check.search)
            put("max_results", RESULTS_PER_SEARCH)
        },
    )

    /** What one search found, as the fact check reads it: the statement, the words, and the pages with their text. */
    data class Found(val check: Check, val ok: Boolean, val engine: String?, val hits: List<Triple<String, String, String>>, val why: String?)

    /** Reads a search's outcome: its hits from the tool's data, or why it did not work. */
    fun found(check: Check, ok: Boolean, content: String, data: kotlinx.serialization.json.JsonElement?): Found {
        val obj = data as? JsonObject
        if (!ok || obj == null) return Found(check, false, null, emptyList(), content.lineSequence().firstOrNull()?.take(200))
        val hits = (obj["hits"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { hit ->
            Triple(hit.string("title"), hit.string("url"), hit.string("snippet"))
        }
        return Found(check, true, obj.string("engine").ifEmpty { null }, hits, null)
    }

    /**
     * The results as one text for the fact-check brief, at most [MAX_RESULT_CHARS]: each statement, its search words and
     * what was found, each piece of page text cut short so every statement gets its share. Null when nothing was found.
     */
    fun text(found: List<Found>): String? {
        if (found.none { it.ok && it.hits.isNotEmpty() }) return null
        val share = MAX_RESULT_CHARS / found.size.coerceAtLeast(1)
        val text = buildString {
            for ((i, f) in found.withIndex()) {
                val piece = buildString {
                    append("${i + 1}. Statement: ${f.check.fact.ifBlank { "(not given)" }}\n")
                    append("   Searched ${f.engine ?: "the web"} for: ${f.check.search}\n")
                    when {
                        !f.ok -> append("   The search did not work${f.why?.let { ": $it" }.orEmpty()}\n")
                        f.hits.isEmpty() -> append("   Nothing was found.\n")
                        else -> for ((title, url, snippet) in f.hits) {
                            append("   - $title ($url)")
                            if (snippet.isNotBlank()) append(": ${snippet.replace('\n', ' ')}")
                            append('\n')
                        }
                    }
                }
                append(if (piece.length > share) piece.take(share - 1).substringBeforeLast(' ') + "…\n" else piece)
            }
        }
        return text.trimEnd().take(MAX_RESULT_CHARS)
    }

    private fun JsonObject.string(name: String): String = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()

    private const val MAX_FACT_CHARS = 300
}
