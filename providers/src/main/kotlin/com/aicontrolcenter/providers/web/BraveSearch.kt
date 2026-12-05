package com.aicontrolcenter.providers.web

import com.aicontrolcenter.core.activity.EgressInfo
import com.aicontrolcenter.core.activity.EgressOrigin
import com.aicontrolcenter.core.operator.WebSearchHit
import com.aicontrolcenter.core.operator.WebSearchResult
import com.aicontrolcenter.core.operator.WebSearcher
import com.aicontrolcenter.core.registry.Locality
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Brave Search's web search (`/res/v1/web/search`) with the owner's own key from Settings. Only that endpoint: never
 * Brave's AI answers or summaries (the on-phone team uses no outside AI). The key goes in the `X-Subscription-Token`
 * header and nowhere else; redirects are not followed, so it is never sent to another host. Every request is reported
 * to [onRequestSent] as it is sent, with the origin (agent and task) of the search.
 *
 * @param apiKey reads the owner's key when a search is made; null or blank: [WebSearchResult.Failed].
 */
class BraveSearch(
    private val apiKey: suspend () -> String?,
    client: OkHttpClient? = null,
    private val onRequestSent: (EgressInfo, EgressOrigin?) -> Unit = { _, _ -> },
    private val endpoint: HttpUrl = ENDPOINT.toHttpUrl(),
    timeoutMs: Long = 15_000,
) : WebSearcher {
    private val client: OkHttpClient = (client?.newBuilder() ?: OkHttpClient.Builder())
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()

    override suspend fun search(query: String, maxResults: Int): WebSearchResult {
        val key = apiKey()?.trim()?.takeIf { it.isNotEmpty() } ?: return WebSearchResult.Failed("No Brave Search key is set in Settings.")
        val url = endpoint.newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("count", maxResults.coerceIn(1, MAX_COUNT).toString())
            .build()
        val request = Request.Builder().url(url).get()
            .header("Accept", "application/json")
            .header("X-Subscription-Token", key)
            .build()
        val origin = EgressOrigin.current()
        onRequestSent(EgressInfo(url.host, Locality.CLOUD, purpose = PURPOSE, approxBytes = url.toString().length.toLong()), origin)
        return try {
            val (code, body) = fetch(request)
            when {
                code == 401 || code == 403 -> WebSearchResult.Failed("Brave Search did not accept the key (HTTP $code).")
                code == 429 -> WebSearchResult.Failed("Brave Search's limit for this key is reached for now (HTTP 429).")
                code !in 200..299 -> WebSearchResult.Failed("Brave Search answered HTTP $code.")
                else -> parse(body, maxResults)?.let { WebSearchResult.Found(ENGINE, it) }
                    ?: WebSearchResult.Failed("Brave Search's answer could not be read.")
            }
        } catch (e: IOException) {
            WebSearchResult.Failed("Brave Search could not be reached (${e.javaClass.simpleName}).")
        }
    }

    private suspend fun fetch(request: Request): Pair<Int, String> = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { Result.success(it.code to readCapped(it)) }
                    } catch (e: IOException) {
                        Result.failure(e)
                    } catch (e: RuntimeException) {
                        Result.failure(IOException(e.javaClass.simpleName, e))
                    }
                    continuation.resumeWith(result)
                }
            },
        )
    }

    private fun readCapped(response: Response): String {
        val source = response.body.source()
        source.request(MAX_BYTES + 1)
        return source.buffer.readByteArray(minOf(source.buffer.size, MAX_BYTES)).decodeToString()
    }

    companion object {
        /** The web search endpoint, the only one this app calls. */
        const val ENDPOINT = "https://api.search.brave.com/res/v1/web/search"
        const val ENGINE = "Brave Search"
        const val PURPOSE = com.aicontrolcenter.core.operator.WebSearchEgress.PURPOSE
        private const val MAX_COUNT = 20
        private const val MAX_BYTES = 1_000_000L
        private const val SNIPPET_CHARS = 600
        private val JSON = Json { ignoreUnknownKeys = true }
        private val TAG = Regex("<[^>]{0,200}>")

        /** The results of a Brave answer, or null when it cannot be read. */
        internal fun parse(body: String, max: Int): List<WebSearchHit>? {
            val root = try {
                JSON.parseToJsonElement(body) as? JsonObject
            } catch (e: Exception) {
                null
            } ?: return null
            val results = ((root["web"] as? JsonObject)?.get("results") as? JsonArray) ?: return emptyList()
            return results.mapNotNull { it as? JsonObject }.mapNotNull { r ->
                val url = r.text("url")?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return@mapNotNull null
                WebSearchHit(plain(r.text("title") ?: url), url, plain(r.text("description").orEmpty()).take(SNIPPET_CHARS))
            }.take(max)
        }

        private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        /** Brave marks the search words with `<strong>`; the text is wanted plain. */
        private fun plain(s: String): String = TAG.replace(s, "")
            .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
            .filter { it == ' ' || !it.isISOControl() }.trim()
    }
}
