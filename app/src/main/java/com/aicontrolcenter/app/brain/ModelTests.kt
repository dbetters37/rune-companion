package com.aicontrolcenter.app.brain

import com.aicontrolcenter.core.Clock
import com.aicontrolcenter.core.activity.ActivityFilter
import com.aicontrolcenter.core.activity.ActivityLog
import com.aicontrolcenter.core.activity.ActivityRecorder
import com.aicontrolcenter.core.activity.ActivityType
import com.aicontrolcenter.core.activity.Severity
import com.aicontrolcenter.core.localbrain.BrainProbeResult
import com.aicontrolcenter.core.localbrain.InstalledLocalModel
import com.aicontrolcenter.core.localbrain.LocalBrainHost
import com.aicontrolcenter.core.localbrain.LocalModelId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** One model's "Test this model": under way, or its last result. */
sealed interface ModelTestRun {
    val id: LocalModelId

    data class Running(override val id: LocalModelId, val startedAt: Long) : ModelTestRun

    /** [result] is null for a result known only from the activity log of an earlier start of the app: just [works] and when. */
    data class Finished(override val id: LocalModelId, val works: Boolean, val at: Long, val result: BrainProbeResult?, val verdict: String) : ModelTestRun

    data class Cancelled(override val id: LocalModelId) : ModelTestRun
}

/**
 * "Test this model" for the whole app: a test runs in the process's scope, so it goes on when the owner leaves the
 * screen (it can take minutes on a phone), and its result stays for the screen to show and copy. Each finished test is
 * written into the activity log as the owner's action, with whether it worked; at the next start of the app the last
 * outcome of each model is read back from there ([restore]), so the set-up steps "Test the worker" and "Test the
 * checker" stay done. The full report (numbers, the engine's log lines) is kept only until the app ends.
 */
class ModelTests(
    private val host: LocalBrainHost,
    private val scope: CoroutineScope,
    private val activity: ActivityRecorder,
    private val log: ActivityLog,
    private val clock: Clock,
) {
    private val runs = MutableStateFlow<Map<LocalModelId, ModelTestRun>>(emptyMap())
    private val jobs = HashMap<LocalModelId, Job>()

    val state: StateFlow<Map<LocalModelId, ModelTestRun>> = runs.asStateFlow()

    /** Reads the last outcome of each model from the activity log; a test of this start of the app wins. */
    suspend fun restore() {
        val events = log.recent(ActivityFilter(types = setOf(ActivityType.USER_ACTION), text = TITLE_PREFIX), limit = 200)
        // Newest first: the first one seen for a model is its last outcome.
        val known = LinkedHashMap<LocalModelId, ModelTestRun>()
        for (event in events.sortedByDescending { it.at }) {
            val data = event.data ?: continue
            val id = data[DATA_MODEL]?.jsonPrimitive?.contentOrNull?.let(::LocalModelId)?.takeIf { it.isWellFormed } ?: continue
            val works = data[DATA_WORKS]?.jsonPrimitive?.booleanOrNull ?: continue
            if (id !in known) known[id] = ModelTestRun.Finished(id, works, event.at, result = null, verdict = event.detail.substringBefore('\n'))
        }
        runs.update { current -> known + current }
    }

    /** Starts the test of [model] unless one runs; it waits its turn behind any model call ([LocalBrainHost.probe]). */
    fun start(model: InstalledLocalModel) {
        synchronized(jobs) {
            if (jobs[model.id]?.isActive == true) return
            runs.update { it + (model.id to ModelTestRun.Running(model.id, clock.now())) }
            jobs[model.id] = scope.launch {
                try {
                    val result = host.probe(model.toSpec())
                    runs.update { it + (model.id to ModelTestRun.Finished(model.id, result.works, clock.now(), result, result.verdict)) }
                    record(model, result)
                } catch (cancelled: CancellationException) {
                    runs.update { if (it[model.id] is ModelTestRun.Running) it + (model.id to ModelTestRun.Cancelled(model.id)) else it }
                    throw cancelled
                } catch (e: Exception) {
                    val verdict = "Does not work: the test could not run (${e.javaClass.simpleName})."
                    runs.update { it + (model.id to ModelTestRun.Finished(model.id, false, clock.now(), null, verdict)) }
                }
            }
        }
    }

    fun cancel(id: LocalModelId) {
        synchronized(jobs) { jobs[id] }?.cancel()
    }

    private suspend fun record(model: InstalledLocalModel, result: BrainProbeResult) {
        activity.record(
            type = ActivityType.USER_ACTION,
            title = "$TITLE_PREFIX ${model.title}",
            detail = result.verdict,
            severity = if (result.works) Severity.INFO else Severity.WARNING,
            data = buildJsonObject {
                put(DATA_MODEL, JsonPrimitive(model.id.value))
                put(DATA_WORKS, result.works)
            },
        )
    }

    companion object {
        const val TITLE_PREFIX: String = "Model test on this phone:"
        private const val DATA_MODEL = "onPhoneModel"
        private const val DATA_WORKS = "works"
    }
}
