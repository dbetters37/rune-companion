package com.aicontrolcenter.providers.ondevice

import com.aicontrolcenter.core.llm.ChatRequest
import com.aicontrolcenter.core.llm.ChatResponse
import com.aicontrolcenter.core.llm.LlmClient
import com.aicontrolcenter.core.llm.LlmException
import com.aicontrolcenter.core.llm.ProviderAdapter
import com.aicontrolcenter.core.llm.ProviderAdapterFactory
import com.aicontrolcenter.core.llm.ProviderConnection
import com.aicontrolcenter.core.llm.ProviderHealth
import com.aicontrolcenter.core.llm.RemoteModel
import com.aicontrolcenter.core.localbrain.BrainSockets
import com.aicontrolcenter.core.localbrain.InstalledLocalModels
import com.aicontrolcenter.core.localbrain.LocalBrainHost
import com.aicontrolcenter.core.localbrain.LocalBrainTexts
import com.aicontrolcenter.core.registry.ConnectionStatus
import com.aicontrolcenter.core.registry.ProviderKind

/**
 * The provider of the models that run on this phone ([ProviderKind.ON_DEVICE]): a model call names
 * the model by its on-phone id (the registry's wire name, `OnPhoneModels.descriptor`), the adapter
 * finds its file and settings in [models], takes the running engine from [host] for the length of
 * the call, and talks to it over the channel [sockets] opens.
 *
 * Not built yet: every call fails saying that on-phone models are not available in this build, the
 * health check says the same, and nothing is started. The three parameters are what the app's
 * wiring passes; keep them.
 *
 * @param host lends the running engine of a model for one call.
 * @param models the installed model files, read only: the file's path and how it is run.
 * @param sockets opens the channel to an engine; injected because this module has no Android classes.
 */
class OnDeviceAdapterFactory(
    private val host: LocalBrainHost,
    private val models: InstalledLocalModels,
    private val sockets: BrainSockets,
) : ProviderAdapterFactory {
    override val kind: ProviderKind = ProviderKind.ON_DEVICE

    override fun create(connection: ProviderConnection): ProviderAdapter = OnDeviceAdapter(connection, host, models, sockets)
}

/** See [OnDeviceAdapterFactory]. */
@Suppress("unused")
internal class OnDeviceAdapter(
    private val connection: ProviderConnection,
    private val host: LocalBrainHost,
    private val models: InstalledLocalModels,
    private val sockets: BrainSockets,
) : ProviderAdapter {
    override val client: LlmClient = object : LlmClient {
        override suspend fun chat(request: ChatRequest): ChatResponse = throw LlmException.Unsupported(LocalBrainTexts.UNAVAILABLE)
    }

    override suspend fun checkHealth(): ProviderHealth = ProviderHealth(ConnectionStatus.ERROR, LocalBrainTexts.UNAVAILABLE)

    override suspend fun listModels(): List<RemoteModel> = throw LlmException.Unsupported(LocalBrainTexts.UNAVAILABLE)

    override fun toString(): String = "OnDeviceAdapter(${connection.provider.name})"
}
