@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.aicontrolcenter.brain.host

import com.aicontrolcenter.brain.engine.BrainArguments
import com.aicontrolcenter.brain.engine.EngineChannel
import com.aicontrolcenter.brain.engine.EnginePhase
import com.aicontrolcenter.brain.engine.EngineRequest
import com.aicontrolcenter.brain.engine.EngineState
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainLease
import com.aicontrolcenter.core.localbrain.BrainNotice
import com.aicontrolcenter.core.localbrain.BrainPhase
import com.aicontrolcenter.core.localbrain.BrainProbeResult
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainSlotState
import com.aicontrolcenter.core.localbrain.BrainSpec
import com.aicontrolcenter.core.localbrain.BrainStartException
import com.aicontrolcenter.core.localbrain.BrainStartFailure
import com.aicontrolcenter.core.localbrain.BrainStop
import com.aicontrolcenter.core.localbrain.BrainStopped
import com.aicontrolcenter.core.localbrain.LocalBrainHost
import com.aicontrolcenter.core.localbrain.LocalModelId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The host's own patience, in one place so tests can shorten it. */
internal data class HostTimings(
    /** How long Android may take to bring an engine process up. */
    val launchMillis: Long = 20_000,
    /** How often a loading engine is looked at. */
    val pollMillis: Long = 250,
    /** How long a running engine's socket file may stay out of reach before the loopback channel is used instead. */
    val socketGraceMillis: Long = 10_000,
    /** Loading may take this long, and [loadMillisPerGib] more for every GiB of the model file. */
    val loadBaseMillis: Long = 180_000,
    val loadMillisPerGib: Long = 120_000,
    /** How long an engine asked to stop may take before its process is ended for it. */
    val stopGraceMillis: Long = 4_000,
    /** How long Android's word on a dead process is waited for. */
    val exitRecordMillis: Long = 2_500,
    /** An engine nobody used for this long is stopped. */
    val idleStopMillis: Long = 15 * 60_000L,
    /** How long a health check of an engine that should be running may take. */
    val healthMillis: Long = 5_000,
) {
    fun loadMillis(fileBytes: Long): Long = loadBaseMillis + loadMillisPerGib * fileBytes / GIB

    private companion object {
        const val GIB = 1024L * 1024 * 1024
    }
}

/**
 * The engine host's rules, free of Android ([LocalBrainHost] says what they are for callers):
 *
 *  - D8, one answer at a time across both slots: [turn] is a first-come queue; a lease holds it
 *    until it is closed; "Test this model" holds it for the whole test.
 *  - Two slots, one engine process each. A model keeps its slot; a third model takes the slot not
 *    used longest, whose engine gives way.
 *  - D9, memory: before a model is loaded beside another, the two models' memory estimates and the
 *    free memory are read ([MemoryPolicy]); when they do not fit side by side or memory is short, the
 *    other (idle) engine is stopped first: a large worker and the checker take turns. After the phone
 *    ended an engine twice in a row for memory, only one model is kept loaded and the owner is told
 *    ([BrainNotice.ONE_MODEL_AT_A_TIME]).
 *  - Channel: the socket file; when it cannot be used on this phone (its path is too long, the
 *    engine cannot listen on it, or the app cannot reach it), the loopback port with a key, and the
 *    owner is told ([BrainNotice.LOOPBACK_CHANNEL]).
 *  - Safe mode: an engine that ended while loading twice in a row is started with the baseline
 *    processor code ([SafeModes]).
 *  - An engine that ends, whoever ended it, is let go of at once; Android's reason for the end is
 *    read and shown in the slot and to the open lease.
 */
