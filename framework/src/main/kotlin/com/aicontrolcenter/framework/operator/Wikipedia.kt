package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.operator.WebReadLimits
import com.aicontrolcenter.core.operator.WebReadResult
import com.aicontrolcenter.core.operator.WebReader
import com.aicontrolcenter.core.operator.WebSearchHit
import com.aicontrolcenter.core.operator.WebSearchResult
import com.aicontrolcenter.core.operator.WebSearcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Wikipedia through its own public APIs, with no key: the search (`w/rest.php/v1/search/page`) and plain-text extracts
 * (`w/api.php` with `prop=extracts&explaintext=1`). Every request goes through the app's [WebReader], so it is logged
 * as it leaves the phone and refused for a private address like any other page read.
 */
object Wikipedia {
    /** The language and title of a Wikipedia article address (`https://en.wikipedia.org/wiki/Paris`), or null. */
    fun articleOf(url: String): Pair<String, String>? {
        val uri = try {
            URI(url.trim())
        } catch (e: Exception) {
            return null
        }
        val host = uri.host?.lowercase() ?: return null
        val lang = LANGUAGE_HOST.matchEntire(host)?.groupValues?.get(1) ?: return null
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return null
        val path = uri.rawPath ?: return null
        if (!path.startsWith("/wiki/") || uri.rawQuery != null) return null
        val title = try {
            URLDecoder.decode(path.removePrefix("/wiki/").replace("+", "%2B"), Charsets.UTF_8.name())
        } catch (e: IllegalArgumentException) {
            return null
        }.replace('_', ' ').trim()
        // Special and talk pages have no article text; they are read as ordinary pages.
        if (title.isEmpty() || title.contains(':')) return null
        return lang to title
    }

    /** One article as plain text. */
    data class Article(val title: String, val url: String, val text: String)

    /** The article [title] in [lang] as plain text, or null when Wikipedia has no such article or did not answer. */
    suspend fun plainText(reader: WebReader, limits: WebReadLimits, lang: String, title: String): Article? {
        val url = "${api(lang)}?action=query&format=json&formatversion=2&prop=extracts&explaintext=1&redirects=1&titles=${encode(title)}"
        val page = pagesOf(reader.read(url, limits))?.firstOrNull() ?: return null
        if (page.flag("missing") || page.flag("invalid")) return null
        val text = page.text("extract")?.takeIf { it.isNotBlank() } ?: return null
        val found = page.text("title") ?: title
        return Article(found, articleUrl(lang, found), HtmlText.clean(text).trim())
    }

    /** Short intro extracts for [titles], by title; titles Wikipedia does not know are left out. */
    suspend fun intros(reader: WebReader, limits: WebReadLimits, lang: String, titles: List<String>): Map<String, String> {
        if (titles.isEmpty()) return emptyMap()
        val url = "${api(lang)}?action=query&format=json&formatversion=2&prop=extracts&exintro=1&explaintext=1" +
            "&exsentences=$INTRO_SENTENCES&exlimit=${titles.size}&redirects=1&titles=${encode(titles.joinToString("|"))}"
        val result = reader.read(url, limits)
        val pages = pagesOf(result) ?: return emptyMap()
        // A redirect ("NYC" to "New York City") changes the title: the answer's redirect list maps it back.
        val redirects = (result as? WebReadResult.Page)?.let { parse(it.body) }?.obj("query")?.array("redirects").orEmpty()
            .mapNotNull { it as? JsonObject }.mapNotNull { r -> r.text("to")?.let { to -> to to (r.text("from") ?: to) } }.toMap()
        return pages.mapNotNull { p ->
            val title = p.text("title") ?: return@mapNotNull null
            val extract = p.text("extract")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            (redirects[title] ?: title) to HtmlText.clean(extract).trim()
        }.toMap()
    }

    /** The address of the article [title] in [lang]. */
    fun articleUrl(lang: String, title: String): String = "https://$lang.wikipedia.org/wiki/" + encode(title.replace(' ', '_')).replace("%2F", "/")

    internal fun api(lang: String) = "https://$lang.wikipedia.org/w/api.php"

    internal fun encode(s: String): String = URLEncoder.encode(s, Charsets.UTF_8.name()).replace("+", "%20")

