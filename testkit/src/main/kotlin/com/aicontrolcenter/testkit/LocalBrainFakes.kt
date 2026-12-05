package com.aicontrolcenter.testkit

import com.aicontrolcenter.core.ModelId
import com.aicontrolcenter.core.agents.AgentProfile
import com.aicontrolcenter.core.localbrain.BrainChannel
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainLease
import com.aicontrolcenter.core.localbrain.BrainNotice
import com.aicontrolcenter.core.localbrain.BrainPhase
import com.aicontrolcenter.core.localbrain.BrainProbeResult
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainSlotState
import com.aicontrolcenter.core.localbrain.BrainSpec
import com.aicontrolcenter.core.localbrain.BrainSpeed
import com.aicontrolcenter.core.localbrain.BrainStartException
import com.aicontrolcenter.core.localbrain.BrainStartFailure
import com.aicontrolcenter.core.localbrain.BrainStop
import com.aicontrolcenter.core.localbrain.BrainStopped
import com.aicontrolcenter.core.localbrain.InstalledLocalModel
import com.aicontrolcenter.core.localbrain.InstalledLocalModels
import com.aicontrolcenter.core.localbrain.LocalBrainHost
import com.aicontrolcenter.core.localbrain.LocalModelCatalogEntry
import com.aicontrolcenter.core.localbrain.LocalModelFile
import com.aicontrolcenter.core.localbrain.LocalModelDownload
import com.aicontrolcenter.core.localbrain.LocalModelFailure
import com.aicontrolcenter.core.localbrain.LocalModelFileCheck
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.LocalModelOrigin
import com.aicontrolcenter.core.localbrain.LocalModelSettings
import com.aicontrolcenter.core.localbrain.LocalModelStart
import com.aicontrolcenter.core.localbrain.LocalModelStorage
import com.aicontrolcenter.core.localbrain.LocalModelStore
import com.aicontrolcenter.core.localbrain.LocalModelWait
import com.aicontrolcenter.core.localbrain.OnPhoneAssignment
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.core.localbrain.OnPhoneRole
import com.aicontrolcenter.core.localbrain.OnPhoneTeam
import com.aicontrolcenter.core.localbrain.OnPhoneTeamChange
import com.aicontrolcenter.core.localbrain.OnPhoneTeamPlan
import com.aicontrolcenter.core.localbrain.OnPhoneTeamRules
import com.aicontrolcenter.core.localbrain.OnPhoneTeamState
import com.aicontrolcenter.core.localbrain.PhoneHeat
import com.aicontrolcenter.core.operator.OwnerResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/*
 * Scriptable stand-ins for the on-phone ports (`core.localbrain`): an engine host that "starts",
 * fails in each typed way and reports slot states; a model store with a download a test walks
 * step by step; an on-phone team that follows the real rules. For view-model tests of the
 * "On this phone" screen and for tests of the ON_DEVICE provider. Nothing here loads a model,
 * opens a socket or touches a file.
 */

/** Sample catalogue entries, installed files and results, with the shapes of the real ones. */
object LocalBrainSamples {
    val workerEntry = LocalModelCatalogEntry(
        id = LocalModelId("sample-worker"),
        title = "Sample worker",
        description = "Does the work: reads, writes and uses tools.",
        suggestedRole = OnPhoneRole.WORKER,
        fileName = "sample-worker.gguf",
        sizeBytes = 2_740_937_888,
        sha256 = "0f".repeat(32),
        url = "https://models.example/sample-worker.gguf",
        licenceName = "Apache-2.0",
        settings = LocalModelSettings(contextWindow = 16_384, answerCap = 2_048, windowMarginPercent = 20),
    )

    val checkerEntry = LocalModelCatalogEntry(
        id = LocalModelId("sample-checker"),
        title = "Sample checker",
        description = "Checks the worker's results.",
        suggestedRole = OnPhoneRole.CHECKER,
        fileName = "sample-checker.gguf",
        sizeBytes = 5_154_941_280,
        sha256 = "c3".repeat(32),
        url = "https://models.example/sample-checker.gguf",
        licenceName = "Apache-2.0",
        settings = LocalModelSettings(contextWindow = 8_192, answerCap = 2_048, windowMarginPercent = 10),
    )

