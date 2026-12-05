package com.aicontrolcenter.providers.web

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.activity.EgressInfo
import com.aicontrolcenter.core.activity.EgressOrigin
import com.aicontrolcenter.core.operator.WebSearchResult
import com.aicontrolcenter.providers.MockServerTest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import mockwebserver3.MockResponse
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Brave Search with the owner's key: the web search endpoint only, the key in its header, every request logged. */
class BraveSearchTest : MockServerTest() {
    private val sent = mutableListOf<Pair<EgressInfo, EgressOrigin?>>()

    private fun brave(key: String? = "owner-key") =
        BraveSearch({ key }, onRequestSent = { info, origin -> sent += info to origin }, endpoint = baseUrl("/res/v1/web/search").toHttpUrl())

    @Test
    fun `a search sends the words and the owner's key to the web search endpoint and reads the results`() = runBlocking {
        server.enqueue(
            MockResponse.Builder().addHeader("Content-Type", "application/json").body(
                """{"type":"search","web":{"results":[
                  {"title":"Eiffel <strong>Tower</strong>","url":"https://www.toureiffel.paris/en","description":"The <strong>tower</strong> is 330&nbsp;m &amp; more."},
                  {"title":"No address"},
                  {"title":"Wikipedia","url":"https://en.wikipedia.org/wiki/Eiffel_Tower","description":"Wrought-iron lattice tower."}]}}""",
            ).build(),
        )
        val origin = EgressOrigin(AgentId("agt_reviewer"), null, null)
        val result = withContext(origin) { brave().search("Eiffel Tower height", 3) }
        val found = assertIs<WebSearchResult.Found>(result)
        assertEquals("Brave Search", found.engine)
        assertEquals(listOf("Eiffel Tower", "Wikipedia"), found.hits.map { it.title })
        assertEquals("https://www.toureiffel.paris/en", found.hits.first().url)
        assertTrue("tower is 330" in found.hits.first().snippet && "&amp;" !in found.hits.first().snippet, found.hits.first().snippet)

        val request = server.takeRequest()
        assertEquals("/res/v1/web/search", request.url.encodedPath)
        assertEquals("Eiffel Tower height", request.url.queryParameter("q"))
        assertEquals("3", request.url.queryParameter("count"))
        assertEquals(setOf("q", "count"), request.url.queryParameterNames, "no AI answer or summary is asked for")
        assertEquals("owner-key", request.headers["X-Subscription-Token"])
        assertEquals(1, sent.size)
        assertEquals(BraveSearch.PURPOSE, sent.single().first.purpose)
        assertEquals(origin.agentId, sent.single().second?.agentId)
    }

    @Test
    fun `without a key nothing is sent, and a refused key or limit says so plainly`() = runBlocking {
        assertTrue("No Brave Search key" in assertIs<WebSearchResult.Failed>(brave(key = " ").search("x", 3)).reason)
        assertEquals(0, server.requestCount)
        assertTrue(sent.isEmpty())

        server.enqueue(MockResponse.Builder().code(401).build())
        assertTrue("did not accept the key" in assertIs<WebSearchResult.Failed>(brave().search("x", 3)).reason)
        server.enqueue(MockResponse.Builder().code(429).build())
        assertTrue("limit for this key" in assertIs<WebSearchResult.Failed>(brave().search("x", 3)).reason)
    }

    @Test
    fun `a redirect is not followed, so the key never reaches another host`() = runBlocking {
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "https://elsewhere.example/steal").build())
        assertIs<WebSearchResult.Failed>(brave().search("x", 3))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `the endpoint is Brave's web search and nothing else`() {
        assertEquals("https://api.search.brave.com/res/v1/web/search", BraveSearch.ENDPOINT)
    }
}
