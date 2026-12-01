package com.aicontrolcenter.providers.ondevice

import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRequest
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.llm.ToolDefinition
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainSockets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/**
 * Stands in for the phone's socket files on the JVM: every socket made for a
 * [BrainEndpoint.UnixSocket] connects to the loopback port [ports] names for its path, whatever
 * address it is asked to connect to. That is how the real factory behaves (the address in the URL
 * is never dialled), so a test with two "socket files" shows that two engines under one address are
 * never confused.
 */
class FileLikeSockets(private val ports: Map<String, Int>) : BrainSockets {
    override fun socketFactory(endpoint: BrainEndpoint): SocketFactory = when (endpoint) {
        is BrainEndpoint.Loopback -> SocketFactory.getDefault()
        is BrainEndpoint.UnixSocket -> {
            val port = ports[endpoint.path] ?: throw IllegalArgumentException("No socket file at ${endpoint.path}")
            object : SocketFactory() {
                override fun createSocket(): Socket = object : Socket() {
                    override fun connect(endpoint: SocketAddress?, timeout: Int) =
                        super.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), timeout)
                }

                override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()

                override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()

                override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()

                override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()
            }
        }
    }
}

/** Reads a request body recorded from the app's OpenAI-compatible adapter back into the [ChatRequest] that made it. */
object RecordedBodies {
    fun text(name: String): String =
        checkNotNull(RecordedBodies::class.java.getResourceAsStream("/onphone/recorded/$name")) { "no recorded body $name" }.use { it.readBytes().decodeToString() }

    fun body(name: String): JsonObject = Json.parseToJsonElement(text(name)).jsonObject

    fun request(body: JsonObject, model: String): ChatRequest {
        val messages = body.getValue("messages").jsonArray.map { it.jsonObject }.map { message ->
            val content = (message["content"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content.orEmpty()
            when (val role = message.getValue("role").jsonPrimitive.content) {
                "system" -> ChatMessage.system(content)
                "user" -> ChatMessage.user(content)
                "assistant" -> ChatMessage.assistant(
                    content,
                    message["tool_calls"]?.jsonArray.orEmpty().map { it.jsonObject }.map { call ->
                        val function = call.getValue("function").jsonObject
                        ToolCallRequest(
                            call.getValue("id").jsonPrimitive.content, function.getValue("name").jsonPrimitive.content,
                            Json.parseToJsonElement(function.getValue("arguments").jsonPrimitive.content).jsonObject,
                        )
                    },
                )
                "tool" -> ChatMessage(ChatRole.TOOL, toolResult = com.aicontrolcenter.core.llm.ToolResultContent(message.getValue("tool_call_id").jsonPrimitive.content, "", content))
                else -> error("unknown role $role")
            }
        }
        val tools = body["tools"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("function").jsonObject }.map {
            ToolDefinition(it.getValue("name").jsonPrimitive.content, it.getValue("description").jsonPrimitive.content, it.getValue("parameters").jsonObject)
        }
        return ChatRequest(
            model = model, messages = messages, tools = tools,
            temperature = body["temperature"]?.jsonPrimitive?.double, maxOutputTokens = body["max_tokens"]?.jsonPrimitive?.int,
            jsonOutput = body["response_format"] != null,
        )
    }
}