    /** A bigger file the app's makers did not test with the agents' tools. */
    val biggerEntry = LocalModelCatalogEntry(
        id = LocalModelId("sample-bigger"),
        title = "Sample bigger",
        description = "A bigger worker.",
        suggestedRole = null,
        fileName = "sample-bigger.gguf",
        sizeBytes = 5_680_522_464,
        sha256 = "9a".repeat(32),
        url = "https://models.example/sample-bigger.gguf",
        licenceName = "Apache-2.0",
        scoredByUs = false,
        settings = LocalModelSettings(contextWindow = 16_384, answerCap = 2_048, windowMarginPercent = 20),
        note = "Runs one at a time.",
    )

    val catalogue: List<LocalModelCatalogEntry> = listOf(workerEntry, checkerEntry, biggerEntry)

    /** [entry] as an installed file. */
    fun installed(entry: LocalModelCatalogEntry, installedAt: Long = 1_000): InstalledLocalModel = InstalledLocalModel(
        id = entry.id, title = entry.title, fileName = entry.fileName, path = "$MODELS_FOLDER/${entry.fileName}", sizeBytes = entry.sizeBytes,
        sha256 = entry.sha256, origin = LocalModelOrigin.CATALOGUE, settings = entry.settings, scoredByUs = entry.scoredByUs,
        licenceName = entry.licenceName, installedAt = installedAt,
        moreFiles = entry.moreFiles.map { LocalModelFile(it.fileName, it.sizeBytes, it.sha256) },
    )

    val worker: InstalledLocalModel = installed(workerEntry)
    val checker: InstalledLocalModel = installed(checkerEntry, installedAt = 2_000)

    /** The result of a test in which everything worked, with plausible numbers for a phone. */
    fun workingProbe(spec: BrainSpec, at: Long = 0): BrainProbeResult = BrainProbeResult(
        spec = spec, at = at, loaded = true, answered = true, usedTool = true, loadMillis = 4_200,
        reading = BrainSpeed(tokens = 420, millis = 6_000), writing = BrainSpeed(tokens = 96, millis = 12_000),
        processMemoryBytes = 3_400_000_000, freeMemoryBytes = 6_100_000_000, totalMemoryBytes = 15_800_000_000,
        processorFeatures = "system_info: n_threads = 6 | NEON = 1 | DOTPROD = 1", heat = PhoneHeat.NORMAL, threads = 6,
        channel = BrainChannel.SOCKET_FILE, engineLog = listOf("main: model loaded"),
    )

    const val MODELS_FOLDER: String = "/fake/brain/models"
}

/** A lease of [FakeLocalBrainHost]: a test reads [isClosed] and can end the engine under it with [FakeLocalBrainHost.kill]. */
class FakeBrainLease internal constructor(
    override val spec: BrainSpec,
    override val endpoint: BrainEndpoint,
    private val onClose: (FakeBrainLease) -> Unit,
) : BrainLease {
    internal val stop = MutableStateFlow<BrainStopped?>(null)
    private val closed = AtomicBoolean(false)

    override val stopped: StateFlow<BrainStopped?> = stop.asStateFlow()

    val isClosed: Boolean get() = closed.get()

    override fun close() {
        if (closed.compareAndSet(false, true)) onClose(this)
    }
}

/**
 * [LocalBrainHost] a test scripts. It keeps the host's rules: one lease at a time, in the order asked
 * ([acquire] and [probe] wait their turn); an engine is reused only for an equal spec; two slots, the
 * one not used longest gives way to a third model.
 *
 * Scripting: [ready]; [startFailures] (one per start, taken in order); [loadMillis] and [holdLoading]
 * to see an engine loading; [endpoint] to point leases at a test's own server; [kill] to end an engine
 * as the phone would; [probeResult] and [holdProbe] for "Test this model". What was asked is in
 * [acquired], [starts], [stopCalls] and [probes].
 *
 * @param now the time written into slot states and stops.
 */
