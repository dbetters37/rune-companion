package com.aicontrolcenter.app.localbrain

import com.aicontrolcenter.app.di.AppGraph
import com.aicontrolcenter.app.testing.TestApp
import com.aicontrolcenter.core.agents.AgentKind
import com.aicontrolcenter.core.agents.AgentProfile
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainSockets
import com.aicontrolcenter.core.localbrain.InstalledLocalModel
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.LocalModelOrigin
import com.aicontrolcenter.core.localbrain.LocalModelSettings
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.core.localbrain.ReadOnlyLocalModels
import com.aicontrolcenter.core.operator.OperatorCapabilities
import com.aicontrolcenter.core.settings.FrameworkSettings
import com.aicontrolcenter.framework.llm.SimulatorProviderFactory
import com.aicontrolcenter.framework.orchestration.OrchestrationProtocol
import com.aicontrolcenter.providers.ondevice.OnDeviceAdapterFactory
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The app's real composition root with the REAL provider of the on-phone models in it, for tests
 * of the whole stack: the seeded starter team, the real tools, runner, chat and orchestrator, and
 * [OnDeviceAdapterFactory] talking HTTP to an engine on a loopback port. Only the engine HOST is
 * the fake (it "starts" every model at once and hands out leases that point at [enginePort]); the
 * engine itself is whatever listens there: a scripted server ([ScriptedEngine]) or a real one that
 * a test's driver started.
 *
 * It is built over [TestApp]'s in-memory ports with a second [AppGraph] of its own, because the
 * shared test app registers only fake adapters; [TestApp.graph] is never started here.
 *
 * @param worker the model every agent but the Reviewer gets; [checker] is the Reviewer's.
 * @param realClock the fake clock follows the machine's, so time limits mean what they mean on a phone.
 */
class OnPhoneBench(
    scope: CoroutineScope,
    private val enginePort: Int,
    val worker: InstalledLocalModel = model("bench-worker", "Bench worker", LocalModelSettings(contextWindow = 16_384, answerCap = 2_048, windowMarginPercent = 20)),
    val checker: InstalledLocalModel = model("bench-checker", "Bench checker", LocalModelSettings(contextWindow = 8_192, answerCap = 2_048, windowMarginPercent = 10)),
    settings: FrameworkSettings = FrameworkSettings(),
    private val realClock: Boolean = false,
) {
    val app = TestApp(scope, settings)

    val graph = AppGraph(
        app.ports, scope,
        adapterFactories = listOf(OnDeviceAdapterFactory(app.localBrain, ReadOnlyLocalModels(app.localModels), BrainSockets.LoopbackOnly), SimulatorProviderFactory(chunkDelayMs = 0)),
        backgroundContext = EmptyCoroutineContext,
        notifications = app.notifications,
    )

    lateinit var operator: AgentProfile
        private set

    /** Starts the app, puts the two model files "on the phone", registers them and gives them to the team. */
    suspend fun start() {
        app.clock.autoAdvanceMs = if (realClock) 0 else 20
        if (realClock) app.clock.current = System.currentTimeMillis()
        app.localBrain.endpoint = { BrainEndpoint.Loopback(enginePort, ENGINE_KEY) }
        graph.start().join()
        graph.awaitStartup()
        app.settings.update { it.copy(operatorEnabled = true) }
        app.localModels.install(worker)
        app.localModels.install(checker)
        // What the on-phone team does when files are installed and the owner taps "Use my on-phone team".
        val now = app.clock.now()
        app.providers.upsert(OnPhoneModels.provider(now))
        for (model in listOf(worker, checker)) app.models.upsert(OnPhoneModels.descriptor(model, now))
        for (agent in app.agents.getAll()) {
            graph.agentManager.assignModel(agent.id, OnPhoneModels.modelId(if (agent.kind == AgentKind.REVIEWER) checker.id else worker.id))
        }
        operator = app.agents.getAll().first { it.kind == AgentKind.OPERATOR }
        // As an owner who uses the Operator has it: writing in the workspace is allowed.
        graph.ownerGrants.grant(operator.id, OperatorCapabilities.WORKSPACE_WRITE)
    }

    companion object {
        /** The key a loopback engine is asked with; a scripted engine checks nothing, a real one started without a key ignores it. */
        const val ENGINE_KEY = "bench-engine-key"

        fun model(id: String, title: String, settings: LocalModelSettings, path: String = "/bench/$id.gguf"): InstalledLocalModel = InstalledLocalModel(
            id = LocalModelId(id), title = title, fileName = path.substringAfterLast('/'), path = path, sizeBytes = 1, origin = LocalModelOrigin.CATALOGUE, settings = settings,
        )
    }
}

