package com.aicontrolcenter.providers.ondevice

import com.aicontrolcenter.core.llm.ChatChunk
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRequest
import com.aicontrolcenter.core.llm.FinishReason
import com.aicontrolcenter.core.llm.LlmException
import com.aicontrolcenter.core.llm.ProviderAdapter
import com.aicontrolcenter.core.llm.ProviderConnection
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainSockets
import com.aicontrolcenter.core.localbrain.BrainStartFailure
import com.aicontrolcenter.core.localbrain.BrainStop
import com.aicontrolcenter.core.localbrain.LocalBrainTexts
import com.aicontrolcenter.core.localbrain.LocalModelSettings
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.core.registry.ConnectionStatus
import com.aicontrolcenter.core.registry.ProviderKind
import com.aicontrolcenter.core.tasks.withPausableTimeout
import com.aicontrolcenter.providers.MockServerTest
import com.aicontrolcenter.providers.WEATHER_TOOL
import com.aicontrolcenter.providers.completed
import com.aicontrolcenter.providers.http.HttpTimeouts
import com.aicontrolcenter.testkit.FakeLocalBrainHost
import com.aicontrolcenter.testkit.FakeLocalModelStore
import com.aicontrolcenter.testkit.LocalBrainSamples
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The whole provider of the on-phone models against a local fake engine: the engine host is the
 * scriptable fake, and its leases point at a local HTTP server that answers as the real engine does
 * (the OpenAI Chat Completions shape, streamed).
 */
class OnDeviceAdapterFactoryTest : MockServerTest() {
    private val host = FakeLocalBrainHost()
    private val worker = LocalBrainSamples.worker
    private val checker = LocalBrainSamples.checker
    private val store = FakeLocalModelStore(installed = listOf(worker, checker))
    private val key = "engine-key-0123456789abcdef"

    private fun adapter(sockets: BrainSockets = BrainSockets.LoopbackOnly, timeouts: HttpTimeouts = HttpTimeouts()): ProviderAdapter {
        host.endpoint = { BrainEndpoint.Loopback(server.port, key) }
        return OnDeviceAdapterFactory(host, store, sockets, timeouts).create(ProviderConnection(OnPhoneModels.provider(now = 1), apiKey = null))
    }

    private fun request(model: String = worker.id.value, text: String = "Hello") = ChatRequest(model = model, messages = listOf(ChatMessage.user(text)))

    private fun delta(fields: String, finish: String? = null) =
        """{"id":"c1","object":"chat.completion.chunk","model":"engine","choices":[{"index":0,"delta":{$fields},"finish_reason":${finish?.let { "\"$it\"" }}}]}"""

