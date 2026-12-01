package com.aicontrolcenter.brain.host

import com.aicontrolcenter.brain.engine.EngineState
import com.aicontrolcenter.core.localbrain.BrainChannel
import com.aicontrolcenter.core.localbrain.BrainLease
import com.aicontrolcenter.core.localbrain.BrainProbeFailure
import com.aicontrolcenter.core.localbrain.BrainProbeResult
import com.aicontrolcenter.core.localbrain.BrainProbeStep
import com.aicontrolcenter.core.localbrain.BrainSpec
import com.aicontrolcenter.core.localbrain.BrainSpeed
import com.aicontrolcenter.core.localbrain.BrainStartFailure
import com.aicontrolcenter.core.localbrain.BrainStopped
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import kotlin.math.roundToLong

/**
 * "Test this model": one short question and one request for a tool, sent to a loaded engine, and
 * everything the report needs gathered around them. The phone this app is built for cannot be
 * reached from where it is built, so the result of this test, copied by the owner, is how its speed
 * and memory become known. It therefore never throws for anything that goes wrong: what went wrong
 * is the result, in plain words, with the numbers that were still measured.
 *
 * The two requests are the test's own fixed texts; nothing of the owner's is in them. Speeds are the
 * engine's own counts and times, not a clock on this side.
 */