class FakeLocalBrainHost(private val now: () -> Long = { 0L }) : LocalBrainHost {
    private class Engine(val slot: Int, val spec: BrainSpec, var phase: BrainPhase, var stopped: BrainStopped? = null, var since: Long, var lastUsed: Long = 0)

    private val lock = Any()
    private val engines = LinkedHashMap<Int, Engine>()
    private val turn = Mutex()
    private var uses = 0L
    private var stopAlls = 0
    private val slotStates = MutableStateFlow<List<BrainSlotState>>(emptyList())

    /** What the host decided by itself; a test sets it. */
    val noticeSet = MutableStateFlow<Set<BrainNotice>>(emptySet())

    override val slots: StateFlow<List<BrainSlotState>> = slotStates.asStateFlow()
    override val notices: StateFlow<Set<BrainNotice>> = noticeSet.asStateFlow()

    /** What [readiness] answers; while it is not [BrainReadiness.Ready] every start fails with [BrainStartFailure.UNAVAILABLE]. */
    @Volatile var ready: BrainReadiness = BrainReadiness.Ready

    /** The next starts fail with these, one each, in order; when empty a start works. */
    val startFailures = ConcurrentLinkedQueue<BrainStartFailure>()

    /** How long a start takes (a `delay`, so virtual time in a test). A reused engine takes none. */
    @Volatile var loadMillis: Long = 0

    /** While set, a start stays [BrainPhase.LOADING] until it is completed. */
    @Volatile var holdLoading: CompletableDeferred<Unit>? = null

    /** The endpoint of a lease; a provider test points it at its own local server. */
    @Volatile var endpoint: (BrainSpec) -> BrainEndpoint = { BrainEndpoint.UnixSocket("/fake/brain/${it.modelId.value}.sock") }

    /** Memory a loaded engine reports in its slot. */
    @Volatile var processMemoryBytes: Long? = null

    /** Whether a started engine reports safe mode in its slot. */
    @Volatile var safeMode: Boolean = false

    /** What [probe] answers. */
    @Volatile var probeResult: (BrainSpec) -> BrainProbeResult = { LocalBrainSamples.workingProbe(it, now()) }

    /** While set, [probe] waits for it before answering, holding its turn. */
    @Volatile var holdProbe: CompletableDeferred<Unit>? = null

    /** Every [acquire], answered or not. */
    val acquired = CopyOnWriteArrayList<BrainSpec>()

    /** Every engine start (not the reuses). */
    val starts = CopyOnWriteArrayList<BrainSpec>()

    /** Every [stop], and "*" for a [stopAll]. */
    val stopCalls = CopyOnWriteArrayList<String>()

    /** Every [probe]. */
    val probes = CopyOnWriteArrayList<BrainSpec>()

    private val leases = CopyOnWriteArrayList<FakeBrainLease>()

    /** The leases that are open now: at most one. */
    val openLeases: List<FakeBrainLease> get() = leases.filter { !it.isClosed }

    override suspend fun readiness(): BrainReadiness = ready

    override suspend fun acquire(spec: BrainSpec): BrainLease {
        acquired += spec
        if (ready != BrainReadiness.Ready) throw BrainStartException(BrainStartFailure.UNAVAILABLE)
        val asked = synchronized(lock) { stopAlls }
        turn.lock()
        try {
            if (synchronized(lock) { stopAlls } != asked) throw BrainStartException(BrainStartFailure.STOPPED_BY_OWNER)
            val engine = running(spec) ?: start(spec, asked)
            val lease = FakeBrainLease(spec, endpoint(spec)) { closed -> release(closed) }
            synchronized(lock) {
                // Ended between being ready and being handed out.
                engine.stopped?.let { throw BrainStartException(BrainStartFailure.STOPPED_WHILE_LOADING, it) }
                engine.phase = BrainPhase.BUSY
                engine.since = now()
                engine.lastUsed = ++uses
                leases += lease
                publish()
            }
            return lease
        } catch (failure: Throwable) {
            turn.unlock()
            throw failure
        }
    }