    private fun enqueueAnswer(text: String = "Hi there.") = enqueueSse(
        delta(""""role":"assistant","content":null"""),
        delta(""""reasoning_content":"The owner greets me.""""),
        delta(""""content":"$text""""),
        delta("", finish = "stop"),
        """{"choices":[],"usage":{"prompt_tokens":20,"completion_tokens":6,"prompt_tokens_details":{"cached_tokens":16}}}""",
        "[DONE]",
    )

    @Test
    fun `the factory serves the on-device kind`() {
        assertEquals(ProviderKind.ON_DEVICE, OnDeviceAdapterFactory(host, store, BrainSockets.LoopbackOnly).kind)
        assertEquals("OnDeviceAdapter(On this phone)", adapter().toString())
    }

    // --- a call ---

    @Test
    fun `a streamed answer comes over the engine's channel with its key, and the engine is given back`() = runBlocking {
        enqueueAnswer()
        val chunks = adapter().client.chatStream(request()).toList()

        assertEquals(listOf(ChatChunk.Reasoning("The owner greets me."), ChatChunk.Text("Hi there.")), chunks.dropLast(1))
        val response = chunks.completed().response
        assertEquals("Hi there.", response.message.text)
        assertEquals("The owner greets me.", response.message.reasoning, "the thought arrives apart from the answer")
        assertEquals(FinishReason.STOP, response.finishReason)
        assertEquals(16, response.usage?.cachedInputTokens)

        val sent = server.takeRequest()
        assertEquals("/v1/chat/completions", sent.url.encodedPath)
        assertEquals("Bearer $key", sent.headers["Authorization"])
        assertEquals(listOf(worker.toSpec()), host.acquired.toList(), "the engine is asked for with the model's own spec, as the test button asks")
        assertEquals(emptyList(), host.openLeases, "the lease is closed")
    }

    @Test
    fun `a plain call works too and gives the engine back`() = runBlocking {
        enqueue("""{"model":"engine","choices":[{"index":0,"message":{"role":"assistant","content":"Four."},"finish_reason":"stop"}],"usage":{"prompt_tokens":9,"completion_tokens":2}}""")
        val response = adapter().client.chat(request(text = "2+2?"))
        assertEquals("Four.", response.message.text)
        assertEquals(false, takeBody()["stream"]?.jsonPrimitive?.content?.toBoolean() ?: false)
        assertEquals(emptyList(), host.openLeases)
    }

    // --- what the engine is asked ---

    @Test
    fun `prose is asked for with the model's answer cap and a thinking budget, and without JSON mode`() = runBlocking {
        enqueueAnswer()
        adapter().client.chatStream(request()).toList()
        val body = takeBody()
        assertEquals(worker.id.value, body["model"]?.jsonPrimitive?.content)
        assertEquals(worker.settings.answerCap, body["max_tokens"]?.jsonPrimitive?.int)
        assertEquals(OnPhoneRequests.WRITING, body["reasoning_budget_tokens"]?.jsonPrimitive?.int)
        assertNull(body["response_format"])
        assertNull(body["tools"])
    }

    @Test
    fun `a call that offers tools thinks briefly and is never sent in JSON mode`() = runBlocking {
        enqueueAnswer()
        adapter().client.chatStream(request().copy(tools = listOf(WEATHER_TOOL), jsonOutput = true)).toList()
        val body = takeBody()
        assertEquals(1, body["tools"]?.jsonArray?.size)
        assertNull(body["response_format"], "the engine refuses JSON mode together with tools")
        assertEquals(OnPhoneRequests.TOOL_TURN, body["reasoning_budget_tokens"]?.jsonPrimitive?.int)
    }

    @Test
    fun `a plan or review call, JSON without tools, is sent in JSON mode with the larger thinking budget`() = runBlocking {
        enqueueAnswer("{}")
        adapter().client.chatStream(request().copy(jsonOutput = true)).toList()
        val body = takeBody()
        assertEquals("json_object", (body["response_format"] as JsonObject)["type"]?.jsonPrimitive?.content)
        assertEquals(OnPhoneRequests.STRUCTURED, body["reasoning_budget_tokens"]?.jsonPrimitive?.int)
    }

    @Test
    fun `an agent's smaller output limit is kept and a larger one is cut to the model's cap`() = runBlocking {
        enqueueAnswer()
        enqueueAnswer()
        val client = adapter().client
        client.chatStream(request().copy(maxOutputTokens = 300)).toList()
        assertEquals(300, takeBody()["max_tokens"]?.jsonPrimitive?.int)
        client.chatStream(request().copy(maxOutputTokens = 50_000)).toList()
        assertEquals(worker.settings.answerCap, takeBody()["max_tokens"]?.jsonPrimitive?.int)
    }

    @Test
    fun `the model's own thinking setting is an upper bound, and zero switches thinking off`() {
        val plan = request().copy(jsonOutput = true)
        assertEquals(OnPhoneRequests.STRUCTURED, OnPhoneRequests.thinkingBudget(plan, LocalModelSettings()))
        assertEquals(100, OnPhoneRequests.thinkingBudget(plan, LocalModelSettings(thinkingBudget = 100)))
        assertEquals(0, OnPhoneRequests.thinkingBudget(plan, LocalModelSettings(thinkingBudget = 0)))
        assertEquals(OnPhoneRequests.TOOL_TURN, OnPhoneRequests.thinkingBudget(request().copy(tools = listOf(WEATHER_TOOL)), LocalModelSettings(thinkingBudget = 4_000)))
        assertTrue(OnPhoneRequests.TOOL_TURN < OnPhoneRequests.WRITING && OnPhoneRequests.WRITING < OnPhoneRequests.STRUCTURED, "small for tool turns, larger for plan and review")
    }

    @Test
    fun `a tool call the output limit cut short is kept as a call that was cut off, never as text`() = runBlocking {
        // What the real engine sent when its limit ended a workspace_write (recorded on the build machine).
        enqueueSse(
            delta(""""role":"assistant","content":null"""),
            delta(""""content":"I will write the file to the workspace.""""),
            delta(""""tool_calls":[{"index":0,"id":"abc","type":"function","function":{"name":"workspace_write","arguments":"{\"path\":\"moving/task-list.md\",\"content\":\"# Moving"}}]"""),
            delta(""""tool_calls":[{"index":0,"function":{"arguments":" house: task list\\n\\n## 8 weeks"}}]"""),
            delta("", finish = "length"),
            """{"choices":[],"usage":{"prompt_tokens":4737,"completion_tokens":90}}""",
            "[DONE]",
        )
        val response = adapter().client.chatStream(request().copy(tools = listOf(WEATHER_TOOL))).toList().completed().response
        assertEquals(FinishReason.LENGTH, response.finishReason)
        val call = response.message.toolCalls.single()
        assertEquals("workspace_write", call.name)
        assertTrue(call.wasCutOff)
        assertEquals(ToolCallRequest.CUT_OFF, call.argumentsError)
        assertEquals(JsonObject(emptyMap()), call.arguments, "nothing of the half-written arguments is kept")
        assertEquals("I will write the file to the workspace.", response.message.text)
    }

    // --- the model and its file ---

    @Test
    fun `a model whose file is not on the phone says Download again and starts nothing`() = runBlocking {
        val failure = assertFailsWith<LlmException.ModelNotFound> { adapter().client.chatStream(request(model = "sample-bigger")).toList() }
        assertEquals(LocalBrainTexts.downloadAgain("sample-bigger"), failure.message)
        assertFalse(failure.retryable)
        assertEquals(emptyList(), host.acquired.toList())
    }

    @Test
    fun `every reason an engine does not start becomes a failure the app can act on, in plain words`() = runBlocking {
        val client = adapter().client
        suspend fun failure(why: BrainStartFailure): LlmException {
            host.startFailures += why
            return assertFailsWith<LlmException> { client.chat(request()) }.also { assertEquals(emptyList(), host.openLeases) }
        }
        failure(BrainStartFailure.FILE_MISSING).let {
            assertIs<LlmException.ModelNotFound>(it)
            assertEquals(LocalBrainTexts.downloadAgain(worker.title), it.message)
        }
        failure(BrainStartFailure.NOT_ENOUGH_MEMORY).let {
            assertIs<LlmException.Overloaded>(it)
            assertTrue(it.retryable)
            assertTrue("enough free memory" in it.message.orEmpty())
        }
        failure(BrainStartFailure.STOPPED_WHILE_LOADING).let {
            assertIs<LlmException.Server>(it)
            assertTrue(it.retryable)
            assertTrue("stopped while it was loading" in it.message.orEmpty())
        }
        assertTrue(assertIs<LlmException.Server>(failure(BrainStartFailure.START_REFUSED)).retryable)
        assertTrue(assertIs<LlmException.Timeout>(failure(BrainStartFailure.COULD_NOT_CONNECT)).retryable)
        assertTrue(assertIs<LlmException.Network>(failure(BrainStartFailure.STOPPED_BY_OWNER)).retryable)
        host.ready = BrainReadiness.Unavailable(LocalBrainTexts.UNAVAILABLE)
        val unavailable = assertFailsWith<LlmException.Unsupported> { client.chat(request()) }
        assertEquals(LocalBrainTexts.UNAVAILABLE, unavailable.message)
        assertEquals(0, server.requestCount, "nothing was sent anywhere")
    }

    // --- an engine that goes away ---

    private fun enqueueBrokenStream() = server.enqueue(
        MockResponse.Builder().addHeader("Content-Type", "text/event-stream")
            .body("data: " + delta(""""content":"The list""" + "\"") + "\n\n" + " ".repeat(4096)).onResponseBody(SocketEffect.CloseSocket()).build(),
    )

    @Test
    fun `an answer that breaks off because the phone stopped the model says so and is worth trying again`() = runBlocking {
        enqueueBrokenStream()
        val call = async(Dispatchers.IO) { runCatching { adapter().client.chatStream(request()).toList() } }
        server.takeRequest()
        // The host learns the reason just after the connection dropped.
        host.kill(worker.id, BrainStop.LOW_MEMORY)
        val failure = assertIs<LlmException.Server>(call.await().exceptionOrNull())
        assertTrue(failure.retryable)
        assertEquals(
            "The phone stopped ${worker.title} because it was short of memory, so this answer was lost. The app loads it again and tries once more.",
            failure.message,
        )
        assertEquals(emptyList(), host.openLeases)
    }

    @Test
    fun `an answer that breaks off for no known reason is a lost connection, in plain words`() = runBlocking {
        enqueueBrokenStream()
        val failure = assertFailsWith<LlmException.Network> { adapter().client.chatStream(request()).toList() }
        assertTrue(failure.retryable)
        assertEquals("The answer of ${worker.title} broke off before it was complete. The app tries again.", failure.message)
        assertEquals(emptyList(), host.openLeases)
    }

    @Test
    fun `a crash and the owner's Stop are told apart`() = runBlocking {
        suspend fun brokenBy(why: BrainStop): LlmException {
            enqueueBrokenStream()
            val call = async(Dispatchers.IO) { runCatching { adapter().client.chatStream(request()).toList() } }
            server.takeRequest()
            host.kill(worker.id, why)
            return assertIs<LlmException>(call.await().exceptionOrNull())
        }
        assertTrue("stopped unexpectedly" in assertIs<LlmException.Server>(brokenBy(BrainStop.CRASHED)).message.orEmpty())
        assertEquals("${worker.title} was stopped while it was answering.", assertIs<LlmException.Network>(brokenBy(BrainStop.ASKED)).message)
    }

    @Test
    fun `a request that is more than the model can keep in mind is not worth sending again`() = runBlocking {
        // The real engine's answer to a request over its window (recorded on the build machine).
        enqueue(
            """{"error":{"code":400,"message":"request (21623 tokens) exceeds the available context size (16384 tokens), try increasing it","type":"exceed_context_size_error","n_prompt_tokens":21623,"n_ctx":16384}}""",
            code = 400,
        )
        val failure = assertFailsWith<LlmException.ContextTooLong> { adapter().client.chatStream(request()).toList() }
        assertFalse(failure.retryable)
        assertEquals("This is more than ${worker.title} can keep in mind at once. Start a new chat, or ask for less at a time.", failure.message)
        assertEquals(emptyList(), host.openLeases)
    }

    @Test
    fun `the engine's refusal of JSON mode with tools is never provoked, and any other refusal names the model`() = runBlocking {
        enqueue("""{"error":{"code":400,"message":"Cannot use response_format or json_schema with tools.","type":"invalid_request_error"}}""", code = 400)
        val failure = assertFailsWith<LlmException.InvalidRequest> { adapter().client.chatStream(request()).toList() }
        assertTrue(worker.title in failure.message.orEmpty(), "the owner knows the model's name, not the provider's")
    }

    @Test
    fun `a caller that is cancelled in the middle of an answer gives the engine back`() = runBlocking {
        server.enqueue(
            MockResponse.Builder().addHeader("Content-Type", "text/event-stream")
                .body("data: " + delta(""""content":"Slow""" + "\"") + "\n\n").bodyDelay(30, TimeUnit.SECONDS).build(),
        )
        val call = launch(Dispatchers.IO) { adapter().client.chatStream(request()).toList() }
        server.takeRequest()
        assertEquals(1, host.openLeases.size, "the engine is held while the answer is being written")
        call.cancelAndJoin()
        assertTrue(call.isCancelled)
        assertEquals(emptyList(), host.openLeases)
    }

    @Test
    fun `a caller that is cancelled while it waits for the engine never holds it`() = runTest {
        host.holdLoading = kotlinx.coroutines.CompletableDeferred()
        val call = launch { adapter().client.chat(request()) }
        testScheduler.runCurrent()
        call.cancelAndJoin()
        assertEquals(emptyList(), host.openLeases)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `waiting for the engine does not count against a time limit`() = runBlocking {
        enqueue("""{"model":"engine","choices":[{"index":0,"message":{"role":"assistant","content":"Done."},"finish_reason":"stop"}]}""")
        // Loading the model takes longer than the whole limit of the work (real time: the engine's channel is a real socket).
        host.loadMillis = 2_500
        val client = adapter().client
        val response = withPausableTimeout(1_500) { client.chat(request()) }
        assertNotNull(response, "the wait for the engine was not counted")
        assertEquals("Done.", response.message.text)
    }

    @Test
    fun `the answer itself does count against a time limit`() = runBlocking {
        server.enqueue(
            MockResponse.Builder().addHeader("Content-Type", "application/json")
                .body("""{"model":"engine","choices":[{"index":0,"message":{"role":"assistant","content":"Late."},"finish_reason":"stop"}]}""").headersDelay(20, TimeUnit.SECONDS).build(),
        )
        val client = adapter().client
        assertNull(withPausableTimeout(600) { client.chat(request()) })
        assertEquals(emptyList(), host.openLeases, "a call the limit ended gives the engine back too")
    }

    // --- two engines ---

    @Test
    fun `two engines under the same address are never confused`() = runBlocking {
        val second = MockWebServer().apply { start() }
        try {
            val sockets = FileLikeSockets(mapOf("/fake/brain/${worker.id.value}.sock" to server.port, "/fake/brain/${checker.id.value}.sock" to second.port))
            host.endpoint = { BrainEndpoint.UnixSocket("/fake/brain/${it.modelId.value}.sock") }
            val client = OnDeviceAdapterFactory(host, store, sockets).create(ProviderConnection(OnPhoneModels.provider(now = 1), apiKey = null)).client
            fun answer(text: String) = MockResponse.Builder().addHeader("Content-Type", "application/json")
                .body("""{"model":"engine","choices":[{"index":0,"message":{"role":"assistant","content":"$text"},"finish_reason":"stop"}]}""").build()
            repeat(2) {
                server.enqueue(answer("from the worker"))
                second.enqueue(answer("from the checker"))
            }
            assertEquals("from the worker", client.chat(request(worker.id.value)).message.text)
            assertEquals("from the checker", client.chat(request(checker.id.value)).message.text)
            assertEquals("from the checker", client.chat(request(checker.id.value)).message.text)
            assertEquals("from the worker", client.chat(request(worker.id.value)).message.text)
            assertNull(server.takeRequest().headers["Authorization"], "a socket file needs no key")
            assertEquals(checker.settings.answerCap, kotlinx.serialization.json.Json.parseToJsonElement(second.takeRequest().body!!.utf8()).let { (it as JsonObject)["max_tokens"]?.jsonPrimitive?.int })
        } finally {
            second.close()
        }
    }

    @Test
    fun `a build that cannot open the channel says so and gives the engine back`() = runBlocking {
        host.endpoint = { BrainEndpoint.UnixSocket("/fake/brain/x.sock") }
        val client = OnDeviceAdapterFactory(host, store, BrainSockets.LoopbackOnly).create(ProviderConnection(OnPhoneModels.provider(now = 1), apiKey = null)).client
        val failure = assertFailsWith<LlmException.Unsupported> { client.chat(request()) }
        assertEquals("${worker.title} cannot be reached in this build.", failure.message)
        assertEquals(emptyList(), host.openLeases)
    }

    // --- health and the model list ---

    @Test
    fun `health is a model file on the phone and an engine that can start, and it loads nothing`() = runBlocking {
        val adapter = adapter()
        assertEquals(ConnectionStatus.ONLINE, adapter.checkHealth().status)

        val empty = OnDeviceAdapterFactory(host, FakeLocalModelStore(), BrainSockets.LoopbackOnly).create(ProviderConnection(OnPhoneModels.provider(now = 1), apiKey = null))
        empty.checkHealth().let {
            assertEquals(ConnectionStatus.ERROR, it.status)
            assertEquals(OnDeviceAdapter.NO_MODEL_FILE, it.message)
        }

        host.ready = BrainReadiness.Unavailable(LocalBrainTexts.UNAVAILABLE)
        adapter.checkHealth().let {
            assertEquals(ConnectionStatus.ERROR, it.status)
            assertEquals(LocalBrainTexts.UNAVAILABLE, it.message)
        }
        assertEquals(LocalBrainTexts.UNAVAILABLE, assertFailsWith<LlmException.Unsupported> { adapter.listModels() }.message)
        assertEquals(emptyList(), host.acquired.toList(), "a health check never loads a model")
        assertEquals(emptyList(), host.probes.toList())
    }

    @Test
    fun `the model list is the installed files with stated capabilities`() = runBlocking {
        val listed = adapter().listModels()
        assertEquals(listOf(worker.id.value, checker.id.value), listed.map { it.name })
        val capabilities = assertNotNull(listed.first().capabilities)
        assertTrue(capabilities.toolCalling)
        assertTrue(capabilities.jsonOutput, "true because JSON mode is only ever sent without tools")
        assertEquals(worker.settings.toldWindow, capabilities.contextWindow)
        assertEquals(13_107, capabilities.contextWindow, "16,384 less the worker's 20 percent")
        assertEquals(worker.settings.answerCap, capabilities.maxOutputTokens)
        assertEquals(worker.sizeBytes, listed.first().sizeBytes)
    }
}
