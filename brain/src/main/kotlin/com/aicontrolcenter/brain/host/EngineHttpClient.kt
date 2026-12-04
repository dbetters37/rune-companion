package com.aicontrolcenter.brain.host

import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainSockets
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.UnknownServiceException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The host's own few requests to an engine: its health check while it loads, and the two chat
 * requests of "Test this model". Model calls of agents do not come through here; the provider sends
 * those with its own client over the same channel ([BrainSockets]).
 *
 * Never through a proxy: an engine is on this phone, and a proxy set on the phone must not see or
 * redirect a request to it.
 */
internal class EngineHttpClient(private val sockets: BrainSockets) : EngineClient {
    private val base: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .retryOnConnectionFailure(false)
        .connectTimeout(CONNECT_SECONDS, TimeUnit.SECONDS)
        .build()

    /** One client per endpoint, so its connection is kept between the checks of one start. */
    private val clients = object : LinkedHashMap<BrainEndpoint, OkHttpClient>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<BrainEndpoint, OkHttpClient>?): Boolean {
            val drop = size > MAX_CLIENTS
            if (drop) eldest?.value?.connectionPool?.evictAll()
            return drop
        }
    }

    private fun clientFor(endpoint: BrainEndpoint): OkHttpClient = synchronized(clients) {
        clients.getOrPut(endpoint) { base.newBuilder().socketFactory(sockets.socketFactory(endpoint)).build() }
    }

    /** The last problem of a health check per endpoint (a few at most: one per engine start). */
    private val problems = java.util.concurrent.ConcurrentHashMap<BrainEndpoint, String>()

    override fun problem(endpoint: BrainEndpoint): String? = problems[endpoint]

    override suspend fun health(endpoint: BrainEndpoint): EngineHealth {
        val client = try {
            clientFor(endpoint).newBuilder().readTimeout(HEALTH_SECONDS, TimeUnit.SECONDS).callTimeout(HEALTH_SECONDS, TimeUnit.SECONDS).build()
        } catch (e: IllegalArgumentException) {
            problems[endpoint] = "the channel cannot be opened from here"
            return EngineHealth.UNREACHABLE
        }
        val request = Request.Builder().url(root(endpoint) + "/health").get().build()
        val health = try {
            client.newCall(request).await { response ->
                when (response.code) {
                    OK -> EngineHealth.READY
                    LOADING -> EngineHealth.LOADING
                    else -> EngineHealth.UNREACHABLE.also { problems[endpoint] = "the health check answered HTTP ${response.code}" }
                }
            }
        } catch (e: IOException) {
            problems[endpoint] = "${e.javaClass.simpleName}: ${e.message?.take(MAX_ERROR)}"
            healthOf(e)
        }
        if (health == EngineHealth.READY) problems.remove(endpoint)
        return health
    }

    override suspend fun chat(endpoint: BrainEndpoint, bodyJson: String, timeoutMillis: Long): EngineReply {
        val client = try {
            clientFor(endpoint).newBuilder()
                .readTimeout(timeoutMillis, TimeUnit.MILLISECONDS).callTimeout(timeoutMillis, TimeUnit.MILLISECONDS).build()
        } catch (e: IllegalArgumentException) {
            throw IOException("the engine's channel cannot be opened from here", e)
        }
        val request = Request.Builder().url(endpoint.baseUrl + "/chat/completions")
            .post(bodyJson.toRequestBody(JSON_TYPE))
            .apply { endpoint.apiKey?.let { header("Authorization", "Bearer $it") } }
            .build()
        return client.newCall(request).await { response -> parseReply(response.code, response.body.string()) }
    }

    companion object {
        private const val OK = 200
        private const val LOADING = 503
        private const val CONNECT_SECONDS = 5L
        private const val HEALTH_SECONDS = 4L
        private const val MAX_CLIENTS = 4
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        private val JSON = Json { ignoreUnknownKeys = true }

        /**
         * What a failed health check means. A connection that was refused or a socket file that is not there (yet) is
         * "unreachable"; a time limit is "no reply" (it was reached); this app's own refusal of plain http is final.
         */
        fun healthOf(error: IOException): EngineHealth = when (error) {
            is UnknownServiceException -> EngineHealth.REFUSED_HERE
            is InterruptedIOException -> EngineHealth.NO_REPLY
            else -> EngineHealth.UNREACHABLE
        }

        /** The address beside the API root: the engine's health page is not under "/v1". */
        fun root(endpoint: BrainEndpoint): String = endpoint.baseUrl.removeSuffix("/v1")

        /** Reads a chat completion (or the engine's error) out of [body]. Never throws: what cannot be read is left out. */
        fun parseReply(status: Int, body: String): EngineReply {
            val root = try {
                JSON.parseToJsonElement(body) as? JsonObject
            } catch (e: RuntimeException) {
                null
            } ?: return EngineReply(status = status, error = body.take(MAX_ERROR).ifBlank { null })
            if (status != OK) {
                val message = (root["error"] as? JsonObject)?.let { text(it["message"]) } ?: text(root["error"])
                return EngineReply(status = status, error = message?.take(MAX_ERROR))
            }
            val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
            val message = choice?.get("message") as? JsonObject
            val calls = (message?.get("tool_calls") as? JsonArray).orEmpty().mapNotNull { call ->
                val function = (call as? JsonObject)?.get("function") as? JsonObject ?: return@mapNotNull null
                val name = text(function["name"]) ?: return@mapNotNull null
                // Arguments come as JSON text; an engine that sends an object instead is taken at its word.
                val arguments = function["arguments"]?.let { if (it is JsonPrimitive && it.isString) it.content else it.toString() } ?: "{}"
                name to arguments
            }
            val timings = root["timings"] as? JsonObject
            return EngineReply(
                status = status,
                text = text(message?.get("content")).orEmpty(),
                toolCalls = calls,
                promptTokens = number(timings?.get("prompt_n"))?.toInt(),
                promptMillis = number(timings?.get("prompt_ms")),
                writtenTokens = number(timings?.get("predicted_n"))?.toInt(),
                writtenMillis = number(timings?.get("predicted_ms")),
                finishReason = text(choice?.get("finish_reason")),
            )
        }

        private fun text(element: JsonElement?): String? = (element as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content

        private fun number(element: JsonElement?): Double? = (element as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.toDoubleOrNull()

        private const val MAX_ERROR = 300
    }
}

/**
 * Runs the call and suspends until [read] has taken what it needs from the answer; cancelling the caller cancels the
 * call. [read] runs on the HTTP client's own thread, never on the caller's.
 */
private suspend fun <T> Call.await(read: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            val result = try {
                response.use(read)
            } catch (e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
                return
            }
            if (continuation.isActive) continuation.resume(result)
        }
    })
}