    private fun running(spec: BrainSpec): Engine? = synchronized(lock) {
        engines.values.firstOrNull { it.spec == spec && it.stopped == null && it.phase != BrainPhase.LOADING }
    }

    private suspend fun start(spec: BrainSpec, asked: Int): Engine {
        starts += spec
        val engine = synchronized(lock) {
            // The model's own slot, else a free one, else the slot not used longest (its engine gives way, as in a swap).
            val slot = engines.values.firstOrNull { it.spec.modelId == spec.modelId }?.slot
                ?: (0 until SLOTS).firstOrNull { it !in engines }
                ?: engines.values.minBy { it.lastUsed }.slot
            Engine(slot, spec, BrainPhase.LOADING, since = now()).also {
                engines[slot] = it
                publish()
            }
        }
        startFailures.poll()?.let { failure -> throw refuse(engine, failure) }
        if (loadMillis > 0) delay(loadMillis)
        holdLoading?.await()
        synchronized(lock) {
            if (stopAlls != asked) throw refuse(engine, BrainStartFailure.STOPPED_BY_OWNER)
            // Ended by the test while it loaded.
            engine.stopped?.let { throw BrainStartException(BrainStartFailure.STOPPED_WHILE_LOADING, it) }
            engine.phase = BrainPhase.READY
            engine.since = now()
            publish()
        }
        return engine
    }

    /** Marks [engine] stopped for [failure] and returns the exception a start throws for it. */
    private fun refuse(engine: Engine, failure: BrainStartFailure): BrainStartException {
        val why = when (failure) {
            BrainStartFailure.STOPPED_WHILE_LOADING -> BrainStop.CRASHED_WHILE_LOADING
            BrainStartFailure.COULD_NOT_CONNECT -> BrainStop.COULD_NOT_CONNECT
            BrainStartFailure.STOPPED_BY_OWNER -> BrainStop.ASKED
            BrainStartFailure.NOT_ENOUGH_MEMORY -> BrainStop.LOW_MEMORY
            BrainStartFailure.UNAVAILABLE, BrainStartFailure.FILE_MISSING, BrainStartFailure.START_REFUSED -> BrainStop.START_REFUSED
        }
        val stopped = BrainStopped(why, now())
        synchronized(lock) {
            engine.phase = BrainPhase.STOPPED
            engine.stopped = stopped
            engine.since = now()
            publish()
        }
        return BrainStartException(failure, stopped)
    }

    private fun release(lease: FakeBrainLease) {
        synchronized(lock) {
            engines.values.firstOrNull { it.spec == lease.spec && it.phase == BrainPhase.BUSY }?.let {
                it.phase = BrainPhase.READY
                it.since = now()
            }
            publish()
        }
        turn.unlock()
    }

    override suspend fun stop(modelId: LocalModelId) {
        stopCalls += modelId.value
        end(modelId, BrainStopped(BrainStop.ASKED, now()))
    }

    override suspend fun stopAll() {
        stopCalls += "*"
        val running = synchronized(lock) {
            stopAlls++
            engines.values.map { it.spec.modelId }
        }
        running.forEach { end(it, BrainStopped(BrainStop.ASKED, now())) }
    }

    /**
     * Ends the engine of [modelId] as the phone or a fault would, with [why]: its slot shows it, an open lease on it
     * sees it in [BrainLease.stopped], and a start still loading fails with [BrainStartFailure.STOPPED_WHILE_LOADING].
     */
    fun kill(modelId: LocalModelId, why: BrainStop, detail: String? = null) = end(modelId, BrainStopped(why, now(), detail))