    private fun pagesOf(result: WebReadResult): List<JsonObject>? {
        val page = result as? WebReadResult.Page ?: return null
        if (page.status !in 200..299 || page.truncated) return null
        return parse(page.body)?.obj("query")?.array("pages")?.mapNotNull { it as? JsonObject }
    }

    internal fun parse(body: String): JsonObject? = try {
        JSON.parseToJsonElement(body) as? JsonObject
    } catch (e: Exception) {
        null
    }

    internal fun JsonObject.obj(name: String): JsonObject? = this[name] as? JsonObject
    internal fun JsonObject.array(name: String): JsonArray? = this[name] as? JsonArray
    internal fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun JsonObject.flag(name: String): Boolean = (this[name] as? JsonPrimitive)?.booleanOrNull == true || (this[name] as? JsonPrimitive)?.contentOrNull == ""

    private val JSON = Json { ignoreUnknownKeys = true }
    private val LANGUAGE_HOST = Regex("([a-z]{2,3}(?:-[a-z]+)?)(?:\\.m)?\\.wikipedia\\.org")
    private const val INTRO_SENTENCES = 3
}

/**
 * Searches Wikipedia ([Wikipedia]): its own search, then a short plain-text intro of each article found, so one search
 * answers most look-ups without reading a page. No key; Wikipedia learns the search words.
 */
class WikipediaSearch(
    private val reader: WebReader,
    limits: WebReadLimits = WebReadLimits(maxBytes = 300_000, timeoutMs = 15_000),
    private val lang: String = "en",
) : WebSearcher {
    /** Both requests of a search are logged as a search ([WebSearchEgress]), not as page reads. */
    private val limits = limits.copy(purpose = com.aicontrolcenter.core.operator.WebSearchEgress.PURPOSE)

    override suspend fun search(query: String, maxResults: Int): WebSearchResult {
        val url = "https://$lang.wikipedia.org/w/rest.php/v1/search/page?q=${Wikipedia.encode(query)}&limit=${maxResults.coerceIn(1, 10)}"
        val page = when (val r = reader.read(url, limits)) {
            is WebReadResult.Page -> r
            is WebReadResult.Refused -> return WebSearchResult.Failed(r.reason)
            is WebReadResult.Failed -> return WebSearchResult.Failed(r.reason)
        }
        if (page.status !in 200..299) return WebSearchResult.Failed("Wikipedia answered HTTP ${page.status}.")
        val found = with(Wikipedia) {
            parse(page.body)?.array("pages")?.mapNotNull { it as? JsonObject }
        } ?: return WebSearchResult.Failed("Wikipedia's answer could not be read.")
        val titles = found.mapNotNull { with(Wikipedia) { it.text("title") } }.take(maxResults)
        // The intros are a second request; when it fails, the search's own short description is used.
        val intros = Wikipedia.intros(reader, limits, lang, titles)
        val hits = found.take(maxResults).mapNotNull { p ->
            val title = with(Wikipedia) { p.text("title") } ?: return@mapNotNull null
            val fallback = with(Wikipedia) {
                listOfNotNull(p.text("description"), p.text("excerpt")?.let { HtmlText.convert(it).text.trim() }).joinToString(" — ")
            }
            WebSearchHit(title, Wikipedia.articleUrl(lang, title), (intros[title] ?: fallback).take(SNIPPET_CHARS))
        }
        return WebSearchResult.Found(ENGINE, hits)
    }

    companion object {
        const val ENGINE = "Wikipedia"
        const val SNIPPET_CHARS = 600
    }
}

/**
 * Brave Search when the owner saved a key for it, otherwise [otherwise] (Wikipedia). When Brave does not answer,
 * Wikipedia is searched instead and the engine's name says why.
 */
class KeyedSearcher(
    private val hasKey: suspend () -> Boolean,
    private val withKey: WebSearcher,
    private val otherwise: WebSearcher,
) : WebSearcher {
    override suspend fun search(query: String, maxResults: Int): WebSearchResult {
        if (!hasKey()) return otherwise.search(query, maxResults)
        return when (val r = withKey.search(query, maxResults)) {
            is WebSearchResult.Found -> r
            is WebSearchResult.Failed -> when (val fallback = otherwise.search(query, maxResults)) {
                is WebSearchResult.Found -> fallback.copy(engine = "${fallback.engine} (the search with your key did not work: ${r.reason})")
                is WebSearchResult.Failed -> WebSearchResult.Failed("${r.reason} ${fallback.reason}")
            }
        }
    }
}
