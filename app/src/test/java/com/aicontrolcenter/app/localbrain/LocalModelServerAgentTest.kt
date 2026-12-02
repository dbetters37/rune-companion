package com.aicontrolcenter.app.localbrain

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.core.chat.ConversationEntry
import com.aicontrolcenter.core.chat.TurnResult
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.localbrain.InstalledLocalModel
import com.aicontrolcenter.core.localbrain.LocalModelSettings
import com.aicontrolcenter.core.tasks.ObjectiveOptions
import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * OPT-IN: the app's real agent stack against REAL models, through the real on-phone provider.
 *
 * The app's composition root ([OnPhoneBench]: the seeded starter team, the real tools, runner, chat
 * and orchestrator, the real provider of the on-phone models) talks to a real engine: the host
 * build of the server the phone runs, with the worker's and the checker's model files, ONE loaded
 * at a time. Nothing is scripted: what the models answer is what the app gets. Only the engine
 * host is the fake (its leases point at that server), so this runs on the build machine and says
 * nothing about a phone.
 *
 * It does nothing unless its config file exists: the file named by the environment variable
 * `AICC_LOCAL_MODEL_TEST`, or [CONFIG]. It is therefore skipped in every ordinary test run. Fields:
 *  - `server`: the server binary; the test starts and stops it. Or `baseUrl` ("http://127.0.0.1:PORT/v1") of one
 *    that already runs and serves both model names.
 *  - `worker`, `checker`: `id` (the name the server knows the model by), `file`, `window` (the engine's real window),
 *    `marginPercent`, `answerCap`.
 *  - `threads` (default 4), `steps` (any of "a", "b", "c"; default all), `out` (a folder for `result.json` and the
 *    server's log), `objective`, `stepLimitMinutes` (default 25), `objectiveWallMinutes` (default 120).
 *
 * Steps: (a) the Operator is asked to save hello.txt; (b) the Operator is asked what a file says; (c) one objective
 * through the orchestrator with the checker reviewing, by default "Write a three-item packing list and save it as
 * packing.md". The outcome of every step, with the whole transcript, goes to `<out>/result.json`. The test fails only
 * when a step could not be run at all, never because a model did badly: how the models did is the measurement.
 *
 * One command (a whole objective takes half an hour or more on a four-core machine and holds the build lock; the model
 * lock keeps two model runs from sharing the machine's memory):
 *
 *     flock /tmp/aicc-model.lock env TMPDIR=/tmp ./tools/gw --offline :app:testDebugUnitTest -PtestTimeoutMinutes=170 \
 *         --tests 'com.aicontrolcenter.app.localbrain.LocalModelServerAgentTest' --rerun
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class LocalModelServerAgentTest {

    @Test
    fun `the real agent stack with real models behind the on-phone provider`() {
        val configFile = File(System.getenv("AICC_LOCAL_MODEL_TEST")?.takeIf { it.isNotBlank() } ?: CONFIG)
        assumeTrue("no real model run is configured (${configFile.path} is missing)", configFile.exists())
        val config = Json.parseToJsonElement(configFile.readText()) as JsonObject
        val out = File(config.text("out") ?: "build/localbrain-real-models").apply { mkdirs() }
        val steps = (config["steps"] as? JsonArray)?.map { (it as JsonPrimitive).content } ?: listOf("a", "b", "c")
        val stepLimitMs = (config.int("stepLimitMinutes") ?: 25) * 60_000L
        val objectiveLimitMs = (config.int("objectiveWallMinutes") ?: 120) * 60_000L
        val worker = model(config["worker"] as JsonObject, "Worker")
        val checker = (config["checker"] as? JsonObject)?.let { model(it, "Checker") } ?: worker

        val engine = RealEngine.start(config, listOf(worker, checker).distinctBy { it.id }, out)
        val appThread = Executors.newSingleThreadExecutor { Thread(it, "lb-app").apply { isDaemon = true } }
        val dispatcher = appThread.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        Dispatchers.setMain(dispatcher)
        var ticking = true
        val results = LinkedHashMap<String, JsonObject>()
        try {
            val bench = OnPhoneBench(scope, engine.port, worker, checker, realClock = true)
            val app = bench.app
            // The fake clock follows the real one, so the app's time limits mean what they mean on a phone.
            thread(isDaemon = true, name = "lb-clock") {
                while (ticking) {
                    app.clock.current = System.currentTimeMillis()
                    Thread.sleep(100)
                }
            }
            runBlocking {
                withContext(dispatcher) {
                    bench.start()
                    // Nobody is there to answer: a question or an approval request ends quickly and is recorded.
                    app.settings.update { it.copy(ownerQuestionTimeoutMinutes = 5, approvalTimeoutMinutes = 1) }
                    val operator = bench.operator
                    val workspace = app.workspaceRoot.directory()
                    val names = app.agents.getAll().associate { it.id to it.name }

                    suspend fun chatStep(key: String, message: String, check: (TurnResult?, List<ConversationEntry>) -> Pair<Boolean, String>) {
                        val chat = bench.graph.agentChat.startConversation(operator.id)
                        val started = System.nanoTime()
                        var failure: String? = null
                        val turn = try {
                            withTimeoutOrNull(stepLimitMs) { bench.graph.agentChat.send(chat.id, message) }
                                ?: run { bench.graph.agentChat.cancel(chat.id); null }
                        } catch (e: Exception) {
                            failure = "${e.javaClass.simpleName}: ${e.message}"
                            null
                        }
                        val seconds = (System.nanoTime() - started) / 1e9
                        val entries = app.conversations.getEntries(chat.id)
                        val (passed, why) = check(turn, entries)
                        results[key] = buildJsonObject {
                            put("message", message)
                            put("passed", passed)
                            put("why", why)
                            put("seconds", seconds)
                            put("turn", describe(turn, failure, stepLimitMs))
                            if (turn is TurnResult.Completed) {
                                put("model_calls", turn.modelCalls)
                                put("tool_calls", turn.toolCalls)
                                put("input_tokens", turn.usage.inputTokens)
                                put("output_tokens", turn.usage.outputTokens)
                                put("cached_input_tokens", turn.usage.cachedInputTokens)
                            }
                            put("workspace_files", workspace.listing())
                            put("transcript", transcript(entries))
                        }
                        save(out, results)
                    }

                    if ("a" in steps) {
                        chatStep("a_save_hello", "Save a file called hello.txt in your workspace that says hello") { turn, _ ->
                            val file = File(workspace, "hello.txt")
                            when {
                                !file.exists() -> false to "hello.txt does not exist in the workspace"
                                file.readText().trim().equals("hello", ignoreCase = true) && turn is TurnResult.Completed -> true to "hello.txt holds \"${file.readText()}\""
                                file.readText().trim().equals("hello", ignoreCase = true) -> false to "hello.txt is right, but the turn did not end normally"
                                else -> false to "hello.txt exists but holds \"${file.readText().take(200)}\""
                            }
                        }
                    }
                    if ("b" in steps) {
                        File(workspace, "shopping.txt").writeText("milk\nbread\neggs\n")
                        chatStep("b_read_then_answer", "What is on my shopping list? It is in the file shopping.txt in your workspace.") { turn, entries ->
                            val answer = (turn as? TurnResult.Completed)?.text.orEmpty().lowercase()
                            val read = entries.any { entry -> entry.message.toolCalls.any { it.name == "workspace_read" } }
                            val named = listOf("milk", "bread", "eggs").filter { it in answer }
                            when {
                                turn !is TurnResult.Completed -> false to "the turn did not end normally"
                                !read -> false to "the file was never read with workspace_read (answer names ${named.size} of 3 items)"
                                named.size == 3 -> true to "read the file and named milk, bread and eggs"
                                else -> false to "read the file but the answer names only $named"
                            }
                        }
                    }
                    if ("c" in steps) {
                        val objectiveText = config.text("objective") ?: "Write a three-item packing list and save it as packing.md"
                        val started = System.nanoTime()
                        val objective = bench.graph.orchestrator.startObjective(objectiveText, ObjectiveOptions(reviewResults = true))
                        val waitedForOwner = LinkedHashSet<String>()
                        val timeline = ArrayList<String>()
                        var last = ""
                        val finished = withTimeoutOrNull(objectiveLimitMs) {
                            var now: TaskRecord?
                            while (true) {
                                now = app.tasks.get(objective.id)
                                val tree = app.tasks.getTree(objective.id)
                                tree.filter { it.status == TaskStatus.WAITING_FOR_OWNER }.forEach { waitedForOwner += "${it.kind} \"${it.title}\": ${it.statusDetail}" }
                                val line = tree.joinToString(" | ") { "${it.kind}:${names[it.assignee] ?: "-"}:${it.status}" }
                                if (line != last) {
                                    timeline += "%6.0fs %s".format((System.nanoTime() - started) / 1e9, line)
                                    last = line
                                    save(out, results + ("c_objective_running" to buildJsonObject { putJsonArray("timeline") { timeline.forEach { add(it) } } }))
                                }
                                if (now?.status?.isFinished == true) break
                                delay(500)
                            }
                            now
                        }
                        val seconds = (System.nanoTime() - started) / 1e9
                        if (finished == null) bench.graph.orchestrator.cancel(objective.id)
                        val tree = app.tasks.getTree(objective.id)
                        val packing = workspace.walkTopDown().filter { it.isFile && it.name.equals("packing.md", ignoreCase = true) }.firstOrNull()
                        val root = app.tasks.get(objective.id)
                        val items = packing?.readLines()?.count { line -> Regex("^\\s*([-*+]|\\d+[.)])\\s+\\S").containsMatchIn(line) } ?: 0
                        results["c_objective"] = buildJsonObject {
                            put("objective", objectiveText)
                            put("status", root?.status?.name)
                            put("status_detail", root?.statusDetail)
                            put("error", root?.error)
                            put("completed_without_help", root?.status == TaskStatus.COMPLETED && waitedForOwner.isEmpty())
                            put("packing_md_exists", packing != null)
                            put("packing_md_path", packing?.relativeTo(workspace)?.path)
                            put("packing_md_text", packing?.readText()?.take(4000))
                            put("packing_md_list_items", items)
                            put("minutes", seconds / 60)
                            put("model_calls", tree.sumOf { it.usage.modelCalls })
                            put("tool_calls", tree.sumOf { it.usage.toolCalls })
                            put("input_tokens", tree.sumOf { it.usage.inputTokens })
                            put("output_tokens", tree.sumOf { it.usage.outputTokens })
                            putJsonArray("waited_for_owner") { waitedForOwner.forEach { add(it) } }
                            putJsonArray("timeline") { timeline.forEach { add(it) } }
                            put("final_result", root?.result?.take(6000))
                            put("workspace_files", workspace.listing())
                            putJsonArray("tasks") {
                                for (task in tree) {
                                    add(
                                        buildJsonObject {
                                            put("kind", task.kind.name)
                                            put("title", task.title)
                                            put("assignee", names[task.assignee])
                                            put("status", task.status.name)
                                            put("status_detail", task.statusDetail)
                                            put("error", task.error)
                                            put("attempt", task.attempt)
                                            put("revision_round", task.revisionRound)
                                            put("needs_review", task.needsReview)
                                            put("model_calls", task.usage.modelCalls)
                                            put("tool_calls", task.usage.toolCalls)
                                            put("input_tokens", task.usage.inputTokens)
                                            put("output_tokens", task.usage.outputTokens)
                                            put("seconds", task.startedAt?.let { s -> task.finishedAt?.let { f -> (f - s) / 1000.0 } })
                                            put("instructions", task.instructions.take(3000))
                                            put("result", task.result?.take(3000))
                                            putJsonArray("reviews") {
                                                task.reviews.forEach { review ->
                                                    add(buildJsonObject {
                                                        put("reviewer", names[review.reviewer])
                                                        put("decision", review.decision.name)
                                                        put("summary", review.summary)
                                                        putJsonArray("issues") { review.issues.forEach { add(it) } }
                                                    })
                                                }
                                            }
                                            put("transcript", task.conversationId?.let { transcript(app.conversations.getEntries(it)) } ?: JsonArray(emptyList()))
                                        },
                                    )
                                }
                            }
                        }
                        save(out, results)
                    }
                    // What the app logged as going wrong (model errors, refusals), and how the engine host was used.
                    results["warnings_and_errors"] = buildJsonObject {
                        putJsonArray("events") {
                            app.activityLog.all.filter { it.severity.name != "INFO" }.takeLast(80).forEach {
                                add("${it.severity} ${it.type} ${it.title}: ${it.detail.take(400)}")
                            }
                        }
                        put("engine_leases_taken", app.localBrain.acquired.size)
                        put("engine_leases_still_open", app.localBrain.openLeases.size)
                    }
                    save(out, results)
                }
            }
        } finally {
            ticking = false
            Dispatchers.resetMain()
            scope.cancel()
            appThread.shutdownNow()
            engine.stop()
        }
        println("REAL MODEL RESULT " + results.filterKeys { it != "warnings_and_errors" }.map { (key, value) -> "$key: passed=${value["passed"]} status=${value["status"]}" })
    }

    private fun model(config: JsonObject, title: String): InstalledLocalModel = OnPhoneBench.model(
        id = config.text("id") ?: title.lowercase(), title = title,
        settings = LocalModelSettings(
            contextWindow = config.int("window") ?: 16_384, answerCap = config.int("answerCap") ?: 2_048, windowMarginPercent = config.int("marginPercent") ?: 20,
        ),
        path = config.text("file") ?: "/not/given.gguf",
    )

    /** The real engine: one the test starts (the host build of the phone's server, one model loaded at a time), or one that already runs. */
    private class RealEngine(val port: Int, private val process: Process?) {
        fun stop() {
            process ?: return
            process.destroy()
            if (!process.waitFor(40, TimeUnit.SECONDS)) process.destroyForcibly()
        }

        companion object {
            fun start(config: JsonObject, models: List<InstalledLocalModel>, out: File): RealEngine {
                config.text("baseUrl")?.let { return RealEngine(URI(it).port, null) }
                val server = requireNotNull(config.text("server")) { "The config names neither \"server\" (the binary) nor \"baseUrl\"." }
                val threads = config.int("threads") ?: 4
                val port = ServerSocket(0).use { it.localPort }
                // One server that knows both files and keeps ONE loaded: what the phone's host does when memory is short.
                val preset = File(out, "models.ini")
                preset.writeText(
                    buildString {
                        append("version = 1\n\n[*]\nparallel = 1\nthreads = $threads\ncache-ram = 256\nctx-checkpoints = 4\n\n")
                        for (model in models) append("[${model.id.value}]\nmodel = ${model.path}\nc = ${model.settings.contextWindow}\nn-predict = ${model.settings.answerCap}\n\n")
                    },
                )
                val process = ProcessBuilder(server, "--models-preset", preset.path, "--models-max", "1", "--host", "127.0.0.1", "--port", port.toString(), "--no-webui")
                    .redirectErrorStream(true).redirectOutput(File(out, "server.log")).start()
                val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5)
                while (true) {
                    check(process.isAlive) { "The server ended at once; see ${File(out, "server.log").path}" }
                    val ready = try {
                        (URI("http://127.0.0.1:$port/health").toURL().openConnection() as HttpURLConnection).run {
                            connectTimeout = 1_000
                            readTimeout = 2_000
                            responseCode == 200
                        }
                    } catch (e: Exception) {
                        false
                    }
                    if (ready) break
                    check(System.nanoTime() < deadline) { "The server did not become ready in five minutes." }
                    Thread.sleep(200)
                }
                return RealEngine(port, process)
            }
        }
    }

    private fun describe(turn: TurnResult?, failure: String?, limitMs: Long): String = when (turn) {
        is TurnResult.Completed -> "COMPLETED: ${turn.text.take(1500)}"
        is TurnResult.Failed -> "FAILED (retryable=${turn.retryable}): ${turn.message}"
        TurnResult.Cancelled -> "CANCELLED"
        null -> failure ?: "NO END within ${limitMs / 60_000} minutes (cancelled by the test)"
    }

    private fun transcript(entries: List<ConversationEntry>): JsonArray = buildJsonArray {
        for (entry in entries) {
            val message = entry.message
            add(
                buildJsonObject {
                    put("role", message.role.name)
                    if (message.role == ChatRole.SYSTEM) put("text_chars", message.text.length) else put("text", message.text.take(4000))
                    message.reasoning?.let {
                        put("reasoning_chars", it.length)
                        put("reasoning_start", it.take(300))
                    }
                    if (message.toolCalls.isNotEmpty()) {
                        putJsonArray("tool_calls") {
                            message.toolCalls.forEach { call ->
                                add(buildJsonObject {
                                    put("name", call.name)
                                    put("arguments", call.arguments.toString().take(1500))
                                    call.argumentsError?.let { put("arguments_error", it) }
                                })
                            }
                        }
                    }
                    message.toolResult?.let { result ->
                        putJsonObject("tool_result") {
                            put("tool", result.toolName)
                            put("is_error", result.isError)
                            result.refusal?.let { put("refusal", it) }
                            put("content", result.content.take(1200))
                        }
                    }
                    entry.usage?.let {
                        put("input_tokens", it.inputTokens)
                        put("output_tokens", it.outputTokens)
                        put("cached_input_tokens", it.cachedInputTokens)
                    }
                    entry.error?.let { put("error", it) }
                },
            )
        }
    }

    private fun File.listing(): JsonArray = buildJsonArray {
        walkTopDown().filter { it.isFile }.forEach { add("${it.relativeTo(this@listing).path} (${it.length()} bytes)") }
    }

    private fun save(out: File, results: Map<String, JsonObject>) {
        File(out, "result.json").writeText(PRETTY.encodeToString(JsonObject.serializer(), JsonObject(results)))
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.content?.toIntOrNull()

    companion object {
        /** The file that switches this test on when the environment names no other. */
        const val CONFIG = "/tmp/aicc-local-model-test.json"
        val PRETTY = Json { prettyPrint = true }
    }
}