    private fun end(modelId: LocalModelId, stopped: BrainStopped) {
        synchronized(lock) {
            val engine = engines.values.firstOrNull { it.spec.modelId == modelId && it.stopped == null } ?: return
            engine.phase = BrainPhase.STOPPED
            engine.stopped = stopped
            engine.since = now()
            leases.filter { !it.isClosed && it.spec.modelId == modelId }.forEach { it.stop.value = stopped }
            publish()
        }
    }

    override suspend fun probe(spec: BrainSpec): BrainProbeResult {
        probes += spec
        if (ready != BrainReadiness.Ready) return BrainProbeResult.notStarted(spec, BrainStartFailure.UNAVAILABLE, at = now())
        turn.lock()
        try {
            holdProbe?.await()
            return probeResult(spec)
        } finally {
            turn.unlock()
        }
    }

    private fun publish() {
        slotStates.value = engines.values.sortedBy { it.slot }.map { engine ->
            BrainSlotState(
                slot = engine.slot, modelId = engine.spec.modelId, phase = engine.phase, stopped = engine.stopped,
                processMemoryBytes = processMemoryBytes.takeIf { engine.phase == BrainPhase.READY || engine.phase == BrainPhase.BUSY },
                since = engine.since, safeMode = safeMode,
            )
        }
    }

    private companion object {
        const val SLOTS = 2
    }
}

/**
 * [LocalModelStore] a test scripts. A start, a resume or the copy of an added file answers as the real
 * store would (already installed, not enough room, on mobile data) or with [nextStart]; the transfer
 * then moves only when the test says so: [waitFor], [progress], [verifying], [finish], [fail], or
 * [completeDownload] for the whole walk. What was asked is in [started], [imported] and [deleted].
 *
 * @param catalogue what the store offers.
 * @param installed the files on the phone at the start.
 */
