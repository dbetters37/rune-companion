package com.aicontrolcenter.device.brain

import com.aicontrolcenter.core.localbrain.InstalledLocalModel
import com.aicontrolcenter.core.localbrain.LocalModelCatalogEntry
import com.aicontrolcenter.core.localbrain.LocalModelDownload
import com.aicontrolcenter.core.localbrain.LocalModelFailure
import com.aicontrolcenter.core.localbrain.LocalModelFile
import com.aicontrolcenter.core.localbrain.LocalModelFileCheck
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.LocalModelOrigin
import com.aicontrolcenter.core.localbrain.LocalModelSettings
import com.aicontrolcenter.core.localbrain.LocalModelStart
import com.aicontrolcenter.core.localbrain.LocalModelStorage
import com.aicontrolcenter.core.localbrain.LocalModelStore
import com.aicontrolcenter.core.localbrain.LocalModelWait
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * The model files of "On this phone" on Android ([LocalModelStore]): the app's own downloader, not Android's
 * DownloadManager. DownloadManager cannot write into the app's internal storage (it would land in shared storage and
 * have to be copied, needing the room twice), and its resume and errors cannot be tested here; this transfer runs in
 * the app's own process, so it lives as long as that process does: the app's foreground service keeps the process
 * running while a download is active ([downloads] says when), and [holds] keeps the processor awake with the screen off.
 *
 * How a download goes:
 *  - One at a time, in the order asked; the others wait ([LocalModelWait.QUEUED]).
 *  - Bytes go into `partial/<id>.part` beside a small record of the transfer. After a break (a lost connection, the
 *    owner's Pause, the phone ending the app's process) it goes on from the bytes on disk with an HTTP Range request;
 *    the bytes already there are read once more to carry on the checksum. A server that ignores the range sends the
 *    whole file again, which is then started over.
 *  - The pinned address answers with redirects to the file host: they are followed (never from https to plain http).
 *  - A lost connection is tried again by itself (waits of [Timing.retryDelaysMs]); while there is no connection, or only
 *    mobile data the owner did not allow, it waits for one ([LocalModelWait.NETWORK], [LocalModelWait.WIFI]).
 *  - Every byte is here: the SHA-256 is compared with the catalogue's. Only on a match is the file moved to its place
 *    and listed as installed; otherwise it is deleted ([LocalModelFailure.WRONG_FILE]).
 *  - A model made of several files ([LocalModelCatalogEntry.moreFiles]) is fetched one file after the other, each into
 *    its own `.part` file and checked against its own checksum; a file that matched is moved to its place at once (under
 *    its own name: the engine finds the others beside the first by name), so a break never costs a finished file. The
 *    model is listed as installed when the last file matched. Progress and the room check count every file together.
 *  - After a start of the app, a transfer that was running when the process ended goes on by itself; one the owner
 *    paused shows as paused.
 *
 * Files live in [folder] (the app's no-backup storage): the model files, `models.json` (what is installed) and
 * `partial/`. Nothing here logs a byte of a file.
 */
class AndroidLocalModelStore(
    override val catalogue: List<LocalModelCatalogEntry>,
    private val folder: File,
    private val http: OkHttpClient,
    private val network: ModelNetwork,
    private val space: FreeSpace,
    private val picked: PickedFiles = PickedFiles.None,
    private val holds: TransferHolds = TransferHolds.None,
    /** Lives as long as the process: transfers run here. */
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = System::currentTimeMillis,
    private val timing: Timing = Timing(),
    /** Opens a `.part` file for appending; tests put a full disk here. */
    private val openPart: (File) -> OutputStream = { FileOutputStream(it, true) },
) : LocalModelStore {

    /** How long the store waits between tries, how often it looks at the connection and reports progress. */
    data class Timing(
        val retryDelaysMs: List<Long> = listOf(2_000, 5_000, 15_000, 30_000, 60_000, 120_000),
        val networkPollMs: Long = 3_000,
        val progressEveryMs: Long = 250,
        val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000 },
    )

    private val lock = Any()
    private val installedState = MutableStateFlow<List<InstalledLocalModel>?>(null)
    private val downloadState = MutableStateFlow<Map<LocalModelId, LocalModelDownload>>(emptyMap())
    private val jobs = HashMap<LocalModelId, Job>()

    /** One download at a time. */
    private val turn = Mutex()
    private val partDir = File(folder, "partial")
    private val indexFile = File(folder, ModelIndex.INDEX_FILE)

    private val loading = scope.async(io, start = CoroutineStart.LAZY) { load() }

    override val downloads: StateFlow<Map<LocalModelId, LocalModelDownload>> = downloadState.asStateFlow()

    /** Reads storage now (off the main thread) and goes on with a transfer the phone interrupted. Safe to call again. */
    fun start() {
        loading.start()
    }

    private suspend fun ensureLoaded() {
        loading.await()
    }

    override fun observeInstalled(): Flow<List<InstalledLocalModel>> = flow {
        ensureLoaded()
        emitAll(installedState.filterNotNull())
    }

    override suspend fun installed(): List<InstalledLocalModel> {
        ensureLoaded()
        return installedState.value.orEmpty()
    }

    // --- downloads ---

    override suspend fun startDownload(id: LocalModelId, allowMobileData: Boolean): LocalModelStart {
        ensureLoaded()
        val entry = catalogue.firstOrNull { it.id == id } ?: return LocalModelStart.Refused("That model is not offered.")
        installedState.value.orEmpty().firstOrNull { it.id == id }?.let { return LocalModelStart.AlreadyInstalled(it) }
        val running = synchronized(lock) { jobs[id] }
        if (running != null) {
            val state = downloadState.value[id]
            if (state?.isActive == true) {
                // Waiting for Wi-Fi and now allowed mobile data: start it again with the allowance.
                val waitingForWifi = (state as? LocalModelDownload.Waiting)?.why == LocalModelWait.WIFI
                if (!(allowMobileData && waitingForWifi)) return LocalModelStart.Started(id)
                running.cancelAndJoin()
            } else {
                // It has just stopped (failed, paused) and is tidying up.
                running.join()
            }
        }
        val have = withContext(io) { arrived(entry) }
        val remaining = entry.totalBytes - have
        val needed = remaining + LocalModelStore.SPARE_BYTES
        val free = withContext(io) { folder.mkdirs(); space.freeBytes(folder) }
        if (free < needed) return LocalModelStart.NotEnoughSpace(needed, free)
        when (network.kind()) {
            ConnectionKind.NONE -> return LocalModelStart.NoNetwork
            ConnectionKind.METERED -> if (!allowMobileData) return LocalModelStart.OnMobileData(remaining)
            ConnectionKind.UNMETERED -> Unit
        }
        withContext(io) {
            partDir.mkdirs()
            ModelIndex.PartRecord(id, entry.totalBytes, running = true, allowMobileData = allowMobileData).write(recordFile(id))
        }
        launchTransfer(entry, allowMobileData, have)
        return LocalModelStart.Started(id)
    }

    override suspend fun resumeDownload(id: LocalModelId, allowMobileData: Boolean): LocalModelStart {
        ensureLoaded()
        val current = downloadState.value[id]
        if (current?.fromThisPhone == true) return LocalModelStart.Refused("Add the file again: a copy from this phone cannot go on where it stopped.")
        return startDownload(id, allowMobileData)
    }

    override suspend fun pauseDownload(id: LocalModelId) {
        ensureLoaded()
        val job = synchronized(lock) { jobs[id] } ?: return
        val current = downloadState.value[id]
        if (current?.fromThisPhone == true) return cancelDownload(id)
        job.cancelAndJoin()
        if (downloadState.value[id]?.isActive != true) return
        val entry = catalogue.firstOrNull { it.id == id }
        val total = entry?.totalBytes ?: 0
        val have = withContext(io) {
            ModelIndex.PartRecord(id, total, running = false, allowMobileData = false).write(recordFile(id))
            entry?.let(::arrived) ?: partFile(id, 0).length()
        }
        set(LocalModelDownload.Paused(id, have, total))
    }

    override suspend fun cancelDownload(id: LocalModelId) {
        ensureLoaded()
        val job = synchronized(lock) { jobs[id] }
        job?.cancelAndJoin()
        val current = downloadState.value[id]
        if (current is LocalModelDownload.Done || current is LocalModelDownload.Cancelled) return
        // With no transfer listed, files of a model made of several may still be here (a failed second file): remove them.
        if (current == null && !withContext(io) { leftOnDisk(id) }) return
        withContext(io) { deleteArrived(id) }
        set(LocalModelDownload.Cancelled(id, current?.fromThisPhone ?: false))
    }

    override suspend fun dismiss(id: LocalModelId) {
        downloadState.update { all -> if (all[id]?.isActive == false) all - id else all }
    }

    private fun launchTransfer(entry: LocalModelCatalogEntry, allowMobileData: Boolean, have: Long) {
        val id = entry.id
        set(LocalModelDownload.Waiting(id, LocalModelWait.QUEUED, have, entry.totalBytes))
        val job = scope.launch(io, start = CoroutineStart.LAZY) {
            try {
                turn.withLock { transfer(entry, allowMobileData) }
            } finally {
                val me = coroutineContext.job
                synchronized(lock) { if (jobs[id] === me) jobs.remove(id) }
            }
        }
        synchronized(lock) { jobs[id] = job }
        job.start()
    }

    private sealed interface Attempt {
        data object Installed : Attempt

        data class Retry(val progressed: Boolean, val detail: String, val server: Boolean = false) : Attempt

        data class Stop(val why: LocalModelFailure, val detail: String?, val resumable: Boolean) : Attempt
    }

    /**
     * The wake and Wi-Fi locks are held only while bytes are asked for or read ([attempt]): not while the download waits
     * for a connection or for Wi-Fi, nor during the pause before a try again, which can last long.
     */
    private suspend fun transfer(entry: LocalModelCatalogEntry, allowMobileData: Boolean) {
        var tries = 0
        while (true) {
            awaitConnection(entry, allowMobileData)
            when (val attempt = holds.hold().use { hold -> attempt(entry, hold) }) {
                Attempt.Installed -> return
                is Attempt.Stop -> return fail(entry, attempt.why, attempt.detail, attempt.resumable)
                is Attempt.Retry -> {
                    tries = if (attempt.progressed) 1 else tries + 1
                    if (tries > timing.retryDelaysMs.size) {
                        return fail(entry, if (attempt.server) LocalModelFailure.SERVER else LocalModelFailure.NO_NETWORK, attempt.detail, resumable = true)
                    }
                    set(LocalModelDownload.Waiting(entry.id, LocalModelWait.NETWORK, arrived(entry), entry.totalBytes))
                    delay(timing.retryDelaysMs[tries - 1])
                }
            }
        }
    }

    private suspend fun awaitConnection(entry: LocalModelCatalogEntry, allowMobileData: Boolean) {
        while (true) {
            val why = when (network.kind()) {
                ConnectionKind.UNMETERED -> return
                ConnectionKind.METERED -> if (allowMobileData) return else LocalModelWait.WIFI
                ConnectionKind.NONE -> LocalModelWait.NETWORK
            }
            set(LocalModelDownload.Waiting(entry.id, why, arrived(entry), entry.totalBytes))
            delay(timing.networkPollMs)
        }
    }

    /** Fetches the files of [entry] that are not here yet, in order; installs the model once the last one matched. */
    private suspend fun attempt(entry: LocalModelCatalogEntry, hold: TransferHolds.Handle): Attempt {
        val files = entry.files
        var before = 0L
        for ((index, file) in files.withIndex()) {
            if (!fileArrived(file)) {
                val outcome = attemptFile(entry, index, file, before, hold)
                if (outcome != null) return outcome
            }
            before += file.sizeBytes
        }
        return install(entry)
    }

    /**
     * Fetches file [index] of [entry] (from where its `.part` file stops), checks it and moves it to its place. Returns
     * null when it is in place, otherwise what to do. [before] is the size of the model's files before this one.
     */
    private suspend fun attemptFile(entry: LocalModelCatalogEntry, index: Int, file: LocalModelFile, before: Long, hold: TransferHolds.Handle): Attempt? {
        val id = entry.id
        val total = file.sizeBytes
        val all = entry.totalBytes
        val part = partFile(id, index)
        partDir.mkdirs()
        var have = if (part.isFile) part.length() else 0L
        if (have > total) {
            part.delete()
            have = 0
        }
        val digest = MessageDigest.getInstance("SHA-256")
        if (have > 0) hashInto(part, have, digest) { set(LocalModelDownload.Running(id, before + have, all)) }
        if (have == total) return finishFile(entry, index, file, digest)

        val request = Request.Builder().url(file.url!!)
            .header("Accept-Encoding", "identity")
            .apply { if (have > 0) header("Range", "bytes=$have-") }
            .build()
        val call = http.newCall(request)
        return coroutineScope {
            // The owner's Pause or Cancel ends a read that is waiting for the network.
            val watcher = launch { try { awaitCancellation() } finally { call.cancel() } }
            try {
                val response = try {
                    call.execute()
                } catch (e: IOException) {
                    coroutineContext.ensureActive()
                    return@coroutineScope Attempt.Retry(progressed = false, detail = "connection: ${e.javaClass.simpleName}")
                }
                response.use {
                    val code = response.code
                    when {
                        code == 206 -> {
                            val start = contentRangeStart(response.header("Content-Range"))
                            if (start != have) {
                                part.delete()
                                return@coroutineScope Attempt.Retry(progressed = false, detail = "the server sent another part than asked")
                            }
                        }
                        code == 200 -> if (have > 0) {
                            // The server ignored the range and sends the whole file: start over.
                            FileOutputStream(part, false).close()
                            have = 0
                            digest.reset()
                        }
                        code == 416 -> {
                            part.delete()
                            return@coroutineScope Attempt.Retry(progressed = false, detail = "HTTP 416", server = true)
                        }
                        code == 408 || code == 429 || code >= 500 -> return@coroutineScope Attempt.Retry(progressed = false, detail = "HTTP $code", server = true)
                        else -> return@coroutineScope Attempt.Stop(LocalModelFailure.SERVER, "HTTP $code", resumable = true)
                    }
                    val startHave = have
                    var lastReport = 0L
                    val started = timing.monotonicMs()
                    val out = try {
                        openPart(part)
                    } catch (e: IOException) {
                        return@coroutineScope Attempt.Stop(writeFailure(e), e.message, resumable = true)
                    }
                    out.use { sink ->
                        val input = response.body.byteStream()
                        val buffer = ByteArray(BUFFER_BYTES)
                        while (true) {
                            val read = try {
                                input.read(buffer)
                            } catch (e: IOException) {
                                coroutineContext.ensureActive()
                                return@coroutineScope Attempt.Retry(progressed = have > startHave, detail = "connection: ${e.javaClass.simpleName}")
                            }
                            if (read < 0) break
                            if (have + read > total) {
                                sink.close()
                                part.delete()
                                return@coroutineScope Attempt.Stop(LocalModelFailure.WRONG_FILE, "the server sent more bytes than the file has", resumable = false)
                            }
                            try {
                                sink.write(buffer, 0, read)
                            } catch (e: IOException) {
                                return@coroutineScope Attempt.Stop(writeFailure(e), e.message, resumable = true)
                            }
                            digest.update(buffer, 0, read)
                            have += read
                            val at = timing.monotonicMs()
                            if (at - lastReport >= timing.progressEveryMs || have == total) {
                                lastReport = at
                                val elapsed = at - started
                                val speed = if (elapsed >= 1_000) (have - startHave) * 1_000 / elapsed else null
                                set(LocalModelDownload.Running(id, before + have, all, speed))
                                hold.renew()
                            }
                            coroutineContext.ensureActive()
                        }
                    }
                    if (have < total) return@coroutineScope Attempt.Retry(progressed = have > startHave, detail = "the connection ended early")
                }
                finishFile(entry, index, file, digest)
            } finally {
                watcher.cancel()
            }
        }
    }

    /** Every byte of file [index] is here: compare its checksum, then move it to its place. Null when it is in place. */
    private fun finishFile(entry: LocalModelCatalogEntry, index: Int, file: LocalModelFile, digest: MessageDigest): Attempt? {
        val id = entry.id
        set(LocalModelDownload.Verifying(id, entry.totalBytes))
        val hex = digest.digest().toHex()
        if (hex != file.sha256) {
            partFile(id, index).delete()
            return Attempt.Stop(LocalModelFailure.WRONG_FILE, "sha256 of file ${index + 1}: $hex", resumable = false)
        }
        val target = File(folder, file.fileName)
        target.delete()
        if (!partFile(id, index).renameTo(target)) return Attempt.Stop(LocalModelFailure.STORAGE, "could not move the file into place", resumable = true)
        return null
    }

    /** Every file of [entry] matched and is in its place: list the model. */
    private fun install(entry: LocalModelCatalogEntry): Attempt {
        val model = installedOf(entry, now())
        install(model)
        recordFile(entry.id).delete()
        set(LocalModelDownload.Done(entry.id, model))
        return Attempt.Installed
    }

    private fun installedOf(entry: LocalModelCatalogEntry, at: Long): InstalledLocalModel = InstalledLocalModel(
        id = entry.id, title = entry.title, fileName = entry.fileName, path = File(folder, entry.fileName).absolutePath,
        sizeBytes = entry.sizeBytes, sha256 = entry.sha256, origin = LocalModelOrigin.CATALOGUE, settings = entry.settings,
        scoredByUs = entry.scoredByUs, licenceName = entry.licenceName, installedAt = at,
        moreFiles = entry.moreFiles.map { LocalModelFile(it.fileName, it.sizeBytes, it.sha256) },
    )

    /**
     * The transfer of [entry] stopped for [why]. A failure that cannot go on where it stopped has deleted the file it was
     * fetching already; a file of the model that matched before it stays in place, and then the record of the transfer is
     * kept too (as paused), so the model still shows what is on the phone after a restart and Cancel can remove it.
     */
    private suspend fun fail(entry: LocalModelCatalogEntry, why: LocalModelFailure, detail: String?, resumable: Boolean) {
        val id = entry.id
        val done = withContext(io) {
            if (!resumable) partFiles(id).forEach { it.delete() }
            if (resumable || entry.files.any(::fileArrived)) {
                ModelIndex.PartRecord(id, entry.totalBytes, running = false, allowMobileData = false).write(recordFile(id))
            } else {
                recordFile(id).delete()
            }
            arrived(entry)
        }
        set(LocalModelDownload.Failed(id, why, done, entry.totalBytes, resumable, detail))
    }

    private fun writeFailure(e: IOException): LocalModelFailure {
        val text = e.message.orEmpty()
        val full = "ENOSPC" in text || "No space" in text || runCatching { space.freeBytes(folder) < LOW_SPACE_BYTES }.getOrDefault(false)
        return if (full) LocalModelFailure.NO_SPACE else LocalModelFailure.STORAGE
    }

    // --- a file from this phone ---

    override suspend fun importFile(contentUri: String): LocalModelStart {
        ensureLoaded()
        val described = withContext(io) {
            try {
                picked.describe(contentUri)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                null
            }
        } ?: return LocalModelStart.Refused(LocalModelFailure.UNREADABLE.sentence)
        val (name, size) = described
        if (isOneOfSeveral(name)) return LocalModelStart.Refused(ONE_OF_SEVERAL)
        // A part of a split model says so in its header, also when it was renamed: the engine could not load it alone.
        val parts = withContext(io) {
            try {
                picked.open(contentUri).use { GgufHeader.splitCount(it) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                null // The copy finds out what is wrong and says so.
            }
        }
        if (parts != null && parts > 1) return LocalModelStart.Refused(ONE_OF_SEVERAL)
        if (size != null) {
            val needed = size + LocalModelStore.SPARE_BYTES
            val free = withContext(io) { folder.mkdirs(); space.freeBytes(folder) }
            if (free < needed) return LocalModelStart.NotEnoughSpace(needed, free)
        }
        val id = synchronized(lock) {
            val taken = installedState.value.orEmpty().map { it.id }.toSet() + downloadState.value.keys + catalogue.map { it.id } + jobs.keys
            val base = LocalModelId.forFile(name)
            generateSequence(1) { it + 1 }.map { if (it == 1) base else LocalModelId("${base.value.take(LocalModelId.MAX_LENGTH - 4)}-$it") }
                .first { it !in taken }
        }
        set(LocalModelDownload.Waiting(id, LocalModelWait.QUEUED, 0, size ?: 0, fromThisPhone = true))
        val job = scope.launch(io, start = CoroutineStart.LAZY) {
            try {
                copyPicked(id, contentUri, name, size)
            } finally {
                val me = coroutineContext.job
                synchronized(lock) { if (jobs[id] === me) jobs.remove(id) }
            }
        }
        synchronized(lock) { jobs[id] = job }
        job.start()
        return LocalModelStart.Started(id)
    }

    private suspend fun copyPicked(id: LocalModelId, contentUri: String, name: String, size: Long?) {
        partDir.mkdirs()
        val part = partFile(id, 0)
        val digest = MessageDigest.getInstance("SHA-256")
        var have = 0L

        fun failed(why: LocalModelFailure, detail: String?) {
            part.delete()
            set(LocalModelDownload.Failed(id, why, 0, size ?: 0, resumable = false, detail = detail, fromThisPhone = true))
        }

        val input: InputStream = try {
            picked.open(contentUri)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return failed(LocalModelFailure.UNREADABLE, e.javaClass.simpleName)
        }
        input.use { source ->
            val out = try {
                openPart(part)
            } catch (e: IOException) {
                return failed(writeFailure(e), e.message)
            }
            out.use { sink ->
                val buffer = ByteArray(BUFFER_BYTES)
                var lastReport = 0L
                while (true) {
                    val read = try {
                        source.read(buffer)
                    } catch (e: Exception) {
                        coroutineContext.ensureActive()
                        if (e is CancellationException) throw e
                        return failed(LocalModelFailure.UNREADABLE, e.javaClass.simpleName)
                    }
                    if (read < 0) break
                    if (have == 0L && !startsLikeModelFile(buffer, read)) return failed(LocalModelFailure.UNREADABLE, "not a model file")
                    try {
                        sink.write(buffer, 0, read)
                    } catch (e: IOException) {
                        return failed(writeFailure(e), e.message)
                    }
                    digest.update(buffer, 0, read)
                    have += read
                    val at = timing.monotonicMs()
                    if (at - lastReport >= timing.progressEveryMs) {
                        lastReport = at
                        set(LocalModelDownload.Running(id, have, size ?: 0, fromThisPhone = true))
                    }
                    coroutineContext.ensureActive()
                }
            }
        }
        if (have == 0L) return failed(LocalModelFailure.UNREADABLE, "empty file")
        if (size != null && have != size) return failed(LocalModelFailure.UNREADABLE, "the file changed while it was copied")
        set(LocalModelDownload.Verifying(id, have, fromThisPhone = true))
        val fileName = "${id.value}.gguf"
        val target = File(folder, fileName)
        target.delete()
        if (!part.renameTo(target)) return failed(LocalModelFailure.STORAGE, "could not move the file into place")
        val model = InstalledLocalModel(
            id = id, title = name.substringBeforeLast('.').ifBlank { name }, fileName = fileName, path = target.absolutePath,
            sizeBytes = have, sha256 = digest.digest().toHex(), origin = LocalModelOrigin.ADDED_BY_OWNER,
            settings = LocalModelSettings(), scoredByUs = false, licenceName = null, installedAt = now(),
        )
        install(model)
        set(LocalModelDownload.Done(id, model, fromThisPhone = true))
    }

    private fun startsLikeModelFile(buffer: ByteArray, read: Int): Boolean =
        read >= 4 && buffer[0] == 'G'.code.toByte() && buffer[1] == 'G'.code.toByte() && buffer[2] == 'U'.code.toByte() && buffer[3] == 'F'.code.toByte()

    // --- installed files ---

    override suspend fun delete(id: LocalModelId): Boolean {
        ensureLoaded()
        val job = synchronized(lock) { jobs[id] }
        job?.cancelAndJoin()
        val model = installedState.value.orEmpty().firstOrNull { it.id == id }
        val had = withContext(io) {
            var any = false
            if (model != null) {
                model.paths.forEach { File(it).delete() }
                any = true
            }
            if (leftOnDisk(id)) any = true
            deleteArrived(id)
            if (model != null) synchronized(lock) {
                val list = installedState.value.orEmpty().filter { it.id != id }
                ModelIndex.writeInstalled(indexFile, list)
                installedState.value = list
            }
            any
        }
        val hadEntry = downloadState.value.containsKey(id)
        downloadState.update { it - id }
        return had || hadEntry
    }

    override suspend fun verify(id: LocalModelId): LocalModelFileCheck {
        ensureLoaded()
        val model = installedState.value.orEmpty().firstOrNull { it.id == id } ?: return LocalModelFileCheck.MISSING
        return withContext(io) {
            val files = listOf(LocalModelFile(model.fileName, model.sizeBytes, model.sha256)) + model.moreFiles
            val checks = files.zip(model.paths).map { (expected, path) ->
                val file = File(path)
                when {
                    !file.isFile -> LocalModelFileCheck.MISSING
                    file.length() != expected.sizeBytes -> LocalModelFileCheck.DAMAGED
                    expected.sha256 == null -> LocalModelFileCheck.NOT_CHECKABLE
                    else -> {
                        val digest = MessageDigest.getInstance("SHA-256")
                        hashInto(file, file.length(), digest) {}
                        if (digest.digest().toHex() == expected.sha256) LocalModelFileCheck.INTACT else LocalModelFileCheck.DAMAGED
                    }
                }
            }
            // The worst of the files: one missing or damaged file makes the model unusable.
            listOf(LocalModelFileCheck.MISSING, LocalModelFileCheck.DAMAGED, LocalModelFileCheck.NOT_CHECKABLE).firstOrNull { it in checks }
                ?: LocalModelFileCheck.INTACT
        }
    }

    override suspend fun storage(): LocalModelStorage {
        ensureLoaded()
        return withContext(io) {
            val installed = installedState.value.orEmpty()
            val installedBytes = installed.sumOf { model -> model.paths.sumOf { File(it).length() } }
            val partialBytes = partDir.listFiles { f -> f.name.endsWith(ModelIndex.PART_SUFFIX) }?.sumOf { it.length() } ?: 0L
            // Files of a model made of several that matched while the others are still on their way.
            val waitingBytes = catalogue.filter { entry -> installed.none { it.id == entry.id } }
                .sumOf { entry -> entry.files.sumOf { File(folder, it.fileName).takeIf(File::isFile)?.length() ?: 0L } }
            LocalModelStorage(usedBytes = installedBytes + partialBytes + waitingBytes, freeBytes = runCatching { space.freeBytes(folder) }.getOrDefault(0L))
        }
    }

    private fun install(model: InstalledLocalModel) {
        synchronized(lock) {
            val list = installedState.value.orEmpty().filter { it.id != model.id } + model
            ModelIndex.writeInstalled(indexFile, list)
            installedState.value = list
        }
    }

    /** Reads what is on disk once: the installed files, and the transfers an earlier process left unfinished. */
    private fun load() {
        folder.mkdirs()
        partDir.mkdirs()
        val listed = ModelIndex.readInstalled(indexFile, folder, catalogue)
        // A model with a file that is gone or not whole any more is not offered.
        val present = listed.filter { model ->
            val sizes = listOf(model.sizeBytes) + model.moreFiles.map { it.sizeBytes }
            model.paths.zip(sizes).all { (path, size) -> File(path).length() == size }
        }
        // A catalogue file is moved to its place only after its checksum matched: a model whose files are all found there
        // but is not listed was checked, and the process ended before the list was written.
        val adopted = catalogue.filter { entry -> present.none { it.id == entry.id } && entry.files.all(::fileArrived) }
            .map { entry -> installedOf(entry, now()) }
        val installed = present + adopted
        if (installed.size != listed.size || adopted.isNotEmpty()) runCatching { ModelIndex.writeInstalled(indexFile, installed) }
        installedState.value = installed

        val records = partDir.listFiles { f -> f.name.endsWith(ModelIndex.RECORD_SUFFIX) }.orEmpty()
        val known = HashSet<String>()
        for (file in records) {
            val record = ModelIndex.PartRecord.read(file)
            val entry = record?.let { r -> catalogue.firstOrNull { it.id == r.id } }
            if (record == null || entry == null || installed.any { it.id == record.id }) {
                // A copy of a picked file cannot go on (the picker's permission ended with the process), nor can a
                // transfer of a model no longer offered or already installed.
                file.delete()
                record?.let { deletePartial(it.id) }
                continue
            }
            known += record.id.value
            val have = arrived(entry)
            if (record.running) {
                launchTransfer(entry, record.allowMobileData, have)
            } else {
                set(LocalModelDownload.Paused(record.id, have, entry.totalBytes))
            }
        }
        // Files of a model made of several that matched, with no record of the transfer (an earlier version deleted the
        // record when a later file failed its check): listed as paused, so the owner sees them and can go on or cancel.
        for (entry in catalogue) {
            if (entry.id.value in known || installed.any { it.id == entry.id } || entry.files.none(::fileArrived)) continue
            known += entry.id.value
            runCatching { ModelIndex.PartRecord(entry.id, entry.totalBytes, running = false, allowMobileData = false).write(recordFile(entry.id)) }
            set(LocalModelDownload.Paused(entry.id, arrived(entry), entry.totalBytes))
        }
        // Leftover pieces without a record.
        partDir.listFiles { f -> f.name.endsWith(ModelIndex.PART_SUFFIX) }.orEmpty()
            .filter { it.name.removeSuffix(ModelIndex.PART_SUFFIX).substringBefore(PART_INDEX_MARK) !in known }
            .forEach { it.delete() }
    }

    /** Deletes what is half-fetched of [id] and the record of its transfer. */
    private fun deletePartial(id: LocalModelId) {
        partFiles(id).forEach { it.delete() }
        recordFile(id).delete()
    }

    /** [deletePartial], and the files of a model made of several that matched while it is not installed. */
    private fun deleteArrived(id: LocalModelId) {
        deletePartial(id)
        val entry = catalogue.firstOrNull { it.id == id } ?: return
        if (installedState.value.orEmpty().any { it.id == id }) return
        entry.files.forEach { File(folder, it.fileName).delete() }
    }

    /** Something of [id] that is not installed is on the phone: half-fetched bytes, a record, or a file that matched. */
    private fun leftOnDisk(id: LocalModelId): Boolean {
        if (partFiles(id).isNotEmpty() || recordFile(id).exists()) return true
        if (installedState.value.orEmpty().any { it.id == id }) return false
        return catalogue.firstOrNull { it.id == id }?.files?.any(::fileArrived) == true
    }

    /** A file of a catalogue model that is in its place, whole: it matched its checksum before it was moved there. */
    private fun fileArrived(file: LocalModelFile): Boolean = File(folder, file.fileName).length() == file.sizeBytes

    /** The bytes of [entry] on the phone: its files in place and what arrived of the others. */
    private fun arrived(entry: LocalModelCatalogEntry): Long = entry.files.withIndex().sumOf { (index, file) ->
        if (fileArrived(file)) file.sizeBytes else partFile(entry.id, index).length().coerceAtMost(file.sizeBytes)
    }

    /**
     * Where file [index] of model [id] is fetched into: `<id>.part` for the first (or only) file, `<id>+2.part` for the
     * second. The mark cannot be part of an id.
     */
    private fun partFile(id: LocalModelId, index: Int): File =
        File(partDir, id.value + (if (index == 0) "" else "$PART_INDEX_MARK${index + 1}") + ModelIndex.PART_SUFFIX)

    private fun partFiles(id: LocalModelId): List<File> = partDir.listFiles { f ->
        f.name.endsWith(ModelIndex.PART_SUFFIX) && f.name.removeSuffix(ModelIndex.PART_SUFFIX).substringBefore(PART_INDEX_MARK) == id.value
    }.orEmpty().toList()

    private fun recordFile(id: LocalModelId): File = File(partDir, id.value + ModelIndex.RECORD_SUFFIX)

    private fun set(download: LocalModelDownload) = downloadState.update { it + (download.id to download) }

    private suspend fun hashInto(file: File, length: Long, digest: MessageDigest, onStart: () -> Unit) {
        onStart()
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            var left = length
            while (left > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (read < 0) break
                digest.update(buffer, 0, read)
                left -= read
                coroutineContext.ensureActive()
            }
        }
    }

    private companion object {
        const val BUFFER_BYTES = 256 * 1024
        const val LOW_SPACE_BYTES = 8L * 1024 * 1024
        const val PART_INDEX_MARK = '+'

        const val ONE_OF_SEVERAL = "This file is one part of a model made of several files. Only a model in a single file can be added from this phone."

        /** "name-00001-of-00002.gguf": one file of a model split in several, which the engine can load only beside the others. */
        private val SPLIT_NAME = Regex("""-(\d{5})-of-(\d{5})\.gguf$""", RegexOption.IGNORE_CASE)

        fun isOneOfSeveral(name: String): Boolean = SPLIT_NAME.find(name)?.groupValues?.get(2)?.toIntOrNull()?.let { it > 1 } == true

        fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

        /** The first byte of a `Content-Range: bytes 100-199/200` answer, or null when it cannot be read. */
        fun contentRangeStart(header: String?): Long? =
            header?.trim()?.removePrefix("bytes")?.trim()?.substringBefore('-')?.toLongOrNull()
    }
}