/** One request a [ScriptedEngine] received. */
class EngineRequest(val index: Int, val raw: String, val body: JsonObject) {
    private val messages: List<JsonObject> = (body["messages"] as? JsonArray).orEmpty().map { it as JsonObject }
    private fun text(element: Any?): String = (element as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    val model: String = text(body["model"])
    val system: String = messages.firstOrNull { text(it["role"]) == "system" }?.let { text(it["content"]) }.orEmpty()
    val userTexts: List<String> = messages.filter { text(it["role"]) == "user" }.map { text(it["content"]) }

    /** The agent that sent it, read from its system prompt. */
    val agent: String = Regex("^You are (.+?), an? ").find(system)?.groupValues?.get(1) ?: "?"

    /** The newest brief's protocol marker ([OrchestrationProtocol]), or null for a chat turn. */
    val marker: String? = userTexts.lastOrNull()?.let(OrchestrationProtocol::markerIn)

    /** Tool results in the conversation so far. */
    val toolResults: Int = messages.count { text(it["role"]) == "tool" }
    val toolNames: List<String> = (body["tools"] as? JsonArray).orEmpty().map { text(((it as JsonObject)["function"] as JsonObject)["name"]) }

    /** The last tool result's text, or empty. */
    val lastToolResult: String = messages.lastOrNull { text(it["role"]) == "tool" }?.let { text(it["content"]) }.orEmpty()

    /** What kind of call it is, for a file name: "plan", "task", "review", "arbitrate", "synthesis", "ask" or "chat". */
    val kind: String = marker?.removePrefix("[aicc-protocol ")?.substringBefore('/') ?: "chat"
}

/** What a [ScriptedEngine] answers: text, tool calls (name to arguments) or both. */
class EngineReply(val text: String = "", val calls: List<Pair<String, JsonObject>> = emptyList(), val finish: String? = null, val reasoning: String = "")

/**
 * A stand-in for a model's engine on a loopback port: it speaks the engine's protocol (OpenAI Chat
 * Completions, streamed as server-sent events), records every request body exactly as it arrived,
 * and answers what [script] says. JDK only.
 */
class ScriptedEngine(private val script: (EngineRequest) -> EngineReply) {
    val seen = CopyOnWriteArrayList<EngineRequest>()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    private val threads = Executors.newCachedThreadPool { Thread(it, "scripted-engine").apply { isDaemon = true } }
    val port: Int get() = server.address.port

    init {
        server.executor = threads
        server.createContext("/v1/chat/completions") { exchange ->
            val raw = exchange.requestBody.readBytes().decodeToString()
            val request = EngineRequest(seen.size, raw, Json.parseToJsonElement(raw) as JsonObject)
            seen += request
            val reply = try {
                script(request)
            } catch (e: Exception) {
                EngineReply("The script failed: ${e.message}")
            }
            val events = ArrayList<String>()
            fun chunk(delta: JsonObject, finish: String? = null) = buildJsonObject {
                put("model", request.model)
                putJsonArray("choices") {
                    add(buildJsonObject {
                        put("index", 0)
                        put("delta", delta)
                        put("finish_reason", finish)
                    })
                }
            }.toString()
            if (reply.reasoning.isNotEmpty()) events += chunk(buildJsonObject { put("reasoning_content", reply.reasoning) })
            if (reply.text.isNotEmpty()) events += chunk(buildJsonObject { put("content", reply.text) })
            reply.calls.forEachIndexed { index, (name, arguments) ->
                events += chunk(buildJsonObject {
                    putJsonArray("tool_calls") {
                        add(buildJsonObject {
                            put("index", index)
                            put("id", "call_${request.index}_$index")
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", name)
                                put("arguments", arguments.toString())
                            }
                        })
                    }
                })
            }
            events += chunk(JsonObject(emptyMap()), reply.finish ?: if (reply.calls.isEmpty()) "stop" else "tool_calls")
            events += """{"choices":[],"usage":{"prompt_tokens":${raw.length / 4},"completion_tokens":${reply.text.length / 4 + 1}}}"""
            events += "[DONE]"
            val bytes = events.joinToString("") { "data: $it\n\n" }.encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    fun stop() {
        server.stop(0)
        threads.shutdownNow()
    }
}
