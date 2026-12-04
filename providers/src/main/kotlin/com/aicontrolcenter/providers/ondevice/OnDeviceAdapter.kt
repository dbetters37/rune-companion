package com.aicontrolcenter.providers.ondevice

import com.aicontrolcenter.core.llm.ChatChunk
import com.aicontrolcenter.core.llm.ChatRequest
import com.aicontrolcenter.core.llm.ChatResponse
import com.aicontrolcenter.core.llm.LlmClient
import com.aicontrolcenter.core.llm.LlmException
import com.aicontrolcenter.core.llm.ProviderAdapter
import com.aicontrolcenter.core.llm.ProviderAdapterFactory
import com.aicontrolcenter.core.llm.ProviderConnection
import com.aicontrolcenter.core.llm.ProviderHealth
import com.aicontrolcenter.core.llm.RemoteModel
import com.aicontrolcenter.core.localbrain.BrainLease
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainSockets
import com.aicontrolcenter.core.localbrain.BrainStartException
import com.aicontrolcenter.core.localbrain.BrainStartFailure
import com.aicontrolcenter.core.localbrain.BrainStop
import com.aicontrolcenter.core.localbrain.BrainStopped
import com.aicontrolcenter.core.localbrain.InstalledLocalModel
import com.aicontrolcenter.core.localbrain.InstalledLocalModels
import com.aicontrolcenter.core.localbrain.LocalBrainHost
import com.aicontrolcenter.core.localbrain.LocalBrainTexts
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.core.registry.ConnectionStatus
import com.aicontrolcenter.core.registry.ProviderKind
import com.aicontrolcenter.core.tasks.WaitClock
import com.aicontrolcenter.providers.http.HttpTimeouts
import com.aicontrolcenter.providers.http.ParameterMemory
import com.aicontrolcenter.providers.http.ProviderHttp
import com.aicontrolcenter.providers.http.providerHttpClient
import com.aicontrolcenter.providers.openai.OpenAiChatClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * The provider of the models that run on this phone ([ProviderKind.ON_DEVICE]): a model call names
 * the model by its on-phone id (the registry's wire name, `OnPhoneModels.descriptor`), the adapter
 * finds its file and settings in [models], takes the running engine from [host] for the length of
 * the call, and talks to it over the channel [sockets] opens, with the app's own OpenAI-compatible
 * client: the engine speaks that protocol.
 *
 * Keep one factory for the life of the app: it owns the HTTP client the calls are made with and
 * the memory of which optional settings an engine refused.
 *
 * @param host lends the running engine of a model for one call.
 * @param models the installed model files, read only: the file's path and how it is run.
 * @param sockets opens the channel to an engine; injected because this module has no Android classes.
 * @param timeouts how long a call waits on the engine. The silence limit is generous on purpose: while
 *   the engine reads a long request it sends a keep-alive line every 30 seconds, so silence means it is stuck.
 */
class OnDeviceAdapterFactory(
    private val host: LocalBrainHost,
    private val models: InstalledLocalModels,
    private val sockets: BrainSockets,
    timeouts: HttpTimeouts = HttpTimeouts(),
) : ProviderAdapterFactory {
    override val kind: ProviderKind = ProviderKind.ON_DEVICE
    private val httpClient = providerHttpClient(null, timeouts)
    private val memory = ParameterMemory()

    override fun create(connection: ProviderConnection): ProviderAdapter = OnDeviceAdapter(connection, host, models, sockets, httpClient, memory)
}

/**
 * See [OnDeviceAdapterFactory].
 *
 *  - Health is "a model file is here and an engine can start": it asks the host whether engines run
 *    on this phone at all and the store what is installed. It never loads a model.
 *  - The model list is the installed files with their STATED capabilities ([OnPhoneModels.remoteModel]),
 *    never a guess from a file's name.
 *  - A call holds the engine ([BrainLease]) for exactly as long as it runs and gives it back on every
 *    path: an answer, a failure, a cancelled caller. The phone runs one generation at a time, so a
 *    lease kept too long would stall every other agent.
 *  - Waiting for the engine (its queue, loading the model) is not work: it runs inside
 *    [WaitClock.pausedWhile], so it does not count against a task's or an objective's time limit.
 *  - What the engine is asked follows [OnPhoneRequests]: an answer cap, a thinking budget by the kind
 *    of call, JSON mode only on calls that offer no tools.
 *  - Failures are the app's own classes, in plain words ([OnDeviceFailures]): a missing file is "model
 *    not found" with "Download again"; an engine the phone stopped is worth trying again and says why.
 */
internal class OnDeviceAdapter(
    private val connection: ProviderConnection,
    private val host: LocalBrainHost,
    private val models: InstalledLocalModels,
    private val sockets: BrainSockets,
    private val httpClient: OkHttpClient,
    private val memory: ParameterMemory,
) : ProviderAdapter {

    override val client: LlmClient = object : LlmClient {
        override suspend fun chat(request: ChatRequest): ChatResponse {
            val call = open(request)
            try {
                return call.client.chat(call.request)
            } catch (e: LlmException) {
                throw call.explain(e)
            } finally {
                call.close()
            }
        }

        override fun chatStream(request: ChatRequest): Flow<ChatChunk> = flow {
            val call = open(request)
            try {
                // Only what the engine's side throws is explained: a failure of whoever collects passes through as it is.
                call.client.chatStream(call.request).catch { throw if (it is LlmException) call.explain(it) else it }.collect { emit(it) }
            } finally {
                call.close()
            }
        }
    }

    override suspend fun checkHealth(): ProviderHealth {
        val started = System.nanoTime()
        fun health(status: ConnectionStatus, message: String? = null) = ProviderHealth(status, message, (System.nanoTime() - started) / 1_000_000)
        return try {
            when (val readiness = host.readiness()) {
                is BrainReadiness.Unavailable -> health(ConnectionStatus.ERROR, readiness.sentence)
                BrainReadiness.Ready -> if (models.installed().isEmpty()) health(ConnectionStatus.ERROR, NO_MODEL_FILE) else health(ConnectionStatus.ONLINE)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            health(ConnectionStatus.ERROR, "The check failed unexpectedly (${e.javaClass.simpleName}).")
        }
    }

    override suspend fun listModels(): List<RemoteModel> {
        (host.readiness() as? BrainReadiness.Unavailable)?.let { throw LlmException.Unsupported(it.sentence) }
        return models.installed().map(OnPhoneModels::remoteModel)
    }

    override fun toString(): String = "OnDeviceAdapter(${connection.provider.name})"

    /**
     * Finds the model of [request], takes its engine and builds the client for this one call.
     * @throws LlmException in the app's own words when the file is not here or the engine cannot be had.
     */
    private suspend fun open(request: ChatRequest): Call {
        if (request.model.isBlank()) throw LlmException.InvalidRequest("No model name was given for this call.")
        val model = models.find(LocalModelId(request.model)) ?: throw LlmException.ModelNotFound(LocalBrainTexts.downloadAgain(request.model))
        val lease = try {
            // Its turn in the queue and the loading of the model are waiting, not work.
            WaitClock.pausedWhile { host.acquire(model.toSpec()) }
        } catch (e: BrainStartException) {
            throw OnDeviceFailures.ofStart(e, model)
        }
        try {
            // A client of its own for the call, with no connection kept afterwards: two engines answer under the same
            // address (a socket file is never dialled by address), so a kept connection could reach the wrong one.
            val http = httpClient.newBuilder()
                .socketFactory(sockets.socketFactory(lease.endpoint))
                .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .build()
            // The engine's address and key belong to this call only; errors name the model, which is what the owner knows.
            val engine = ProviderConnection(connection.provider.copy(name = model.title, baseUrl = lease.endpoint.baseUrl), lease.endpoint.apiKey)
            val transport = ProviderHttp(http, engine, lease.endpoint.baseUrl) { key -> "Authorization" to "Bearer $key" }
            val chat = OpenAiChatClient(transport, memory, memoryScope = "on-phone|${model.id.value}") { OnPhoneRequests.engineSettings(it, model.settings) }
            return Call(model, lease, http, chat, OnPhoneRequests.shaped(request, model.settings))
        } catch (e: Exception) {
            lease.close()
            if (e is LlmException || e is CancellationException) throw e
            // The channel could not be opened here (a socket file on a build without the engine, for example).
            throw LlmException.Unsupported("${model.title} cannot be reached in this build.")
        }
    }

    /** One model call under way: the engine it holds and the client that talks to it. */
    private class Call(
        private val model: InstalledLocalModel,
        private val lease: BrainLease,
        private val http: OkHttpClient,
        val client: LlmClient,
        val request: ChatRequest,
    ) {
        /** [failure] in plain words, with why the engine stopped when it did ([BrainLease.stopped]). */
        suspend fun explain(failure: LlmException): LlmException {
            if (!OnDeviceFailures.mayBeAStoppedEngine(failure)) return OnDeviceFailures.plain(failure, model, stopped = null)
            // The host learns why an engine ended just after its connection drops: give it a moment, also when the caller is going away.
            val stopped = lease.stopped.value ?: withContext(NonCancellable) {
                withTimeoutOrNull(STOP_REASON_WAIT_MS) { lease.stopped.filterNotNull().first() }
            }
            return OnDeviceFailures.plain(failure, model, stopped)
        }

        /** Gives the engine back and drops the connection to it. Never throws. */
        fun close() {
            lease.close()
            try {
                http.connectionPool.evictAll()
            } catch (e: Exception) {
                // Nothing depends on it: an idle connection closes by itself within a second.
            }
        }
    }

    internal companion object {
        /** What the health check says while no model file is on the phone. */
        const val NO_MODEL_FILE = "No model file is on this phone yet. Open Models › ${LocalBrainTexts.TITLE} and download one."

        /** How long a broken call waits to learn why its engine stopped. */
        const val STOP_REASON_WAIT_MS = 1_500L
    }
}

/**
 * Turns what can go wrong with an engine into the app's failure classes, each with a sentence for an
 * owner who is not technical. Retryable ([LlmException.retryable]) is what passes by itself: the
 * phone ended the engine (it is started again by the next call), memory is short right now, the
 * answer broke off.
 */
internal object OnDeviceFailures {

    /** Why [LocalBrainHost.acquire] did not hand out an engine for [model]. */
    fun ofStart(e: BrainStartException, model: InstalledLocalModel): LlmException {
        val title = model.title
        return when (e.failure) {
            BrainStartFailure.UNAVAILABLE -> LlmException.Unsupported(e.failure.sentence)
            BrainStartFailure.FILE_MISSING -> LlmException.ModelNotFound(LocalBrainTexts.downloadAgain(title), e)
            BrainStartFailure.NOT_ENOUGH_MEMORY ->
                LlmException.Overloaded("The phone does not have enough free memory to load $title right now. Closing other apps helps; the work tries again by itself.", e)
            BrainStartFailure.START_REFUSED ->
                LlmException.Server("The phone did not let $title start. If it keeps happening, restart the app, or download the model again.", STATUS_ENGINE_DOWN, e)
            BrainStartFailure.STOPPED_WHILE_LOADING ->
                LlmException.Server("$title stopped while it was loading. The app tries again; if it keeps happening, the file may be damaged or too big for this phone.", STATUS_ENGINE_DOWN, e)
            BrainStartFailure.COULD_NOT_CONNECT -> LlmException.Timeout("$title started but did not answer. The app tries again.", e)
            // Tried again, so the work waits: after the owner's Stop on the On this phone screen, until they test the model again.
            BrainStartFailure.STOPPED_BY_OWNER -> LlmException.Network(
                "$title was stopped. If you stopped it on the On this phone screen, work that needs it waits until you tap \"Test this model\" there.", e,
            )
        }
    }

    /** True for a failure that can be the sign of an engine that is gone: then the lease is asked why. */
    fun mayBeAStoppedEngine(failure: LlmException): Boolean =
        failure is LlmException.Network || failure is LlmException.Timeout || failure is LlmException.Server || failure is LlmException.MalformedResponse

    /**
     * [failure] of a call to [model]'s engine, in plain words. [stopped]: why the engine ended, when it did; such a
     * failure is always worth trying again, because the next call starts the engine again.
     */
    fun plain(failure: LlmException, model: InstalledLocalModel, stopped: BrainStopped?): LlmException {
        val title = model.title
        if (stopped != null) {
            return when (stopped.why) {
                BrainStop.LOW_MEMORY ->
                    LlmException.Server("The phone stopped $title because it was short of memory, so this answer was lost. The app loads it again and tries once more.", STATUS_ENGINE_DOWN, failure)
                BrainStop.ASKED -> LlmException.Network("$title was stopped while it was answering.", failure)
                BrainStop.CRASHED, BrainStop.CRASHED_WHILE_LOADING, BrainStop.START_REFUSED, BrainStop.COULD_NOT_CONNECT ->
                    LlmException.Server("$title stopped unexpectedly while it was answering. The app loads it again and tries once more.", STATUS_ENGINE_DOWN, failure)
            }
        }
        return when (failure) {
            is LlmException.ContextTooLong ->
                LlmException.ContextTooLong("This is more than $title can keep in mind at once. Start a new chat, or ask for less at a time.", failure)
            is LlmException.Network -> LlmException.Network("The answer of $title broke off before it was complete. The app tries again.", failure)
            is LlmException.Timeout -> LlmException.Timeout("$title did not send anything for a long time, so the app stopped waiting. It tries again.", failure)
            else -> failure
        }
    }

    /** The status a failure carries when the engine's process is gone: there is no HTTP answer to take one from. */
    const val STATUS_ENGINE_DOWN = 503
}