class FakeLocalModelStore(
    override val catalogue: List<LocalModelCatalogEntry> = LocalBrainSamples.catalogue,
    installed: List<InstalledLocalModel> = emptyList(),
    private val now: () -> Long = { 0L },
) : LocalModelStore {
    private val installedState = MutableStateFlow(installed)
    private val downloadState = MutableStateFlow<Map<LocalModelId, LocalModelDownload>>(emptyMap())

    /** The names of added files that are still being copied, by the id the store gave each. */
    private val pendingImports = HashMap<LocalModelId, String>()

    override val downloads: StateFlow<Map<LocalModelId, LocalModelDownload>> = downloadState.asStateFlow()

    /** While set, reads of the installed files wait for it: storage that has not answered yet. */
    @Volatile var holdReads: CompletableDeferred<Unit>? = null

    /** What the next start, resume or added file answers instead of starting; used once. */
    @Volatile var nextStart: LocalModelStart? = null

    /** The phone is on mobile data: a start that does not allow it answers [LocalModelStart.OnMobileData]. */
    @Volatile var onMobileData: Boolean = false

    /** Free room on the phone. */
    @Volatile var freeBytes: Long = 64L * 1024 * 1024 * 1024

    /** The size of a file the owner adds. */
    @Volatile var importedSizeBytes: Long = 1_500_000_000

    /** What [verify] finds for an installed file. */
    @Volatile var fileCheck: LocalModelFileCheck = LocalModelFileCheck.INTACT

    /** Every transfer that really started or went on, in order. */
    val started = CopyOnWriteArrayList<LocalModelId>()

    /** Every address given to [importFile]. */
    val imported = CopyOnWriteArrayList<String>()

    /** Every file [delete] removed. */
    val deleted = CopyOnWriteArrayList<LocalModelId>()

    override fun observeInstalled(): Flow<List<InstalledLocalModel>> = flow {
        holdReads?.await()
        emitAll(installedState)
    }

    override suspend fun installed(): List<InstalledLocalModel> {
        holdReads?.await()
        return installedState.value
    }

    /** Puts a file on the phone without a download. */
    fun install(model: InstalledLocalModel) = installedState.update { all -> all.filter { it.id != model.id } + model }

    /** Puts a catalogue file on the phone without a download. */
    fun install(entry: LocalModelCatalogEntry): InstalledLocalModel = LocalBrainSamples.installed(entry, now()).also(::install)

    override suspend fun startDownload(id: LocalModelId, allowMobileData: Boolean): LocalModelStart {
        scripted()?.let { return it }
        val entry = catalogue.firstOrNull { it.id == id } ?: return LocalModelStart.Refused("That model is not offered.")
        installedState.value.firstOrNull { it.id == id }?.let { return LocalModelStart.AlreadyInstalled(it) }
        if (downloadState.value[id]?.isActive == true) return LocalModelStart.Started(id)
        check(entry.totalBytes, allowMobileData)?.let { return it }
        started += id
        set(LocalModelDownload.Waiting(id, bytesTotal = entry.totalBytes))
        return LocalModelStart.Started(id)
    }

    override suspend fun pauseDownload(id: LocalModelId) {
        val current = downloadState.value[id] ?: return
        val (done, total) = bytesOf(current)
        if (current.isActive && current !is LocalModelDownload.Verifying) set(LocalModelDownload.Paused(id, done, total, current.fromThisPhone))
    }

    override suspend fun resumeDownload(id: LocalModelId, allowMobileData: Boolean): LocalModelStart {
        scripted()?.let { return it }
        val current = downloadState.value[id]
        val resumable = current is LocalModelDownload.Paused || (current is LocalModelDownload.Failed && current.resumable)
        if (current == null || !resumable) return startDownload(id, allowMobileData)
        val (done, total) = bytesOf(current)
        check(total - done, allowMobileData)?.let { return it }
        started += id
        set(LocalModelDownload.Waiting(id, bytesDone = done, bytesTotal = total, fromThisPhone = current.fromThisPhone))
        return LocalModelStart.Started(id)
    }

    override suspend fun cancelDownload(id: LocalModelId) {
        val current = downloadState.value[id] ?: return
        if (current is LocalModelDownload.Done || current is LocalModelDownload.Cancelled) return
        pendingImports.remove(id)
        set(LocalModelDownload.Cancelled(id, current.fromThisPhone))
    }

    override suspend fun dismiss(id: LocalModelId) {
        if (downloadState.value[id]?.isActive == false) downloadState.update { it - id }
    }

    override suspend fun importFile(contentUri: String): LocalModelStart {
        imported += contentUri
        scripted()?.let { return it }
        val name = contentUri.substringAfterLast('/').substringAfterLast("%2F").ifEmpty { "model.gguf" }
        val taken = installedState.value.map { it.id }.toSet() + downloadState.value.keys + catalogue.map { it.id }
        val base = LocalModelId.forFile(name)
        val id = generateSequence(1) { it + 1 }.map { if (it == 1) base else LocalModelId("${base.value}-$it") }.first { it !in taken }
        if (freeBytes < importedSizeBytes + LocalModelStore.SPARE_BYTES) {
            return LocalModelStart.NotEnoughSpace(importedSizeBytes + LocalModelStore.SPARE_BYTES, freeBytes)
        }
        pendingImports[id] = name
        started += id
        set(LocalModelDownload.Waiting(id, bytesTotal = importedSizeBytes, fromThisPhone = true))
        return LocalModelStart.Started(id)
    }

    override suspend fun delete(id: LocalModelId): Boolean {
        val had = installedState.value.any { it.id == id } || id in downloadState.value
        installedState.update { all -> all.filter { it.id != id } }
        downloadState.update { it - id }
        pendingImports.remove(id)
        if (had) deleted += id
        return had
    }

    override suspend fun verify(id: LocalModelId): LocalModelFileCheck =
        if (installedState.value.any { it.id == id }) fileCheck else LocalModelFileCheck.MISSING

    override suspend fun storage(): LocalModelStorage = LocalModelStorage(
        usedBytes = installedState.value.sumOf { it.totalBytes } + downloadState.value.values.sumOf { if (it is LocalModelDownload.Done) 0 else bytesOf(it).first },
        freeBytes = freeBytes,
    )

    // --- what a test does to a transfer under way ---

    /** The transfer waits, for [why]. */
    fun waitFor(id: LocalModelId, why: LocalModelWait) {
        val current = underWay(id)
        val (done, total) = bytesOf(current)
        set(LocalModelDownload.Waiting(id, why, done, total, current.fromThisPhone))
    }

    /** [bytesDone] of the file have arrived. */
    fun progress(id: LocalModelId, bytesDone: Long, bytesPerSecond: Long? = null) {
        val current = underWay(id)
        set(LocalModelDownload.Running(id, bytesDone, bytesOf(current).second, bytesPerSecond, current.fromThisPhone))
    }

    /** Every byte is here; the checksum is being worked out. */
    fun verifying(id: LocalModelId) {
        val current = underWay(id)
        set(LocalModelDownload.Verifying(id, bytesOf(current).second, current.fromThisPhone))
    }

    /** The file is on the phone and offered. */
    fun finish(id: LocalModelId): InstalledLocalModel {
        val current = underWay(id)
        val entry = catalogue.firstOrNull { it.id == id }
        val model = if (entry != null) {
            LocalBrainSamples.installed(entry, now())
        } else {
            val name = checkNotNull(pendingImports.remove(id)) { "$id is neither offered nor being added" }
            InstalledLocalModel(
                id = id, title = name.substringBeforeLast('.'), fileName = name, path = "${LocalBrainSamples.MODELS_FOLDER}/$name",
                sizeBytes = bytesOf(current).second, sha256 = "ad".repeat(32), origin = LocalModelOrigin.ADDED_BY_OWNER,
                scoredByUs = false, installedAt = now(),
            )
        }
        install(model)
        set(LocalModelDownload.Done(id, model, current.fromThisPhone))
        return model
    }

    /** The transfer stops with [why]. */
    fun fail(id: LocalModelId, why: LocalModelFailure, resumable: Boolean = why != LocalModelFailure.WRONG_FILE, detail: String? = null) {
        val current = underWay(id)
        val (done, total) = bytesOf(current)
        set(LocalModelDownload.Failed(id, why, if (resumable) done else 0, total, resumable, detail, current.fromThisPhone))
    }

    /** Walks a started transfer to its end: a third, two thirds, all of it, the check, done. Each step is a state a collector sees. */
    fun completeDownload(id: LocalModelId): InstalledLocalModel {
        val total = bytesOf(underWay(id)).second
        progress(id, total / 3)
        progress(id, total / 3 * 2)
        progress(id, total)
        verifying(id)
        return finish(id)
    }

    private fun scripted(): LocalModelStart? = nextStart?.also { nextStart = null }

    private fun check(bytesNeeded: Long, allowMobileData: Boolean): LocalModelStart? {
        val needed = bytesNeeded + LocalModelStore.SPARE_BYTES
        if (freeBytes < needed) return LocalModelStart.NotEnoughSpace(needed, freeBytes)
        if (onMobileData && !allowMobileData) return LocalModelStart.OnMobileData(bytesNeeded)
        return null
    }

    private fun underWay(id: LocalModelId): LocalModelDownload = checkNotNull(downloadState.value[id]) { "nothing was started for $id" }

    private fun set(download: LocalModelDownload) = downloadState.update { it + (download.id to download) }

    /** Bytes that arrived and bytes of the whole file. */
    private fun bytesOf(download: LocalModelDownload): Pair<Long, Long> = when (download) {
        is LocalModelDownload.Waiting -> download.bytesDone to download.bytesTotal
        is LocalModelDownload.Running -> download.bytesDone to download.bytesTotal
        is LocalModelDownload.Verifying -> download.bytesTotal to download.bytesTotal
        is LocalModelDownload.Done -> download.model.totalBytes to download.model.totalBytes
        is LocalModelDownload.Failed -> download.bytesDone to download.bytesTotal
        is LocalModelDownload.Paused -> download.bytesDone to download.bytesTotal
        is LocalModelDownload.Cancelled -> 0L to 0L
    }
}

