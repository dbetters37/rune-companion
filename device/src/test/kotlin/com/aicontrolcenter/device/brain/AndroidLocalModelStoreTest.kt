package com.aicontrolcenter.device.brain

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.core.localbrain.LocalModelCatalogEntry
import com.aicontrolcenter.core.localbrain.LocalModelDownload
import com.aicontrolcenter.core.localbrain.LocalModelFailure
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
    fun `the catalogue holds the worker and the checker with their pinned files`() {
        val entries = OnPhoneCatalogue.ENTRIES
        assertEquals(listOf(OnPhoneRole.WORKER, OnPhoneRole.CHECKER), entries.map { it.suggestedRole })
        assertEquals(listOf(2_740_937_888L, 5_154_941_280L), entries.map { it.sizeBytes })
        assertTrue(entries.all { it.url.startsWith("https://huggingface.co/") && it.url.contains("/resolve/") })
        assertEquals(listOf(16_384, 8_192), entries.map { it.settings.contextWindow })
        assertEquals(listOf(13_107, 7_372), entries.map { it.settings.toldWindow })
        assertNotNull(entries.all { it.scoredByUs })
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
