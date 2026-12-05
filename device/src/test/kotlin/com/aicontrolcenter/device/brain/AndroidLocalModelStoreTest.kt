package com.aicontrolcenter.device.brain

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.core.localbrain.LocalModelCatalogEntry
import com.aicontrolcenter.core.localbrain.LocalModelDownload
import com.aicontrolcenter.core.localbrain.LocalModelFailure
import com.aicontrolcenter.core.localbrain.LocalModelFile
import com.aicontrolcenter.core.localbrain.LocalModelFileCheck
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.LocalModelOrigin
import com.aicontrolcenter.core.localbrain.LocalModelSettings
import com.aicontrolcenter.core.localbrain.LocalModelStart
import com.aicontrolcenter.core.localbrain.LocalModelStore
import com.aicontrolcenter.core.localbrain.LocalModelWait
import com.aicontrolcenter.core.localbrain.OnPhoneRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The real model store against a local HTTP server with Range support: redirects, a broken connection, a wrong
 * checksum, a full disk, a paused and resumed transfer, a second start after the process "died" in the middle, a
 * server that ignores the range, mobile data, the copy of a picked file, deleting.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class AndroidLocalModelStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private val content: ByteArray = "GGUF".toByteArray() + Random(7).nextBytes(3 * 1024 * 1024 + 123)
    private val server = RangeFileServer(content)
    private val scopes = ArrayList<CoroutineScope>()
    private val http = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).followSslRedirects(false).build()

    @Volatile private var connection = ConnectionKind.UNMETERED
    @Volatile private var free: Long = 100L * 1024 * 1024 * 1024
    private val timing = AndroidLocalModelStore.Timing(retryDelaysMs = listOf(30, 30, 30), networkPollMs = 20, progressEveryMs = 0)

    private val folder: File by lazy { temp.newFolder("models") }

    private fun entry(sha: String = sha256(content), url: String = server.redirectUrl) = LocalModelCatalogEntry(
        id = LocalModelId("test-worker"), title = "Test worker", description = "For tests.", suggestedRole = OnPhoneRole.WORKER,
        fileName = "test-worker.gguf", sizeBytes = content.size.toLong(), sha256 = sha, url = url, licenceName = "Apache 2.0",
        settings = LocalModelSettings(contextWindow = 16_384, windowMarginPercent = 20),
    )

    private fun store(
        catalogue: List<LocalModelCatalogEntry> = listOf(entry()),
        openPart: (File) -> OutputStream = { FileOutputStream(it, true) },
        picked: PickedFiles = PickedFiles.None,
    ): AndroidLocalModelStore {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        return AndroidLocalModelStore(
            catalogue = catalogue, folder = folder, http = http, network = { connection }, space = { free }, picked = picked,
            scope = scope, now = { 42L }, timing = timing, openPart = openPart,
        )
    }

    private val id = LocalModelId("test-worker")

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        server.close()
    }

    private fun run(block: suspend () -> Unit) = runBlocking { withTimeout(30_000) { block() } }

    private suspend fun AndroidLocalModelStore.until(what: (LocalModelDownload?) -> Boolean): LocalModelDownload? =
        downloads.first { what(it[id]) }[id]

    @Test
    fun `a download follows the redirect, checks the checksum and is listed, also for the next start of the app`() = run {
        val store = store()
        assertEquals(LocalModelStart.Started(id), store.startDownload(id))
        val done = assertIs<LocalModelDownload.Done>(store.until { it is LocalModelDownload.Done || it is LocalModelDownload.Failed })
        val model = done.model
        assertEquals(File(folder, "test-worker.gguf").absolutePath, model.path)
        assertTrue(File(model.path).readBytes().contentEquals(content))
        assertEquals(sha256(content), model.sha256)
        assertEquals(LocalModelOrigin.CATALOGUE, model.origin)
        assertEquals(16_384, model.settings.contextWindow)
        assertEquals(listOf("/redirect", "/file"), server.requests.map { it.path })
        assertEquals(listOf(model), store.installed())
        assertFalse(File(folder, "partial/test-worker.part").exists())
        // A second start of the app reads the list.
        val again = store()
        assertEquals(listOf(model.id), again.installed().map { it.id })
        assertIs<LocalModelStart.AlreadyInstalled>(again.startDownload(id))
        assertEquals(LocalModelFileCheck.INTACT, again.verify(id))
    }

    @Test
    fun `a broken connection goes on from the bytes that arrived, with a Range request`() = run {
        server.breakAfterBytes = 700_000
        server.breaks.set(2)
        val store = store()
        store.startDownload(id)
        assertIs<LocalModelDownload.Done>(store.until { it is LocalModelDownload.Done || it is LocalModelDownload.Failed })
        val ranges = server.requests.filter { it.path == "/file" }.map { it.range }
        assertEquals(listOf(null, "bytes=700000-", "bytes=1400000-"), ranges)
        assertTrue(File(folder, "test-worker.gguf").readBytes().contentEquals(content))
    }

    @Test
    fun `a server that keeps refusing after a break ends the download, and the bytes stay for Try again`() = run {
        server.breakAfterBytes = 500_000
        server.breaks.set(1)
        server.rangedStatus = 503
        val store = store()
        store.startDownload(id)
        val failed = assertIs<LocalModelDownload.Failed>(store.until { it is LocalModelDownload.Failed || it is LocalModelDownload.Done })
        assertEquals(LocalModelFailure.SERVER, failed.why)
        assertTrue(failed.resumable)
        assertEquals(500_000, failed.bytesDone)
        assertEquals("HTTP 503", failed.detail)
        // One first request, then three ranged ones: the retries after the break.
        assertEquals(4, server.requests.count { it.path == "/file" })
        // Try again goes on from there.
        server.rangedStatus = null
        assertEquals(LocalModelStart.Started(id), store.resumeDownload(id))
        assertIs<LocalModelDownload.Done>(store.until { it is LocalModelDownload.Done })
        assertEquals("bytes=500000-", server.requests.last { it.path == "/file" }.range)
    }

    @Test
    fun `a connection that breaks at once every time ends as a lost connection`() = run {
        server.breakAfterBytes = 0
        server.breaks.set(100)
        val store = store()
        store.startDownload(id)
        val failed = assertIs<LocalModelDownload.Failed>(store.until { it is LocalModelDownload.Failed || it is LocalModelDownload.Done })
        assertEquals(LocalModelFailure.NO_NETWORK, failed.why)
        assertTrue(failed.resumable)
    }

    @Test
    fun `a file whose checksum does not match is deleted and never listed`() = run {
        val store = store(catalogue = listOf(entry(sha = "ab".repeat(32))))
        store.startDownload(id)
        val failed = assertIs<LocalModelDownload.Failed>(store.until { it is LocalModelDownload.Failed || it is LocalModelDownload.Done })
        assertEquals(LocalModelFailure.WRONG_FILE, failed.why)
        assertFalse(failed.resumable)
        assertEquals(emptyList(), store.installed())
        assertFalse(File(folder, "partial/test-worker.part").exists())
        assertFalse(File(folder, "test-worker.gguf").exists())
    }

    @Test
    fun `not enough room is said before anything is fetched`() = run {
        free = content.size + LocalModelStore.SPARE_BYTES - 1
        val store = store()
        assertEquals(LocalModelStart.NotEnoughSpace(content.size + LocalModelStore.SPARE_BYTES, free), store.startDownload(id))
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun `a disk that fills up during the download stops it with the bytes kept, and it goes on once there is room`() = run {
        var full = true
        val store = store(openPart = { file ->
            val real = FileOutputStream(file, true)
            object : OutputStream() {
                var written = 0
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (full && written + len > 1_000_000) throw IOException("write failed: ENOSPC (No space left on device)")
                    real.write(b, off, len)
                    written += len
                }
                override fun close() = real.close()
            }
        })
        store.startDownload(id)
        val failed = assertIs<LocalModelDownload.Failed>(store.until { it is LocalModelDownload.Failed || it is LocalModelDownload.Done })
        assertEquals(LocalModelFailure.NO_SPACE, failed.why)
        assertTrue(failed.resumable)
        assertTrue(failed.bytesDone in 1..1_000_000)
        full = false
        store.resumeDownload(id)
        assertIs<LocalModelDownload.Done>(store.until { it is LocalModelDownload.Done })
        assertTrue(File(folder, "test-worker.gguf").readBytes().contentEquals(content))
    }

    @Test
    fun `Pause keeps what arrived and Continue asks for the rest only`() = run {
        server.stallAfterBytes = 1_200_000
        val store = store()
        store.startDownload(id)
        store.until { it is LocalModelDownload.Running && it.bytesDone >= 1_200_000 }
        store.pauseDownload(id)
        val paused = assertIs<LocalModelDownload.Paused>(store.downloads.value[id])
        assertEquals(1_200_000, paused.bytesDone)
        assertEquals(content.size.toLong(), paused.bytesTotal)
        server.releaseStall()
        assertEquals(LocalModelStart.Started(id), store.resumeDownload(id))
        assertIs<LocalModelDownload.Done>(store.until { it is LocalModelDownload.Done || it is LocalModelDownload.Failed })
        assertEquals("bytes=1200000-", server.requests.last { it.path == "/file" }.range)
        assertTrue(File(folder, "test-worker.gguf").readBytes().contentEquals(content))
    }

    @Test
    fun `after the process died in the middle, the next start of the app goes on by itself from the bytes on disk`() = run {
        server.stallAfterBytes = 900_000
        val first = store()
        first.startDownload(id)
        first.until { it is LocalModelDownload.Running && it.bytesDone >= 900_000 }
        // The phone ends the process: nothing of the store runs any more, nothing is tidied up.
        scopes.first().coroutineContext.job.cancelAndJoin()
        server.releaseStall()
        val second = store()
        assertEquals(emptyList(), second.installed())
        assertIs<LocalModelDownload.Done>(second.until { it is LocalModelDownload.Done || it is LocalModelDownload.Failed })
        assertEquals("bytes=900000-", server.requests.last { it.path == "/file" }.range)
        assertTrue(File(folder, "test-worker.gguf").readBytes().contentEquals(content))
    }

    @Test
    fun `a download the owner paused shows as paused after a new start of the app`() = run {
        server.stallAfterBytes = 600_000
        val first = store()
        first.startDownload(id)
        first.until { it is LocalModelDownload.Running && it.bytesDone >= 600_000 }
        first.pauseDownload(id)
        scopes.first().coroutineContext.job.cancelAndJoin()
        val second = store()
        second.installed()
        assertEquals(LocalModelDownload.Paused(id, 600_000, content.size.toLong()), second.downloads.value[id])
    }

    @Test
    fun `a server that ignores the range sends the whole file again, which is started over`() = run {
        server.breakAfterBytes = 800_000
        server.breaks.set(1)
        server.ignoreRange = true
        val store = store()
        store.startDownload(id)
        assertIs<LocalModelDownload.Done>(store.until { it is LocalModelDownload.Done || it is LocalModelDownload.Failed })
        assertTrue(File(folder, "test-worker.gguf").readBytes().contentEquals(content))
    }

    @Test
    fun `mobile data needs the owner's yes, and no connection is said at once`() = run {
        val store = store()
        connection = ConnectionKind.METERED
        assertEquals(LocalModelStart.OnMobileData(content.size.toLong()), store.startDownload(id))
        connection = ConnectionKind.NONE
        assertEquals(LocalModelStart.NoNetwork, store.startDownload(id))
        connection = ConnectionKind.METERED
        assertEquals(LocalModelStart.Started(id), store.startDownload(id, allowMobileData = true))
        assertIs<LocalModelDownload.Done>(store.until { it is LocalModelDownload.Done || it is LocalModelDownload.Failed })
    }

    @Test
    fun `a download waits for Wi-Fi when the phone moves to mobile data the owner did not allow`() = run {
        server.stallAfterBytes = 400_000
        val store = store()
        store.startDownload(id)
        store.until { it is LocalModelDownload.Running && it.bytesDone >= 400_000 }
        connection = ConnectionKind.METERED
        // The connection is lost; the next try finds only mobile data.
        server.dropConnections()
        store.until { it is LocalModelDownload.Waiting && it.why == LocalModelWait.WIFI }
        server.releaseStall()
        connection = ConnectionKind.UNMETERED
        assertIs<LocalModelDownload.Done>(store.until { it is LocalModelDownload.Done || it is LocalModelDownload.Failed })
    }

    @Test
    fun `Cancel deletes what arrived`() = run {
        server.stallAfterBytes = 500_000
        val store = store()
        store.startDownload(id)
        store.until { it is LocalModelDownload.Running && it.bytesDone >= 500_000 }
        store.cancelDownload(id)
        assertEquals(LocalModelDownload.Cancelled(id), store.downloads.value[id])
        assertFalse(File(folder, "partial/test-worker.part").exists())
        assertFalse(File(folder, "partial/test-worker.json").exists())
        store.dismiss(id)
        assertEquals(null, store.downloads.value[id])
    }

    @Test
    fun `an address the server does not know fails with its status, for the report`() = run {
        val store = store(catalogue = listOf(entry(url = "http://127.0.0.1:${server.port}/missing")))
        store.startDownload(id)
        val failed = assertIs<LocalModelDownload.Failed>(store.until { it is LocalModelDownload.Failed || it is LocalModelDownload.Done })
        assertEquals(LocalModelFailure.SERVER, failed.why)
        assertEquals("HTTP 404", failed.detail)
    }

    @Test
    fun `Delete removes the file and its listing, and storage counts what is there`() = run {
        val store = store()
        store.startDownload(id)
        store.until { it is LocalModelDownload.Done }
        val storage = store.storage()
        assertEquals(content.size.toLong(), storage.usedBytes)
        assertEquals(free, storage.freeBytes)
        assertTrue(store.delete(id))
        assertEquals(emptyList(), store.installed())
        assertFalse(File(folder, "test-worker.gguf").exists())
        assertEquals(emptyList(), store().installed())
        assertFalse(store.delete(id))
    }

    @Test
    fun `a damaged file is found by Check, and a file gone from disk is not offered on the next start`() = run {
        val store = store()
        store.startDownload(id)
        store.until { it is LocalModelDownload.Done }
        val file = File(folder, "test-worker.gguf")
        val bytes = file.readBytes()
        bytes[10] = (bytes[10] + 1).toByte()
        file.writeBytes(bytes)
        assertEquals(LocalModelFileCheck.DAMAGED, store.verify(id))
        file.delete()
        assertEquals(LocalModelFileCheck.MISSING, store.verify(id))
        assertEquals(emptyList(), store().installed())
    }

    @Test
    fun `a model file picked on this phone is copied, checked as a model file and listed with default settings`() = run {
        val picked = object : PickedFiles {
            override fun describe(contentUri: String): Pair<String, Long?>? = when (contentUri) {
                "content://picker/1" -> "My Model.Q4.gguf" to content.size.toLong()
                "content://picker/2" -> "notes.txt" to 5L
                else -> null
            }

            override fun open(contentUri: String): InputStream = when (contentUri) {
                "content://picker/1" -> ByteArrayInputStream(content)
                else -> ByteArrayInputStream("hello".toByteArray())
            }
        }
        val store = store(picked = picked)
        val started = assertIs<LocalModelStart.Started>(store.importFile("content://picker/1"))
        assertEquals(LocalModelId("file-my-model.q4"), started.id)
        val done = assertIs<LocalModelDownload.Done>(store.downloads.first { it[started.id] is LocalModelDownload.Done }[started.id])
        assertTrue(done.fromThisPhone)
        assertEquals(LocalModelOrigin.ADDED_BY_OWNER, done.model.origin)
        assertEquals("My Model.Q4", done.model.title)
        assertEquals(sha256(content), done.model.sha256)
        assertFalse(done.model.scoredByUs)
        assertEquals(LocalModelSettings(), done.model.settings)
        assertTrue(File(done.model.path).readBytes().contentEquals(content))

        val other = assertIs<LocalModelStart.Started>(store.importFile("content://picker/2"))
        val failed = assertIs<LocalModelDownload.Failed>(store.downloads.first { it[other.id] is LocalModelDownload.Failed }[other.id])
        assertEquals(LocalModelFailure.UNREADABLE, failed.why)
        assertIs<LocalModelStart.Refused>(store.importFile("content://picker/unknown"))
        assertEquals(listOf(started.id), store.installed().map { it.id })
        // The second copy of the same name gets its own id.
        val again = assertIs<LocalModelStart.Started>(store.importFile("content://picker/1"))
        assertEquals(LocalModelId("file-my-model.q4-2"), again.id)
    }

    @Test
    fun `the catalogue holds the newest Qwen as the suggested worker, the smaller worker and the checker, each file pinned`() {
        val entries = OnPhoneCatalogue.ENTRIES
        assertEquals(listOf("qwen4-35b-a3b-iq1s", "qwen3.5-4b-q4km", "gemma-4-e4b-qat-q4"), entries.map { it.id.value })
        assertEquals(listOf(OnPhoneRole.WORKER, OnPhoneRole.WORKER, OnPhoneRole.CHECKER), entries.map { it.suggestedRole })
        assertEquals("Qwen4 35B-A3B (newest Qwen)", entries[0].title)
        // Qwen4: two files, each with its own size, checksum and address at the same pinned revision.
        val qwen4 = OnPhoneCatalogue.WORKER
        assertEquals(
            listOf("Qwen4-35B-A3B-UD-IQ1_S-00001-of-00002.gguf", "Qwen4-35B-A3B-UD-IQ1_S-00002-of-00002.gguf"),
            qwen4.files.map { it.fileName },
        )
        assertEquals(listOf(9_752_076_384L, 11_520_258_240L), qwen4.files.map { it.sizeBytes })
        assertEquals(21_272_334_624L, qwen4.totalBytes)
        assertEquals(
            listOf("83f6df72874c45d9340bb44a4de493a20484422035cb1c9b25cbf36d807a9a96", "419b93856e79a6f2338160d98d3b6b75042c57786af92c3010405b7b808dc4b4"),
            qwen4.files.map { it.sha256 },
        )
        assertTrue(qwen4.files.all { it.url!!.contains("/unsloth/Qwen4-35B-A3B-GGUF/resolve/85a51187d937d87d799be9a10fa30732ee31432c/UD-IQ1_S/${it.fileName}") })
        // The engine is given the first file and finds the second beside it by name.
        assertTrue(qwen4.fileName.endsWith("-00001-of-00002.gguf"))
        assertEquals(listOf(2_740_937_888L, 5_154_941_280L), entries.drop(1).map { it.totalBytes })
        assertTrue(entries.flatMap { it.files }.all { it.url!!.startsWith("https://huggingface.co/") && it.url!!.contains("/resolve/") })
        assertEquals(listOf(16_384, 16_384, 8_192), entries.map { it.settings.contextWindow })
        assertEquals(listOf(13_107, 13_107, 7_372), entries.map { it.settings.toldWindow })
        assertEquals(listOf(9_500_000_000L, 3_300_000_000L, 5_500_000_000L), entries.map { it.settings.residentBytes })
        assertTrue(entries.all { it.scoredByUs })
        // The card says what the owner must know, in plain words.
        val note = qwen4.note.orEmpty()
        listOf("A 21.3 GB download", "two files", "most of the phone's memory", "take turns", "slower", "other apps").forEach { assertTrue(it in note, it) }
        // The room it names is the room the download asks for: every file and the spare room.
        val needed = qwen4.totalBytes + LocalModelStore.SPARE_BYTES
        assertEquals(22_346_076_448L, needed)
        assertTrue("about 22.3 GB of free room" in note, note)
        assertTrue("newest" in qwen4.description && "Not tried on a phone yet" in qwen4.description && "repeat itself" in qwen4.description)
        assertFalse("smartest" in qwen4.description)
        assertTrue("Quicker to download" in OnPhoneCatalogue.SMALL_WORKER.note.orEmpty())
    }

    // --- a model made of several files ---

    private val first: ByteArray = "GGUF".toByteArray() + Random(11).nextBytes(1_500_000)
    private val second: ByteArray = "GGUF".toByteArray() + Random(12).nextBytes(2_200_000)
    private val splitId = LocalModelId("test-split")

    private fun splitEntry(secondSha: String = sha256(second)) = LocalModelCatalogEntry(
        id = splitId, title = "Test split", description = "Two files.", suggestedRole = OnPhoneRole.WORKER,
        fileName = "split-00001-of-00002.gguf", sizeBytes = first.size.toLong(), sha256 = sha256(first),
        url = "http://127.0.0.1:${server.port}/file", licenceName = "Apache 2.0",
        settings = LocalModelSettings(contextWindow = 16_384, residentBytes = 9_500_000_000),
        moreFiles = listOf(
            LocalModelFile("split-00002-of-00002.gguf", second.size.toLong(), secondSha, "http://127.0.0.1:${server.port}/file2"),
        ),
    )

    private fun splitStore(entry: LocalModelCatalogEntry = splitEntry()): AndroidLocalModelStore {
        server.content = first
        server.more["/file2"] = second
        return store(catalogue = listOf(entry))
    }

    private suspend fun AndroidLocalModelStore.untilSplit(what: (LocalModelDownload?) -> Boolean): LocalModelDownload? =
        downloads.first { what(it[splitId]) }[splitId]

    private fun ended(d: LocalModelDownload?) = d is LocalModelDownload.Done || d is LocalModelDownload.Failed

    @Test
    fun `a model of two files fetches both, checks each, keeps their names side by side and is listed once`() = run {
        val store = splitStore()
        assertEquals(LocalModelStart.Started(splitId), store.startDownload(splitId))
        val done = assertIs<LocalModelDownload.Done>(store.untilSplit(::ended))
        val model = done.model
        assertEquals(File(folder, "split-00001-of-00002.gguf").absolutePath, model.path)
        assertEquals(listOf(File(folder, "split-00001-of-00002.gguf").absolutePath, File(folder, "split-00002-of-00002.gguf").absolutePath), model.paths)
        assertTrue(File(model.paths[0]).readBytes().contentEquals(first))
        assertTrue(File(model.paths[1]).readBytes().contentEquals(second))
        assertEquals((first.size + second.size).toLong(), model.totalBytes)
        assertEquals(9_500_000_000, model.toSpec().residentBytes)
        assertEquals(listOf("/file", "/file2"), server.requests.map { it.path })
        assertTrue(File(folder, "partial").listFiles().orEmpty().isEmpty(), "nothing half-fetched is left")
        assertEquals((first.size + second.size).toLong(), store.storage().usedBytes)
        assertEquals(LocalModelFileCheck.INTACT, store.verify(splitId))
        // A second start of the app lists it with both files.
        val again = splitStore()
        assertEquals(listOf(model), again.installed())
        assertIs<LocalModelStart.AlreadyInstalled>(again.startDownload(splitId))
    }

    @Test
    fun `progress and the room check count every file of the model`() = run {
        free = (first.size + second.size).toLong() + LocalModelStore.SPARE_BYTES - 1
        val store = splitStore()
        val refused = assertIs<LocalModelStart.NotEnoughSpace>(store.startDownload(splitId))
        assertEquals((first.size + second.size).toLong() + LocalModelStore.SPARE_BYTES, refused.neededBytes)
        assertTrue(server.requests.isEmpty())
        free = 100L * 1024 * 1024 * 1024
        server.troubleOnly = "/file2"
        server.stallAfterBytes = 1_000_000
        store.startDownload(splitId)
        val running = assertIs<LocalModelDownload.Running>(store.untilSplit { it is LocalModelDownload.Running && it.bytesDone == first.size + 1_000_000L })
        assertEquals((first.size + second.size).toLong(), running.bytesTotal)
        server.releaseStall()
        assertIs<LocalModelDownload.Done>(store.untilSplit(::ended))
    }

    @Test
    fun `a break in the second file goes on from its own bytes and never fetches the first again`() = run {
        server.troubleOnly = "/file2"
        server.breakAfterBytes = 800_000
        server.breaks.set(1)
        val store = splitStore()
        store.startDownload(splitId)
        assertIs<LocalModelDownload.Done>(store.untilSplit(::ended))
        assertEquals(
            listOf(RangeFileServer.Seen("/file", null), RangeFileServer.Seen("/file2", null), RangeFileServer.Seen("/file2", "bytes=800000-")),
            server.requests.toList(),
        )
        assertTrue(File(folder, "split-00002-of-00002.gguf").readBytes().contentEquals(second))
    }

    @Test
    fun `after the process died in the second file, the next start goes on with it and keeps the first`() = run {
        server.troubleOnly = "/file2"
        server.stallAfterBytes = 900_000
        val dying = splitStore()
        dying.startDownload(splitId)
        dying.untilSplit { it is LocalModelDownload.Running && it.bytesDone == first.size + 900_000L }
        scopes.first().coroutineContext.job.cancelAndJoin()
        assertTrue(File(folder, "split-00001-of-00002.gguf").readBytes().contentEquals(first), "the first file matched and is in place")
        assertEquals(900_000L, File(folder, "partial/test-split+2.part").length())
        server.releaseStall()
        server.stallAfterBytes = null

        val next = splitStore()
        next.start()
        assertIs<LocalModelDownload.Done>(next.untilSplit(::ended))
        assertEquals(1, server.requests.count { it.path == "/file" }, "the first file was fetched once")
        assertEquals("bytes=900000-", server.requests.last { it.path == "/file2" }.range)
        assertEquals(LocalModelFileCheck.INTACT, next.verify(splitId))
    }

    @Test
    fun `a second file whose checksum does not match is deleted alone, and Download again fetches only it`() = run {
        val store = splitStore(splitEntry(secondSha = "ab".repeat(32)))
        store.startDownload(splitId)
        val failed = assertIs<LocalModelDownload.Failed>(store.untilSplit(::ended))
        assertEquals(LocalModelFailure.WRONG_FILE, failed.why)
        assertFalse(failed.resumable)
        assertEquals(first.size.toLong(), failed.bytesDone, "the first file is counted as here")
        assertTrue(store.installed().isEmpty())
        assertFalse(File(folder, "split-00002-of-00002.gguf").exists())
        assertEquals(listOf("test-split.json"), File(folder, "partial").list().orEmpty().toList(), "only the record of the transfer")
        assertTrue(File(folder, "split-00001-of-00002.gguf").exists(), "the first file matched and stays")

        // The catalogue's checksum is right again (an update of the app): only the second file is fetched.
        val fixed = splitStore()
        fixed.startDownload(splitId)
        assertIs<LocalModelDownload.Done>(fixed.untilSplit(::ended))
        assertEquals(1, server.requests.count { it.path == "/file" })
        assertEquals(2, server.requests.count { it.path == "/file2" })
    }

    @Test
    fun `after a second file failed its check, Cancel removes the first, now and after a restart`() = run {
        val wrong = splitEntry(secondSha = "ab".repeat(32))
        val store = splitStore(wrong)
        store.startDownload(splitId)
        val failed = assertIs<LocalModelDownload.Failed>(store.untilSplit(::ended))
        assertEquals(LocalModelFailure.WRONG_FILE, failed.why)
        assertTrue(File(folder, "split-00001-of-00002.gguf").exists())
        store.cancelDownload(splitId)
        assertIs<LocalModelDownload.Cancelled>(store.downloads.value[splitId])
        assertFalse(File(folder, "split-00001-of-00002.gguf").exists(), "the first file is gone")
        assertTrue(File(folder, "partial").listFiles().orEmpty().isEmpty())
        assertEquals(0L, store.storage().usedBytes)

        // The same failure, then the app is started again: the model shows as paused with what is here, and Cancel works.
        val again = splitStore(wrong)
        again.startDownload(splitId)
        assertIs<LocalModelDownload.Failed>(again.untilSplit { it is LocalModelDownload.Failed })
        val next = splitStore(wrong)
        next.start()
        val paused = assertIs<LocalModelDownload.Paused>(next.untilSplit { it != null })
        assertEquals(first.size.toLong(), paused.bytesDone)
        next.cancelDownload(splitId)
        assertFalse(File(folder, "split-00001-of-00002.gguf").exists())
        assertEquals(0L, next.storage().usedBytes)
    }

    @Test
    fun `a first file left without a record by an earlier version shows as paused and can be removed`() = run {
        File(folder, "split-00001-of-00002.gguf").writeBytes(first)
        val store = splitStore()
        store.start()
        val paused = assertIs<LocalModelDownload.Paused>(store.untilSplit { it != null })
        assertEquals(first.size.toLong(), paused.bytesDone)
        assertEquals((first.size + second.size).toLong(), paused.bytesTotal)
        assertTrue(store.installed().isEmpty())
        // Cancel with no transfer listed any more still removes it.
        store.dismiss(splitId)
        assertEquals(null, store.downloads.value[splitId])
        store.cancelDownload(splitId)
        assertIs<LocalModelDownload.Cancelled>(store.downloads.value[splitId])
        assertFalse(File(folder, "split-00001-of-00002.gguf").exists())
        assertTrue(File(folder, "partial").listFiles().orEmpty().isEmpty())
        assertEquals(0L, store.storage().usedBytes)

        // And Delete says it removed something.
        File(folder, "split-00001-of-00002.gguf").writeBytes(first)
        val other = splitStore()
        other.start()
        other.untilSplit { it != null }
        other.dismiss(splitId)
        File(folder, "partial/test-split.json").delete()
        assertTrue(other.delete(splitId))
        assertFalse(File(folder, "split-00001-of-00002.gguf").exists())
    }

    @Test
    fun `Cancel and Delete remove every file of the model`() = run {
        server.troubleOnly = "/file2"
        server.stallAfterBytes = 500_000
        val store = splitStore()
        store.startDownload(splitId)
        store.untilSplit { it is LocalModelDownload.Running && it.bytesDone == first.size + 500_000L }
        store.cancelDownload(splitId)
        assertIs<LocalModelDownload.Cancelled>(store.downloads.value[splitId])
        assertFalse(File(folder, "split-00001-of-00002.gguf").exists(), "a file that had matched goes too")
        assertTrue(File(folder, "partial").listFiles().orEmpty().isEmpty())
        server.releaseStall()
        server.stallAfterBytes = null

        store.startDownload(splitId)
        assertIs<LocalModelDownload.Done>(store.untilSplit(::ended))
        assertTrue(store.delete(splitId))
        assertTrue(folder.listFiles { f -> f.name.endsWith(".gguf") }.orEmpty().isEmpty())
        assertTrue(store.installed().isEmpty())
        assertEquals(0L, store.storage().usedBytes)
    }

    @Test
    fun `a damaged or missing second file is found, and the model is not offered without it`() = run {
        val store = splitStore()
        store.startDownload(splitId)
        assertIs<LocalModelDownload.Done>(store.untilSplit(::ended))
        val second = File(folder, "split-00002-of-00002.gguf")
        second.writeBytes(second.readBytes().also { it[100] = (it[100] + 1).toByte() })
        assertEquals(LocalModelFileCheck.DAMAGED, store.verify(splitId))
        second.delete()
        assertEquals(LocalModelFileCheck.MISSING, store.verify(splitId))
        assertTrue(splitStore().installed().isEmpty())
    }

    @Test
    fun `one file of a model made of several cannot be added from this phone`() = run {
        val picked = object : PickedFiles {
            override fun describe(contentUri: String): Pair<String, Long?> = "Big-00001-of-00002.gguf" to 10L
            override fun open(contentUri: String): InputStream = ByteArrayInputStream("GGUF".toByteArray())
        }
        val refused = assertIs<LocalModelStart.Refused>(store(picked = picked).importFile("content://picker/1"))
        assertTrue("several files" in refused.sentence)
    }

    @Test
    fun `a renamed first part of a split model is found by its header and refused, a whole model is added`() = run {
        val split = GgufHeaderTest.gguf(splitCount = 2, tokens = 20_000)
        val whole = GgufHeaderTest.gguf(splitCount = null, tokens = 20_000)
        val picked = object : PickedFiles {
            override fun describe(contentUri: String): Pair<String, Long?> = "qwen4.gguf" to (if (contentUri.endsWith("split")) split else whole).size.toLong()
            override fun open(contentUri: String): InputStream = ByteArrayInputStream(if (contentUri.endsWith("split")) split else whole)
        }
        val store = store(picked = picked)
        val refused = assertIs<LocalModelStart.Refused>(store.importFile("content://picker/split"))
        assertTrue("several files" in refused.sentence)
        assertTrue(folder.listFiles { f -> f.name.endsWith(".gguf") }.orEmpty().isEmpty(), "nothing was copied")
        val started = assertIs<LocalModelStart.Started>(store.importFile("content://picker/whole"))
        assertIs<LocalModelDownload.Done>(store.downloads.first { it[started.id] is LocalModelDownload.Done || it[started.id] is LocalModelDownload.Failed }[started.id])
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