/**
 * [OnPhoneTeam] that follows the real rules ([OnPhoneTeamRules]) without a registry or an agent
 * manager: it keeps the team in memory, works the assignments out over [agents] (which it updates,
 * so a second call sees the first one's effect) and records them in [assignments].
 *
 * @param models which files are on the phone; null accepts every id as installed.
 */
class FakeOnPhoneTeam(
    private val models: InstalledLocalModels? = null,
    initial: OnPhoneTeamState = OnPhoneTeamState(),
) : OnPhoneTeam {
    /** The stored team; a test may set it. */
    val current = MutableStateFlow(initial)

    override val state: Flow<OnPhoneTeamState> = current

    /** The agents the rules run over. Empty: the choices still work, nothing is assigned. */
    @Volatile var agents: List<AgentProfile> = emptyList()

    /** The models the registry holds, for going back; null: every model still exists. */
    @Volatile var registered: Set<ModelId>? = null

    /** When set, the next call is refused with this sentence; used once. */
    @Volatile var refuseNext: String? = null

    /** Every call, in words: "setRole WORKER sample-worker", "use", "goBack". */
    val calls = CopyOnWriteArrayList<String>()

    /** Every assignment the calls worked out, in order. */
    val assignments = CopyOnWriteArrayList<OnPhoneAssignment>()

    override suspend fun setRole(role: OnPhoneRole, id: LocalModelId?): OwnerResult<OnPhoneTeamState> {
        calls += "setRole $role ${id?.value ?: "none"}"
        refusal()?.let { return it }
        val installed = installedIds(listOfNotNull(id))
        val chosen = when (val result = OnPhoneTeamRules.setRole(current.value, role, id, installed)) {
            is OwnerResult.Refused -> return result
            is OwnerResult.Done -> result.value
        }
        current.value = chosen
        // A team in use gives the new model to its agents at once.
        if (chosen.inUse) (OnPhoneTeamRules.use(chosen, agents, installed) as? OwnerResult.Done)?.let { apply(it.value) }
        return OwnerResult.Done(current.value)
    }

    override suspend fun use(): OwnerResult<OnPhoneTeamChange> {
        calls += "use"
        refusal()?.let { return it }
        return when (val plan = OnPhoneTeamRules.use(current.value, agents, installedIds(emptyList()))) {
            is OwnerResult.Refused -> plan
            is OwnerResult.Done -> OwnerResult.Done(apply(plan.value))
        }
    }

    override suspend fun goBack(): OwnerResult<OnPhoneTeamChange> {
        calls += "goBack"
        refusal()?.let { return it }
        val state = current.value
        val exists = registered ?: (state.before.flatMap { listOfNotNull(it.modelId) + it.fallbackModelIds } + agents.mapNotNull { it.modelId }).toSet()
        return when (val plan = OnPhoneTeamRules.goBack(state, agents, exists)) {
            is OwnerResult.Refused -> plan
            is OwnerResult.Done -> OwnerResult.Done(apply(plan.value))
        }
    }

    private fun apply(plan: OnPhoneTeamPlan): OnPhoneTeamChange {
        val changes = plan.assignments.associateBy { it.agentId }
        agents = agents.map { agent -> changes[agent.id]?.let { agent.copy(modelId = it.modelId, fallbackModelIds = it.fallbackModelIds) } ?: agent }
        assignments += plan.assignments
        current.value = plan.state
        return plan.toChange()
    }

    private fun refusal(): OwnerResult.Refused? = refuseNext?.let {
        refuseNext = null
        OwnerResult.Refused(it)
    }

    private suspend fun installedIds(extra: List<LocalModelId>): Set<LocalModelId> =
        models?.installed()?.map { it.id }?.toSet() ?: (listOfNotNull(current.value.worker, current.value.checker) + extra).toSet()

    /** The registry id the team gives agents for [id]. */
    fun modelIdOf(id: LocalModelId): ModelId = OnPhoneModels.modelId(id)
}