internal class BrainProbeRunner(
    /** How long one of the two answers may take. A phone can be slow; the test is still an answer of a few lines. */
    private val answerMillis: Long = 10 * 60_000L,
    /** How long the reason for an engine's end is waited for after its channel broke. */
    private val stopReasonMillis: Long = 4_000,
) {
    suspend fun run(
        spec: BrainSpec,
        lease: BrainLease,
        slot: Int,
        loadMillis: Long,
        alreadyLoaded: Boolean,
        safeMode: Boolean,
        engineState: () -> EngineState?,
        client: EngineClient,
        phone: PhoneState,
        now: () -> Long,
    ): BrainProbeResult {
        var reading = BrainSpeed(0, 0)
        var writing = BrainSpeed(0, 0)
        var measured = false
        var answered = false
        var usedTool = false
        var failure: BrainProbeFailure? = null

        fun count(reply: EngineReply) {
            if (reply.promptTokens != null && reply.promptMillis != null) {
                reading = BrainSpeed(reading.tokens + reply.promptTokens, reading.millis + reply.promptMillis.roundToLong())
                measured = true
            }
            if (reply.writtenTokens != null && reply.writtenMillis != null) {
                writing = BrainSpeed(writing.tokens + reply.writtenTokens, writing.millis + reply.writtenMillis.roundToLong())
                measured = true
            }
        }

        try {
            val reply = client.chat(lease.endpoint, questionBody(spec), answerMillis)
            count(reply)
            when {
                reply.status != OK -> failure = BrainProbeFailure(
                    BrainProbeStep.QUESTION, "The model loaded, but it could not answer a question.", detail = httpDetail(reply),
                )
                reply.text.isBlank() -> failure = BrainProbeFailure(
                    BrainProbeStep.QUESTION, "The model loaded, but its answer to a short question was empty.",
                    detail = "finish reason ${reply.finishReason ?: "not given"}, ${reply.writtenTokens ?: 0} tokens written",
                )
                else -> answered = true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            failure = broken(BrainProbeStep.QUESTION, "The model loaded, but it stopped answering in the middle of a short question.", lease, e)
        }

        if (answered) {
            try {
                val reply = client.chat(lease.endpoint, toolBody(spec), answerMillis)
                count(reply)
                when {
                    reply.status != OK -> failure = BrainProbeFailure(
                        BrainProbeStep.TOOL_CALL, "The model answers, but asking it to use a tool failed.", detail = httpDetail(reply),
                    )
                    else -> usedTool = reply.toolCalls.any { (name, arguments) -> name == TOOL_NAME && isJsonObject(arguments) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                failure = broken(BrainProbeStep.TOOL_CALL, "The model answers, but it stopped in the middle of using a tool.", lease, e)
            }
        }

        val state = engineState()
        val memory = phone.memory()
        return BrainProbeResult(
            spec = spec,
            at = now(),
            loaded = true,
            answered = answered,
            usedTool = usedTool,
            failure = failure,
            loadMillis = loadMillis,
            alreadyLoaded = alreadyLoaded,
            reading = reading.takeIf { measured },
            writing = writing.takeIf { measured },
            processMemoryBytes = state?.residentBytes,
            freeMemoryBytes = memory?.availableBytes,
            totalMemoryBytes = memory?.totalBytes,
            processorFeatures = processorLine(state),
            heat = phone.heat(),
            threads = state?.threads,
            channel = BrainChannel.of(lease.endpoint),
            safeMode = safeMode,
            engineLog = phone.logTail(slot, LOG_LINES) + hostLines(state, memory),
        )
    }

    /** The result of a test whose engine did not start, with what is known about the phone all the same. */
    fun notStarted(
        spec: BrainSpec,
        failure: BrainStartFailure,
        stopped: BrainStopped?,
        phone: PhoneState,
        at: Long,
        slot: Int? = null,
        safeMode: Boolean = false,
        sentence: String? = null,
    ): BrainProbeResult {
        val memory = phone.memory()
        return BrainProbeResult(
            spec = spec,
            at = at,
            failure = BrainProbeFailure(BrainProbeStep.LOAD, sentence ?: failure.sentence, start = failure, stopped = stopped),
            freeMemoryBytes = memory?.availableBytes,
            totalMemoryBytes = memory?.totalBytes,
            heat = phone.heat(),
            safeMode = safeMode,
            engineLog = (slot?.let { phone.logTail(it, LOG_LINES) } ?: emptyList()) + hostLines(null, memory),
        )
    }

    /** The result of a test that failed in a way nobody foresaw: said plainly, with the error's name for the report. */
    fun unexpected(spec: BrainSpec, error: Throwable, phone: PhoneState, at: Long): BrainProbeResult = try {
        notStarted(spec, BrainStartFailure.START_REFUSED, null, phone, at, sentence = "The test itself failed, so nothing is known about the model.")
            .let { it.copy(failure = it.failure?.copy(start = null, detail = "${error.javaClass.simpleName}: ${error.message?.take(MAX_DETAIL)}")) }
    } catch (again: RuntimeException) {
        BrainProbeResult(
            spec = spec, at = at,
            failure = BrainProbeFailure(
                BrainProbeStep.LOAD, "The test itself failed, so nothing is known about the model.",
                detail = "${error.javaClass.simpleName}: ${error.message?.take(MAX_DETAIL)}",
            ),
        )
    }

    private suspend fun broken(step: BrainProbeStep, sentence: String, lease: BrainLease, error: IOException): BrainProbeFailure {
        // The host learns why the engine ended just after the channel breaks.
        val stopped = lease.stopped.value ?: withTimeoutOrNull(stopReasonMillis) { lease.stopped.first { it != null } }
        return BrainProbeFailure(
            step = step,
            sentence = if (stopped != null) "$sentence ${stopped.why.sentence}" else sentence,
            stopped = stopped,
            detail = "${error.javaClass.simpleName}: ${error.message?.take(MAX_DETAIL)}",
        )
    }

    private fun httpDetail(reply: EngineReply): String = "HTTP ${reply.status}" + (reply.error?.let { ": ${it.take(MAX_DETAIL)}" } ?: "")

    /** The line the report shows under "Processor features": which processor code was loaded and what it uses. */
    private fun processorLine(state: EngineState?): String? {
        val info = state?.systemInfo ?: return state?.processorCode?.let { "code: $it" }
        return listOfNotNull(state.processorCode?.let { "code: $it" }, info).joinToString(" | ")
    }

    /** What the host itself adds below the engine's log: the split of the engine's memory, which only this test reports. */
    private fun hostLines(state: EngineState?, memory: MemoryReading?): List<String> = buildList {
        if (state?.residentBytes != null) {
            add(
                "host: engine memory: ${mb(state.residentBytes)} in all = ${mb(state.privateBytes)} of its own + " +
                    "${mb(state.filePagesBytes)} pages of the model file; ${mb(state.swappedBytes)} swapped out",
            )
        }
        if (memory != null) {
            add("host: phone memory: ${mb(memory.availableBytes)} available of ${mb(memory.totalBytes)}, low mark ${mb(memory.thresholdBytes)}, low now: ${memory.low}")
        }
    }

    private fun mb(bytes: Long?): String = if (bytes == null) "unknown" else "${bytes / (1024 * 1024)} MB"

    private fun isJsonObject(text: String): Boolean = try {
        JSON.parseToJsonElement(text.ifBlank { "{}" }) is JsonObject
    } catch (e: RuntimeException) {
        false
    }

    companion object {
        const val TOOL_NAME: String = "clock_now"
        const val LOG_LINES: Int = 40
        private const val OK = 200
        private const val MAX_DETAIL = 300
        private val JSON = Json { ignoreUnknownKeys = true }

        /**
         * Long enough to time how fast the model reads (a few hundred tokens), plain enough for any model. The test
         * asks for no thinking: a model that thinks first would spend the short answer on its thoughts.
         */
        private val PARAGRAPH: String = listOf(
            "A lighthouse stands at the end of a long stone pier.",
            "Every evening its keeper climbs one hundred and twenty steps to light the lamp.",
            "Ships that pass at night see the light from far away and know where the rocks are.",
            "In winter the wind is strong and the waves reach the door, so the keeper stores dry wood and food for many days.",
            "In summer children walk along the pier to watch the boats come home with fish.",
            "The keeper writes the weather into a book every morning: the wind, the clouds and the height of the sea.",
            "Some pages are a hundred years old, written by keepers who lived there before.",
            "When fog comes in, the keeper sounds a horn every minute until the air is clear again.",
            "The lamp was once lit with oil and is now electric, but someone still has to clean its glass.",
            "Visitors ask whether the work is lonely, and the keeper says the sea is company enough.",
        ).joinToString(" ")

        /** The text the question is about: longer for a model with room for it, so that reading can be timed. */
        fun passage(contextWindow: Int): String {
            val times = when {
                contextWindow >= 8_192 -> 3
                contextWindow >= 4_096 -> 2
                else -> 1
            }
            return List(times) { PARAGRAPH }.joinToString("\n\n")
        }

        fun questionBody(spec: BrainSpec): String = buildJsonObject {
            put("model", spec.modelId.value)
            put("stream", false)
            put("max_tokens", QUESTION_TOKENS)
            put("cache_prompt", false)
            putJsonObject("chat_template_kwargs") { put("enable_thinking", false) }
            putJsonArray("messages") {
                add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", "${passage(spec.contextWindow)}\n\nIn one short sentence, what is this text about?")
                    },
                )
            }
        }.toString()

        fun toolBody(spec: BrainSpec): String = buildJsonObject {
            put("model", spec.modelId.value)
            put("stream", false)
            put("max_tokens", TOOL_TOKENS)
            put("cache_prompt", false)
            putJsonObject("chat_template_kwargs") { put("enable_thinking", false) }
            putJsonArray("messages") {
                add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", "What time is it right now? Use the $TOOL_NAME tool to find out.")
                    },
                )
            }
            putJsonArray("tools") {
                add(
                    buildJsonObject {
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", TOOL_NAME)
                            put("description", "Returns the current date and time.")
                            putJsonObject("parameters") {
                                put("type", "object")
                                putJsonObject("properties") {}
                                putJsonArray("required") {}
                            }
                        }
                    },
                )
            }
            put("tool_choice", "auto")
        }.toString()

        private const val QUESTION_TOKENS = 256
        private const val TOOL_TOKENS = 256
    }
}
