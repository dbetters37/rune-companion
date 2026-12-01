package com.aicontrolcenter.providers.ondevice

import com.aicontrolcenter.core.llm.ProviderConnection
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainSockets
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.providers.MockServerTest
import com.aicontrolcenter.testkit.FakeLocalBrainHost
import com.aicontrolcenter.testkit.FakeLocalModelStore
import com.aicontrolcenter.testkit.LocalBrainSamples
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The request the on-phone provider sends, against request bodies RECORDED from the app (the
 * starter team's real system prompts, briefs and tool definitions, as its OpenAI-compatible adapter
 * sent them; `src/test/resources/onphone/recorded`). The two on-phone models were measured with
 * exactly those bodies, so the provider must send the same conversation and the same tools, byte
 * for byte, and differ only in what [OnPhoneRequests] adds.
 */
class OnDeviceRecordedBodiesTest : MockServerTest() {
    private val host = FakeLocalBrainHost()
    private val worker = LocalBrainSamples.worker
    private val store = FakeLocalModelStore(installed = listOf(worker))

    private fun sent(name: String): Pair<JsonObject, JsonObject> = runBlocking {
        host.endpoint = { BrainEndpoint.Loopback(server.port, "k") }
        val client = OnDeviceAdapterFactory(host, store, BrainSockets.LoopbackOnly).create(ProviderConnection(OnPhoneModels.provider(now = 1), apiKey = null)).client
        val recorded = RecordedBodies.body(name)
        enqueueSse("""{"choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}""", "[DONE]")
        client.chatStream(RecordedBodies.request(recorded, worker.id.value)).toList()
        recorded to takeBody()
    }

    /** What both bodies must agree on: everything but the model's name and the settings the on-phone provider owns. */
    private fun common(body: JsonObject) = JsonObject(body - setOf("model", "max_tokens", "reasoning_budget_tokens", "response_format"))

    @Test
    fun `a tool turn carries the recorded conversation and tools unchanged, plus a cap and a small thinking budget`() {
        for (name in listOf("chat-operator.json", "worker-task-operator-followup-2-after-workspace_write.json")) {
            val (recorded, sent) = sent(name)
            assertEquals(common(recorded), common(sent), name)
            assertEquals(recorded["messages"].toString(), sent["messages"].toString(), "$name: the conversation is the same text in the same order")
            assertEquals(recorded["tools"].toString(), sent["tools"].toString(), "$name: the tool definitions are the same text in the same order")
            assertEquals(JsonPrimitive(worker.id.value), sent["model"])
            assertEquals(worker.settings.answerCap, sent["max_tokens"]?.jsonPrimitive?.int)
            assertEquals(OnPhoneRequests.TOOL_TURN, sent["reasoning_budget_tokens"]?.jsonPrimitive?.int)
            assertNull(sent["response_format"])
        }
    }

    @Test
    fun `the plan and review bodies as the app used to send them, with tools, lose JSON mode instead of being refused`() {
        for (name in listOf("director-plan.json", "review.json")) {
            val (recorded, sent) = sent(name)
            assertTrue((recorded["tools"] as? kotlinx.serialization.json.JsonArray)?.isNotEmpty() == true, "$name was recorded with tools")
            assertEquals(common(recorded), common(sent), name)
            assertNull(sent["response_format"], "$name: the engine answers HTTP 400 to JSON mode together with tools")
            assertEquals(OnPhoneRequests.TOOL_TURN, sent["reasoning_budget_tokens"]?.jsonPrimitive?.int)
        }
    }

    @Test
    fun `the same plan without its tools, as the app sends it to an on-phone model now, is asked for in JSON mode`() = runBlocking {
        host.endpoint = { BrainEndpoint.Loopback(server.port, "k") }
        val client = OnDeviceAdapterFactory(host, store, BrainSockets.LoopbackOnly).create(ProviderConnection(OnPhoneModels.provider(now = 1), apiKey = null)).client
        val recorded = RecordedBodies.body("director-plan.json")
        enqueueSse("""{"choices":[{"index":0,"delta":{"content":"{}"},"finish_reason":"stop"}]}""", "[DONE]")
        client.chatStream(RecordedBodies.request(recorded, worker.id.value).copy(tools = emptyList(), jsonOutput = true)).toList()
        val sent = takeBody()
        assertNull(sent["tools"])
        assertEquals("""{"type":"json_object"}""", sent["response_format"].toString())
        assertEquals(OnPhoneRequests.STRUCTURED, sent["reasoning_budget_tokens"]?.jsonPrimitive?.int)
        assertEquals(recorded["messages"].toString(), sent["messages"].toString())
    }

    @Test
    fun `the final document is prose, with the middle thinking budget`() {
        val (recorded, sent) = sent("synthesis.json")
        assertEquals(recorded["messages"].toString(), sent["messages"].toString())
        // Recorded with the five tools the Director used to carry on this call: a tool turn as far as the engine goes.
        assertEquals(OnPhoneRequests.TOOL_TURN, sent["reasoning_budget_tokens"]?.jsonPrimitive?.int)
    }
}
