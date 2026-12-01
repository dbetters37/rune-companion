package com.aicontrolcenter.providers.ondevice

import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRequest
import com.aicontrolcenter.core.llm.LlmException
import com.aicontrolcenter.core.llm.ProviderConnection
import com.aicontrolcenter.core.localbrain.BrainSockets
import com.aicontrolcenter.core.localbrain.LocalBrainTexts
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.core.registry.ConnectionStatus
import com.aicontrolcenter.core.registry.ProviderKind
import com.aicontrolcenter.testkit.FakeLocalBrainHost
import com.aicontrolcenter.testkit.FakeLocalModelStore
import com.aicontrolcenter.testkit.LocalBrainSamples
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** Until the provider is built: it is registered for its kind, fails in plain words and starts no engine. */
class OnDeviceAdapterFactoryTest {
    private val host = FakeLocalBrainHost()
    private val store = FakeLocalModelStore(installed = listOf(LocalBrainSamples.worker))
    private val factory = OnDeviceAdapterFactory(host, store, BrainSockets.LoopbackOnly)
    private val adapter = factory.create(ProviderConnection(OnPhoneModels.provider(now = 1), apiKey = null))
    private val request = ChatRequest(model = LocalBrainSamples.worker.id.value, messages = listOf(ChatMessage.user("Hello")))

    @Test
    fun `the factory serves the on-device kind`() {
        assertEquals(ProviderKind.ON_DEVICE, factory.kind)
        assertEquals("OnDeviceAdapter(On this phone)", adapter.toString())
    }

    @Test
    fun `a call, a stream, the model list and the health check all say that on-phone models are not available`() = runTest {
        val said = LocalBrainTexts.UNAVAILABLE
        val call = assertFailsWith<LlmException.Unsupported> { adapter.client.chat(request) }
        assertEquals(said, call.message)
        assertFalse(call.retryable)
        assertEquals(said, assertFailsWith<LlmException.Unsupported> { adapter.client.chatStream(request).toList() }.message)
        assertEquals(said, assertFailsWith<LlmException.Unsupported> { adapter.listModels() }.message)
        val health = adapter.checkHealth()
        assertEquals(ConnectionStatus.ERROR, health.status)
        assertEquals(said, health.message)
        assertEquals(emptyList(), host.acquired.toList(), "nothing was started")
    }
}
