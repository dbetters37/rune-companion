package com.aicontrolcenter.providers.openai

import com.aicontrolcenter.core.llm.ChatChunk
import com.aicontrolcenter.core.llm.ChatRequest
import com.aicontrolcenter.core.llm.ChatResponse
import com.aicontrolcenter.core.llm.LlmClient
import com.aicontrolcenter.core.llm.LlmException
import com.aicontrolcenter.providers.http.HttpFailure
import com.aicontrolcenter.providers.http.ParameterMemory
import com.aicontrolcenter.providers.http.ProviderHttp
import com.aicontrolcenter.providers.http.Recovery
import com.aicontrolcenter.providers.http.RefusedSetting
import com.aicontrolcenter.providers.http.sseEvents
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.json.JsonObject

/**
 * Chat Completions client: `POST {base}/chat/completions`, plain or as server-sent events.
 *
 * Optional settings are negotiated per model; see [Negotiation].
 *
 * @param memoryScope identifies the provider and its address in [memory]
 * @param engine what the server takes beyond the protocol for a request ([EngineSettings]); nothing by default
 */
internal class OpenAiChatClient(
    private val http: ProviderHttp,
    private val memory: ParameterMemory,
    private val memoryScope: String,
    private val engine: (ChatRequest) -> EngineSettings? = { null },
) : LlmClient {

    override suspend fun chat(request: ChatRequest): ChatResponse {
        val negotiation = negotiate(request, stream = false)
        val reply = http.postJson(PATH, negotiation.body(), recovery = negotiation, callHeaders = cacheHeaders(request, negotiation.origin)) as? JsonObject
            ?: throw http.errors.malformed("the reply was not a JSON object")
        val assembler = OpenAiReplyAssembler(http, negotiation.origin, request.model, keepCutCalls = engine(request)?.keepCutToolCalls == true)
        assembler.accept(reply)
        if (!assembler.sawChoice) throw http.errors.malformed("the reply contained no choices")
        return assembler.complete()
    }

    override fun chatStream(request: ChatRequest): Flow<ChatChunk> = flow {
        val negotiation = negotiate(request, stream = true)
        val assembler = OpenAiReplyAssembler(http, negotiation.origin, request.model, keepCutCalls = engine(request)?.keepCutToolCalls == true)
        var sawDone = false
        http.postLines(PATH, negotiation.body(), recovery = negotiation, callHeaders = cacheHeaders(request, negotiation.origin))
            .sseEvents()
            // Stop reading at the terminator: a server that keeps the connection open must not stall the reply.
            .takeWhile { event -> (event.data.trim() != DONE).also { if (!it) sawDone = true } }
            .collect { event ->
                if (event.data.isBlank()) return@collect
                val chunk = http.decode(event.data) as? JsonObject ?: throw http.errors.malformed("a stream event was not a JSON object")
                assembler.accept(chunk).forEach { emit(it) }
            }
        // Without a finish reason or the terminator, the connection was lost part-way.
        if (!sawDone && !assembler.finished) throw http.errors.droppedStream()
        val response = assembler.complete()
        response.message.toolCalls.forEach { emit(ChatChunk.ToolCall(it)) }
        emit(ChatChunk.Completed(response))
    }

    private fun negotiate(request: ChatRequest, stream: Boolean): Negotiation {
        if (request.model.isBlank()) throw LlmException.InvalidRequest("No model name was given for this call.")
        return Negotiation(request, stream, http.host())
    }

    /**
     * One call's view of the optional settings. It starts from what [memory] already knows the
     * model refuses and, as the transport's [Recovery], reacts to a rejection that names a
     * setting which was sent: the body is rebuilt without it, and a refusal of the setting
     * itself (as opposed to its value) is remembered for the model.
     */
    private inner class Negotiation(
        private val request: ChatRequest,
        private val stream: Boolean,
        val origin: String,
    ) : Recovery {
        private val scope = "$memoryScope|${request.model}"

        @Volatile
        private var omitted: Set<String> = memory.refused(scope)

        @Volatile
        private var sent: Set<String> = emptySet()

        fun body(): JsonObject {
            val built = OpenAiRequests.build(request, stream, omitted, origin, engine(request))
            sent = built.optional
            return built.body
        }

        override fun adjust(failure: HttpFailure): JsonObject? {
            val refusal = RefusedSetting.find(failure, sent.associateWith(OpenAiRequests::aliases)) ?: return null
            var dropped = setOf(refusal.setting)
            // An objection to the value of max_tokens would only be repeated for its replacement.
            if (refusal.setting == OpenAiRequests.MAX_TOKENS && !refusal.permanent) dropped = dropped + OpenAiRequests.MAX_COMPLETION_TOKENS
            omitted = omitted + dropped
            if (refusal.permanent) memory.remember(scope, refusal.setting)
            return body()
        }
    }

    companion object {
        private const val PATH = "chat/completions"
        private const val DONE = "[DONE]"

        /** xAI's header that sends the calls of one conversation to the same server, so its prompt cache is hit. */
        const val XAI_CONVERSATION_HEADER = "x-grok-conv-id"

        /**
         * The prompt-cache routing header for a call to xAI ([host] is the provider's, as the request goes to it): the
         * run's [ChatRequest.conversationKey], a random id that names no person, chat or task. Nothing for other providers.
         */
        fun cacheHeaders(request: ChatRequest, host: String): Map<String, String> {
            val key = request.conversationKey?.takeIf { it.isNotBlank() && it.length <= 128 && it.all { c -> c in '!'..'~' } } ?: return emptyMap()
            val name = host.lowercase().trimEnd('.')
            return if (name == "x.ai" || name.endsWith(".x.ai")) mapOf(XAI_CONVERSATION_HEADER to key) else emptyMap()
        }
    }
}
