package com.aicontrolcenter.device.brain

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A small HTTP/1.1 file server on 127.0.0.1 for the store's tests: `GET /file` sends [content] whole (200) or from a
 * `Range: bytes=N-` (206 with Content-Range); `GET /redirect` answers 302 to `/file`, as the model host answers with a
 * redirect to its file host. Scriptable: [breakAfterBytes] ends the next responses' connections after that many body
 * bytes ([breaks] times); [stallAfterBytes] stops sending after that many bytes until [releaseStall]; [ignoreRange]
 * answers 200 whatever is asked; [status] answers that status instead of the file. Every request's path and Range
 * header is in [requests].
 */
class RangeFileServer(@Volatile var content: ByteArray) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()

    @Volatile var breakAfterBytes: Int? = null
    val breaks = AtomicInteger(0)

    @Volatile var stallAfterBytes: Int? = null
    @Volatile private var stall = CountDownLatch(1)

    @Volatile var ignoreRange: Boolean = false
    @Volatile var status: Int? = null

    /** Answers this status to every request that asks for a range. */
    @Volatile var rangedStatus: Int? = null

    /** Sleep between chunks of 64 KiB, to see a transfer under way. */
    @Volatile var chunkDelayMs: Long = 0

    /** More files, by path ("/file2"), for a model made of several. */
    val more: MutableMap<String, ByteArray> = ConcurrentHashMap()

    /** When set, breaks and stalls happen only on this path. */
    @Volatile var troubleOnly: String? = null

    data class Seen(val path: String, val range: String?)

    val requests = CopyOnWriteArrayList<Seen>()

    val port: Int get() = server.localPort
    val fileUrl: String get() = "http://127.0.0.1:$port/file"
    val redirectUrl: String get() = "http://127.0.0.1:$port/redirect"

    private val acceptor = thread(isDaemon = true, name = "range-file-server") {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (e: SocketException) {
                break
            }
            sockets += socket
            thread(isDaemon = true) { serve(socket) }
        }
    }

    /** Ends every open connection, as a lost network would. */
    fun dropConnections() {
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
    }

    fun releaseStall() {
        stallAfterBytes = null
        stall.countDown()
    }

    private fun serve(socket: Socket) {
        socket.use {
            try {
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
                val out = socket.getOutputStream()
                while (true) {
                    val requestLine = reader.readLine() ?: return
                    if (requestLine.isBlank()) continue
                    val path = requestLine.split(' ').getOrElse(1) { "/" }
                    var range: String? = null
                    while (true) {
                        val line = reader.readLine() ?: return
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
                    }
                    requests += Seen(path, range)
                    if (!respond(out, path, range)) return
                }
            } catch (e: Exception) {
                // The client went away.
            }
        }
    }

    /** False when the connection must end. */
    private fun respond(out: OutputStream, path: String, range: String?): Boolean {
        if (path == "/redirect") {
            head(out, 302, "Found", listOf("Location: http://127.0.0.1:$port/file", "Content-Length: 0"))
            return true
        }
        (status ?: rangedStatus?.takeIf { range != null })?.let {
            head(out, it, "Status", listOf("Content-Length: 0"))
            return true
        }
        if (path != "/file" && path !in more) {
            head(out, 404, "Not Found", listOf("Content-Length: 0"))
            return true
        }
        val bytes = more[path] ?: content
        val from = if (range != null && !ignoreRange) range.removePrefix("bytes=").substringBefore('-').toInt() else 0
        if (from >= bytes.size && bytes.isNotEmpty()) {
            head(out, 416, "Range Not Satisfiable", listOf("Content-Range: bytes */${bytes.size}", "Content-Length: 0"))
            return true
        }
        val length = bytes.size - from
        if (range != null && !ignoreRange) {
            head(out, 206, "Partial Content", listOf("Content-Range: bytes $from-${bytes.size - 1}/${bytes.size}", "Content-Length: $length", "Accept-Ranges: bytes"))
        } else {
            head(out, 200, "OK", listOf("Content-Length: $length", "Accept-Ranges: bytes"))
        }
        val troubled = troubleOnly == null || troubleOnly == path
        val breakAt = breakAfterBytes?.takeIf { breaks.get() > 0 && troubled }
        var sent = 0
        while (sent < length) {
            val stallAt = stallAfterBytes?.takeIf { troubled }
            if (stallAt != null && sent >= stallAt) {
                out.flush()
                stall.await(30, TimeUnit.SECONDS)
            }
            if (breakAt != null && sent >= breakAt) {
                breaks.decrementAndGet()
                out.flush()
                return false
            }
            var n = minOf(CHUNK, length - sent)
            if (breakAt != null) n = minOf(n, breakAt - sent).coerceAtLeast(1)
            stallAt?.let { if (sent < it) n = minOf(n, it - sent) }
            out.write(bytes, from + sent, n)
            sent += n
            if (chunkDelayMs > 0) {
                out.flush()
                Thread.sleep(chunkDelayMs)
            }
        }
        out.flush()
        return true
    }

    private fun head(out: OutputStream, code: Int, text: String, headers: List<String>) {
        val head = buildString {
            append("HTTP/1.1 $code $text\r\n")
            headers.forEach { append(it).append("\r\n") }
            append("\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    override fun close() {
        stall.countDown()
        server.close()
        sockets.forEach { runCatching { it.close() } }
        acceptor.join(2_000)
    }

    private companion object {
        const val CHUNK = 64 * 1024
    }
}