internal class BrainHostCore(
    private val launcher: EngineLauncher,
    private val phone: PhoneState,
    private val client: EngineClient,
    /** Runs what outlives a call: the end of engines, idle stops. */
    private val scope: CoroutineScope,
    /** Epoch milliseconds. */
    private val now: () -> Long,
    private val safeModes: SafeModes,
    /** A new random key of 256 bits for a loopback engine. */
    private val newKey: () -> String,
    private val timings: HostTimings = HostTimings(),
    private val probes: BrainProbeRunner = BrainProbeRunner(),
) : LocalBrainHost {

    private inner class Slot(val index: Int) {
        var spec: BrainSpec? = null
        var phase: BrainPhase = BrainPhase.STOPPED
        var stopped: BrainStopped? = null
        var since: Long = 0
        var safeMode: Boolean = false
        var process: EngineProcess? = null
        var endpoint: BrainEndpoint? = null
        var memoryBytes: Long? = null

        /** Counts the engines this slot ran; a late word about an older one is ignored. */
        var engine: Int = 0

        /** Why the host itself is ending the engine, set before it asks. */
        var asked: BrainStopped? = null

        /** Completed with the reason when the engine of [engine] is gone. */
        var ended: CompletableDeferred<BrainStopped> = CompletableDeferred()
        var lease: HostLease? = null
        var lastUsed: Long = 0
        var memoryKillsInARow: Int = 0

        /** The one pending "stop when nobody used it for a while" of this slot. */
        var idleStop: Job? = null

        val running: Boolean get() = process != null && stopped == null
    }

    private inner class HostLease(
        override val spec: BrainSpec,
        override val endpoint: BrainEndpoint,
        val slot: Slot,
        val engine: Int,
        /** False for the lease "Test this model" takes inside its own turn. */
        val holdsTurn: Boolean,
    ) : BrainLease {
        val stop = MutableStateFlow<BrainStopped?>(null)
        private val closed = AtomicBoolean(false)

        override val stopped: StateFlow<BrainStopped?> = stop.asStateFlow()

        override fun close() {
            if (closed.compareAndSet(false, true)) release(this)
        }
    }

    private val lock = Any()
    private val slotList = List(SLOTS) { Slot(it) }
    private val turn = Mutex()
    private val stopAlls = AtomicInteger(0)

    /** Models the owner stopped ([stop]): no engine starts for them until a [probe] of one, or [allowAgain]. Guarded by [lock]. */
    private val held = HashSet<LocalModelId>()
    private var uses = 0L

    /** The socket file cannot be used on this phone: every engine answers on loopback from now on. */
    @Volatile private var socketUnusable = false

    private val slotStates = MutableStateFlow<List<BrainSlotState>>(emptyList())
    private val noticeSet = MutableStateFlow<Set<BrainNotice>>(emptySet())

    override val slots: StateFlow<List<BrainSlotState>> = slotStates.asStateFlow()
    override val notices: StateFlow<Set<BrainNotice>> = noticeSet.asStateFlow()

    override suspend fun readiness(): BrainReadiness = phone.readiness()

    override suspend fun acquire(spec: BrainSpec): BrainLease {
        val asked = stopAlls.get()
        turn.lock()
        try {
            if (stopAlls.get() != asked) throw BrainStartException(BrainStartFailure.STOPPED_BY_OWNER)
            if (synchronized(lock) { spec.modelId in held }) throw BrainStartException(BrainStartFailure.STOPPED_BY_OWNER)
            val slot = ensureEngine(spec)
            return lend(slot, spec, holdsTurn = true)
        } catch (failure: Throwable) {
            turn.unlock()
            throw failure
        }
    }

    override suspend fun probe(spec: BrainSpec): BrainProbeResult {
        // The owner's test is an explicit start: a model the owner stopped may run again.
        synchronized(lock) { held.remove(spec.modelId) }
        val asked = stopAlls.get()
        turn.lock()
        try {
            if (stopAlls.get() != asked) return probes.notStarted(spec, BrainStartFailure.STOPPED_BY_OWNER, null, phone, now())
            return probeInTurn(spec)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unexpected: Throwable) {
            // The test is how a phone nobody can reach is understood: whatever went wrong becomes part of its report.
            return probes.unexpected(spec, unexpected, phone, now())
        } finally {
            turn.unlock()
        }
    }

    private suspend fun probeInTurn(spec: BrainSpec): BrainProbeResult {
        val began = now()
        val alreadyLoaded = synchronized(lock) { slotList.any { it.running && it.spec == spec && it.phase == BrainPhase.READY } }
        val lease = try {
            lend(ensureEngine(spec), spec, holdsTurn = false)
        } catch (e: BrainStartException) {
            val slot = synchronized(lock) { slotList.firstOrNull { it.spec?.modelId == spec.modelId } }
            return probes.notStarted(spec, e.failure, e.stopped, phone, now(), slot?.index, slot?.safeMode ?: false, e.message)
        }
        try {
            return probes.run(
                spec = spec, lease = lease, slot = lease.slot.index, loadMillis = now() - began, alreadyLoaded = alreadyLoaded,
                safeMode = lease.slot.safeMode, engineState = { lease.slot.process?.state() }, client = client, phone = phone, now = now,
            )
        } finally {
            lease.close()
        }
    }

    /** The slot whose engine runs [spec] and has answered its health check. Called with the turn held. */
    private suspend fun ensureEngine(spec: BrainSpec): Slot {
        (phone.readiness() as? BrainReadiness.Unavailable)?.let {
            throw BrainStartException(BrainStartFailure.UNAVAILABLE, message = it.sentence)
        }
        val fileBytes = phone.fileSize(spec.modelPath) ?: throw BrainStartException(BrainStartFailure.FILE_MISSING)

        val running = synchronized(lock) { slotList.firstOrNull { it.running && it.spec == spec && it.phase == BrainPhase.READY } }
        if (running != null) {
            if (stillAnswers(running)) return running
            // It runs but does not answer: end it and start afresh.
            stopEngine(running, BrainStopped(BrainStop.COULD_NOT_CONNECT, now(), "the engine was loaded but did not answer its health check"))
        }

        val slot = chooseSlot(spec)
        makeRoom(slot, spec, fileBytes)
        return start(slot, spec, fileBytes)
    }

    private suspend fun stillAnswers(slot: Slot): Boolean {
        val endpoint = synchronized(lock) { slot.endpoint } ?: return false
        return withTimeoutOrNull(timings.healthMillis) { client.health(endpoint) } == EngineHealth.READY
    }

    /** The slot [spec] is started in; an engine that is in its way is stopped. */
    private suspend fun chooseSlot(spec: BrainSpec): Slot {
        val (slot, inTheWay) = synchronized(lock) {
            val chosen = slotList.firstOrNull { it.spec?.modelId == spec.modelId }
                ?: slotList.firstOrNull { it.spec == null }
                ?: slotList.filter { !it.running }.minByOrNull { it.lastUsed }
                ?: slotList.minBy { it.lastUsed }
            chosen to chosen.running
        }
        if (inTheWay) {
            val why = if (slot.spec?.modelId == spec.modelId) "restarted with other settings" else "gave its place to ${spec.modelId.value}"
            stopEngine(slot, BrainStopped(BrainStop.ASKED, now(), why))
        }
        return slot
    }

    /** D9: stops the other engine first when the two do not fit side by side or memory is short; refuses when the model cannot fit. */
    private suspend fun makeRoom(slot: Slot, spec: BrainSpec, fileBytes: Long) {
        val needed = MemoryPolicy.needed(spec, fileBytes)
        val others = synchronized(lock) { slotList.filter { it !== slot && it.running }.map { it to it.spec } }
        val othersBytes = others.sumOf { (_, other) -> other?.let { MemoryPolicy.needed(it, phone.fileSize(it.modelPath) ?: 0) } ?: 0L }
        var decision = MemoryPolicy.decide(needed, phone.memory(), others.isNotEmpty(), BrainNotice.ONE_MODEL_AT_A_TIME in noticeSet.value, othersBytes)
        if (decision == LoadDecision.STOP_OTHER_FIRST) {
            others.forEach { (other, _) -> stopEngine(other, BrainStopped(BrainStop.ASKED, now(), "stopped to make room for ${spec.modelId.value}")) }
            decision = MemoryPolicy.decide(needed, phone.memory(), otherLoaded = false, oneAtATime = false)
        }
        if (decision == LoadDecision.REFUSE) {
            val reading = phone.memory()
            val stopped = BrainStopped(
                BrainStop.LOW_MEMORY, now(),
                "not started: it needs about ${needed / MIB} MB and ${reading?.availableBytes?.div(MIB) ?: "an unknown number of"} MB are available",
            )
            synchronized(lock) {
                slot.engine++
                slot.spec = spec
                slot.phase = BrainPhase.STOPPED
                slot.stopped = stopped
                slot.since = now()
                slot.safeMode = false
                publish()
            }
            throw BrainStartException(BrainStartFailure.NOT_ENOUGH_MEMORY, stopped)
        }
    }

    private sealed interface Started {
        data object Ready : Started

        /** The socket file cannot be used here: start again on loopback. */
        data object SocketUnusable : Started
    }

    private suspend fun start(slot: Slot, spec: BrainSpec, fileBytes: Long): Slot {
        val socketPath = phone.socketPath(slot.index)
        if (!socketUnusable && socketPath.toByteArray(Charsets.UTF_8).size > BrainArguments.MAX_SOCKET_PATH_BYTES) fallBackToLoopback()
        repeat(2) {
            val channel = if (socketUnusable) EngineChannel.Loopback(newKey()) else EngineChannel.SocketFile(socketPath)
            when (startOnce(slot, spec, fileBytes, channel)) {
                Started.Ready -> return slot
                Started.SocketUnusable -> fallBackToLoopback()
            }
        }
        throw refuse(slot, BrainStartFailure.COULD_NOT_CONNECT, "neither the socket file nor the loopback port could be used")
    }

    private fun fallBackToLoopback() {
        socketUnusable = true
        noticeSet.update { it + BrainNotice.LOOPBACK_CHANNEL }
    }

    private suspend fun startOnce(slot: Slot, spec: BrainSpec, fileBytes: Long, channel: EngineChannel): Started {
        val safe = safeModes.isSafe(spec.modelId)
        val engine: Int
        val ended = CompletableDeferred<BrainStopped>()
        synchronized(lock) {
            engine = ++slot.engine
            slot.spec = spec
            slot.phase = BrainPhase.LOADING
            slot.stopped = null
            slot.since = now()
            slot.safeMode = safe
            slot.process = null
            slot.endpoint = null
            slot.memoryBytes = null
            slot.asked = null
            slot.ended = ended
            publish()
        }
        val began = now()
        try {
            val process = withTimeoutOrNull(timings.launchMillis) { launcher.launch(slot.index) { engineGone(slot, engine) } }
                ?: throw refuse(slot, BrainStartFailure.START_REFUSED, "the phone did not start the engine's process")
            val adopted = synchronized(lock) {
                // Stopped by the owner while Android was starting it.
                if (slot.engine != engine || ended.isCompleted) false else true.also { slot.process = process }
            }
            if (!adopted) {
                process.kill()
                throw BrainStartException(BrainStartFailure.STOPPED_BY_OWNER, ended.takeIf { it.isCompleted }?.getCompleted())
            }
            val request = EngineRequest(
                slot = slot.index, modelId = spec.modelId.value, modelPath = spec.modelPath, contextWindow = spec.contextWindow,
                answerCap = spec.answerCap, threads = ThreadChoice.choose(spec.threads, phone.cores(), phone.coreMaxFrequencies()),
                thinkingBudget = spec.thinkingBudget, channel = channel, safeMode = safe, logPath = phone.logPath(slot.index),
            )
            if (!process.start(request)) {
                endQuietly(slot, engine, process)
                throw refuse(slot, BrainStartFailure.START_REFUSED, "the engine's process did not take its settings")
            }
            return awaitReady(slot, engine, process, ended, channel, began, fileBytes)
        } catch (cancelled: CancellationException) {
            // The caller gave up while the model was loading: the half-started engine is ended, not left behind.
            withContext(NonCancellable) { stopEngine(slot, BrainStopped(BrainStop.ASKED, now(), "the request that started it was cancelled")) }
            throw cancelled
        }
    }

    private suspend fun awaitReady(
        slot: Slot,
        engine: Int,
        process: EngineProcess,
        ended: CompletableDeferred<BrainStopped>,
        channel: EngineChannel,
        began: Long,
        fileBytes: Long,
    ): Started {
        val deadline = began + timings.loadMillis(fileBytes)
        var reached = false
        // When the engine first said its server runs: the socket file's grace counts from there, not from the start
        // request, since making the process and loading its libraries can take longer than the grace on a slow phone.
        var runningSince: Long? = null
        var lastState: EngineState? = null
        while (true) {
            if (ended.isCompleted) {
                val stopped = ended.getCompleted()
                throw if (stopped.why == BrainStop.ASKED) {
                    BrainStartException(BrainStartFailure.STOPPED_BY_OWNER, stopped)
                } else {
                    BrainStartException(BrainStartFailure.STOPPED_WHILE_LOADING, stopped)
                }
            }
            val state = process.state()
            if (state != null) {
                lastState = state
                if (state.phase == EnginePhase.RUNNING && runningSince == null) runningSince = now()
                if (state.phase == EnginePhase.EXITED || state.phase == EnginePhase.FAILED) {
                    val unusable = channel is EngineChannel.SocketFile && state.bindFailed
                    val detail = listOfNotNull(
                        state.exitCode?.let { "the engine returned $it" },
                        state.lastLine,
                    ).joinToString("; ").ifEmpty { "the engine did not start" }
                    val stopped = BrainStopped(BrainStop.START_REFUSED, now(), detail)
                    endQuietly(slot, engine, process, stopped)
                    if (unusable) return Started.SocketUnusable
                    throw BrainStartException(BrainStartFailure.START_REFUSED, stopped)
                }
                val endpoint = endpointOf(channel, state)
                // On loopback, a port another app took between the choice of the port and the engine's bind would answer
                // the public health check too: the engine's own process must first say it holds the listener (the server
                // binds before it loads, so "model loaded" in its own log means its bind worked).
                val ownsListener = channel !is EngineChannel.Loopback || (state.loaded && !state.bindFailed)
                if (endpoint != null) {
                    when ((withTimeoutOrNull(timings.healthMillis) { client.health(endpoint) } ?: EngineHealth.NO_REPLY).let { if (it == EngineHealth.READY && !ownsListener) EngineHealth.LOADING else it }) {
                        EngineHealth.READY -> {
                            val ready = synchronized(lock) {
                                if (slot.engine != engine || ended.isCompleted) {
                                    false
                                } else {
                                    slot.phase = BrainPhase.READY
                                    slot.since = now()
                                    slot.endpoint = endpoint
                                    slot.memoryBytes = state.residentBytes
                                    publish()
                                    true
                                }
                            }
                            if (ready) {
                                safeModes.loaded(slot.spec!!.modelId)
                                return Started.Ready
                            }
                        }
                        EngineHealth.LOADING, EngineHealth.NO_REPLY -> reached = true
                        EngineHealth.UNREACHABLE -> if (channel is EngineChannel.SocketFile && !reached && runningSince?.let { now() - it > timings.socketGraceMillis } == true) {
                            // The engine runs and says nothing is wrong, but its socket file cannot be reached from here.
                            val why = client.problem(endpoint)?.let { "the socket file could not be reached ($it)" } ?: "the socket file could not be reached"
                            endQuietly(slot, engine, process, BrainStopped(BrainStop.COULD_NOT_CONNECT, now(), why))
                            return Started.SocketUnusable
                        }
                        EngineHealth.REFUSED_HERE -> {
                            // No channel helps: the app's own network rules refuse plain http to the engine.
                            val stopped = BrainStopped(
                                BrainStop.COULD_NOT_CONNECT, now(),
                                "this app's network rules do not allow plain http to its own engine" + (client.problem(endpoint)?.let { " ($it)" } ?: ""),
                            )
                            endQuietly(slot, engine, process, stopped)
                            throw BrainStartException(BrainStartFailure.COULD_NOT_CONNECT, stopped)
                        }
                    }
                }
            }
            if (now() > deadline) {
                val lastProblem = endpointOf(channel, lastState ?: EngineState())?.let(client::problem)
                val stopped = BrainStopped(
                    BrainStop.COULD_NOT_CONNECT, now(),
                    "no answer after ${(now() - began) / 1000} s" + (lastProblem?.let { "; last check: $it" } ?: "") +
                        (lastState?.lastLine?.let { "; $it" } ?: ""),
                )
                endQuietly(slot, engine, process, stopped)
                throw BrainStartException(BrainStartFailure.COULD_NOT_CONNECT, stopped)
            }
            delay(timings.pollMillis)
        }
    }

    private fun endpointOf(channel: EngineChannel, state: EngineState): BrainEndpoint? = when (channel) {
        is EngineChannel.SocketFile -> BrainEndpoint.UnixSocket(channel.path)
        is EngineChannel.Loopback -> state.port?.let { BrainEndpoint.Loopback(it, channel.apiKey) }
    }

    /** Marks the slot stopped for a start that failed before a process was there, and returns what [acquire] throws. */
    private fun refuse(slot: Slot, failure: BrainStartFailure, detail: String): BrainStartException {
        val why = when (failure) {
            BrainStartFailure.COULD_NOT_CONNECT -> BrainStop.COULD_NOT_CONNECT
            else -> BrainStop.START_REFUSED
        }
        val stopped = BrainStopped(why, now(), detail)
        synchronized(lock) {
            slot.phase = BrainPhase.STOPPED
            slot.stopped = stopped
            slot.since = now()
            slot.process = null
            slot.endpoint = null
            if (!slot.ended.isCompleted) slot.ended.complete(stopped)
            publish()
        }
        return BrainStartException(failure, stopped)
    }

    /** Ends an engine the host has given up on, with [why] as the slot's reason (default: the refusal that follows). */
    private suspend fun endQuietly(slot: Slot, engine: Int, process: EngineProcess, why: BrainStopped? = null) {
        val stopped = why ?: BrainStopped(BrainStop.START_REFUSED, now())
        synchronized(lock) { if (slot.engine == engine) slot.asked = stopped }
        process.kill()
        finish(slot, engine, stopped)
    }

    private fun lend(slot: Slot, spec: BrainSpec, holdsTurn: Boolean): HostLease = synchronized(lock) {
        val endpoint = slot.endpoint
        if (!slot.running || endpoint == null || slot.phase != BrainPhase.READY) {
            // Ended between answering its health check and being handed out.
            throw BrainStartException(BrainStartFailure.STOPPED_WHILE_LOADING, slot.stopped)
        }
        slot.phase = BrainPhase.BUSY
        slot.since = now()
        slot.lastUsed = ++uses
        HostLease(spec, endpoint, slot, slot.engine, holdsTurn).also {
            slot.lease = it
            publish()
        }
    }

    private fun release(lease: HostLease) {
        val slot = lease.slot
        var stillRuns = false
        val used: Long
        synchronized(lock) {
            if (slot.lease === lease) slot.lease = null
            if (slot.engine == lease.engine && slot.running && slot.phase == BrainPhase.BUSY) {
                slot.phase = BrainPhase.READY
                slot.since = now()
                slot.lastUsed = ++uses
                // A call went through on a living engine: the phone is not ending it over and over.
                slot.memoryKillsInARow = 0
                stillRuns = true
            }
            used = slot.lastUsed
            publish()
        }
        if (lease.holdsTurn) turn.unlock()
        if (stillRuns) {
            scope.launch { refreshMemory(slot, lease.engine) }
            val idle = scope.launch(start = CoroutineStart.LAZY) { stopWhenIdle(slot, lease.engine, used) }
            synchronized(lock) {
                slot.idleStop?.cancel()
                slot.idleStop = idle
            }
            idle.start()
        }
    }

    private fun refreshMemory(slot: Slot, engine: Int) {
        val process = synchronized(lock) { slot.process.takeIf { slot.engine == engine } } ?: return
        val resident = process.state()?.residentBytes ?: return
        synchronized(lock) {
            if (slot.engine == engine && slot.running) {
                slot.memoryBytes = resident
                publish()
            }
        }
    }

    /** Stops an engine nobody used since [used], after [HostTimings.idleStopMillis], and never in the middle of someone's turn. */
    private suspend fun stopWhenIdle(slot: Slot, engine: Int, used: Long) {
        delay(timings.idleStopMillis)
        while (true) {
            val idle = synchronized(lock) { slot.engine == engine && slot.running && slot.lastUsed == used && slot.phase == BrainPhase.READY }
            if (!idle) return
            if (turn.tryLock()) {
                try {
                    val still = synchronized(lock) { slot.engine == engine && slot.running && slot.lastUsed == used }
                    if (still) stopEngine(slot, BrainStopped(BrainStop.ASKED, now(), "stopped after ${timings.idleStopMillis / 60_000} minutes without use"))
                } finally {
                    turn.unlock()
                }
                return
            }
            delay(IDLE_RECHECK_MILLIS)
        }
    }

    override suspend fun stop(modelId: LocalModelId) {
        val mine = synchronized(lock) {
            held += modelId
            slotList.filter { it.spec?.modelId == modelId && it.stopped == null }
        }
        mine.forEach { stopEngine(it, BrainStopped(BrainStop.ASKED, now())) }
    }

    override suspend fun allowAgain(modelId: LocalModelId) {
        synchronized(lock) { held.remove(modelId) }
    }

    override suspend fun stopAll() {
        stopAlls.incrementAndGet()
        val all = synchronized(lock) { slotList.filter { it.spec != null && it.stopped == null } }
        all.forEach { stopEngine(it, BrainStopped(BrainStop.ASKED, now())) }
    }

    /** Ends the engine of [slot] because the host wants it to, and returns when it is gone. */
    private suspend fun stopEngine(slot: Slot, why: BrainStopped) {
        val engine: Int
        val process: EngineProcess?
        val ended: CompletableDeferred<BrainStopped>
        synchronized(lock) {
            if (slot.stopped != null) return
            engine = slot.engine
            process = slot.process
            ended = slot.ended
            slot.asked = why
        }
        if (process == null) {
            // Still being started by Android: the start sees this and gives up.
            finish(slot, engine, why)
            return
        }
        process.requestStop()
        if (withTimeoutOrNull(timings.stopGraceMillis) { ended.await() } == null) {
            process.kill()
            if (withTimeoutOrNull(timings.stopGraceMillis) { ended.await() } == null) finish(slot, engine, why)
        }
    }

    /** The launcher's word that an engine process is gone. Any thread. */
    private fun engineGone(slot: Slot, engine: Int) {
        scope.launch { engineEnded(slot, engine) }
    }

    private suspend fun engineEnded(slot: Slot, engine: Int) {
        val asked: BrainStopped?
        val wasLoading: Boolean
        val pid: Int?
        synchronized(lock) {
            if (slot.engine != engine || slot.ended.isCompleted) return
            asked = slot.asked
            wasLoading = slot.phase == BrainPhase.LOADING
            pid = slot.process?.pid
        }
        val record = if (asked == null) exitRecord(pid) else null
        val stopped = asked ?: ExitMeaning.stopFor(record, wasLoading, now())
        finish(slot, engine, stopped, crashed = asked == null && ExitMeaning.isCrash(record))
    }

    /** Android writes its record a moment after the process is gone. */
    private suspend fun exitRecord(pid: Int?): ExitRecord? {
        if (pid == null) return null
        return withTimeoutOrNull(timings.exitRecordMillis) {
            var record = phone.exitRecord(pid)
            while (record == null) {
                delay(EXIT_RECORD_POLL_MILLIS)
                record = phone.exitRecord(pid)
            }
            record
        }
    }

    /** Records the end of engine [engine] of [slot], once. [crashed]: the end may count toward safe mode ([ExitMeaning.isCrash]). */
    private fun finish(slot: Slot, engine: Int, stopped: BrainStopped, crashed: Boolean = true) {
        val process: EngineProcess?
        val modelId: LocalModelId?
        val wasAsked: Boolean
        synchronized(lock) {
            if (slot.engine != engine || slot.ended.isCompleted) return
            process = slot.process
            modelId = slot.spec?.modelId
            wasAsked = slot.asked != null
            slot.process = null
            slot.endpoint = null
            slot.memoryBytes = null
            slot.phase = BrainPhase.STOPPED
            slot.stopped = stopped
            slot.since = now()
            slot.lease?.stop?.value = stopped
            if (!wasAsked && stopped.why == BrainStop.LOW_MEMORY) {
                slot.memoryKillsInARow++
                if (slot.memoryKillsInARow >= MEMORY_KILLS_FOR_ONE_AT_A_TIME) noticeSet.update { it + BrainNotice.ONE_MODEL_AT_A_TIME }
            }
            publish()
            slot.ended.complete(stopped)
        }
        if (!wasAsked && crashed && stopped.why == BrainStop.CRASHED_WHILE_LOADING && modelId != null) safeModes.endedWhileLoading(modelId)
        // Let go at once: a binding that is kept makes Android start the process again by itself.
        process?.release()
    }

    private fun publish() {
        slotStates.value = slotList.filter { it.spec != null }.map { slot ->
            BrainSlotState(
                slot = slot.index, modelId = slot.spec!!.modelId, phase = slot.phase, stopped = slot.stopped,
                processMemoryBytes = slot.memoryBytes.takeIf { slot.phase == BrainPhase.READY || slot.phase == BrainPhase.BUSY },
                since = slot.since, safeMode = slot.safeMode,
            )
        }
    }

    companion object {
        const val SLOTS: Int = 2
        const val MEMORY_KILLS_FOR_ONE_AT_A_TIME: Int = 2
        private const val MIB = 1024L * 1024
        private const val IDLE_RECHECK_MILLIS = 30_000L
        private const val EXIT_RECORD_POLL_MILLIS = 100L
    }
}
