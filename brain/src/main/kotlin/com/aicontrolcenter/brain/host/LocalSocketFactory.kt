package com.aicontrolcenter.brain.host

import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainSockets
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketImpl
import java.net.SocketTimeoutException
import javax.net.SocketFactory

/**
 * Opens the channel to an engine for an HTTP client (D3): for a socket file, sockets that connect to
 * that file whatever address they are asked to connect to; for the loopback fallback, the platform's
 * own. The app's main process holds one; engine processes never need it.
 */
class AndroidBrainSockets : BrainSockets {
    override fun socketFactory(endpoint: BrainEndpoint): SocketFactory = when (endpoint) {
        is BrainEndpoint.UnixSocket -> LocalSocketFactory(endpoint.path)
        is BrainEndpoint.Loopback -> SocketFactory.getDefault()
    }
}

/** Makes sockets that all lead to the socket file at [path]. */
internal class LocalSocketFactory(private val path: String) : SocketFactory() {
    override fun createSocket(): Socket = FileSocket(path)

    override fun createSocket(host: String?, port: Int): Socket = connected()

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = connected()

    override fun createSocket(host: InetAddress?, port: Int): Socket = connected()

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = connected()

    private fun connected(): Socket = FileSocket(path).apply { connect(null) }
}

/**
 * A [Socket] an HTTP client can use that is really a connection to a socket file in the app's private
 * storage. The address it is told to connect to is ignored: there is one place it can lead. It offers
 * what an HTTP client asks of a socket (streams, a read time limit, closing from another thread) and
 * answers the questions about addresses with the phone itself, which is where the other end is.
 *
 * Closing shuts both directions down first: that is what wakes a thread waiting for bytes (a plain
 * close of the file would leave it waiting), and what tells the engine at once that the caller has
 * gone, so it stops writing an answer nobody reads.
 */
internal class FileSocket(private val path: String) : Socket(null as SocketImpl?) {
    private val local = LocalSocket()
    private val stateLock = Any()

    @Volatile private var connected = false
    @Volatile private var closed = false
    @Volatile private var inputDown = false
    @Volatile private var outputDown = false
    @Volatile private var timeoutMillis = 0

    override fun connect(endpoint: SocketAddress?) = connect(endpoint, 0)

    override fun connect(endpoint: SocketAddress?, timeout: Int) {
        synchronized(stateLock) {
            if (closed) throw SocketException("Socket is closed")
            if (connected) throw SocketException("already connected")
            // Connecting to a socket file does not wait: it is there and listening, or it is refused.
            local.connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
            if (timeoutMillis > 0) local.soTimeout = timeoutMillis
            connected = true
        }
    }

    override fun getInputStream(): InputStream {
        if (closed) throw SocketException("Socket is closed")
        if (!connected) throw SocketException("Socket is not connected")
        return TimeoutAwareInput(local.inputStream)
    }

    override fun getOutputStream(): OutputStream {
        if (closed) throw SocketException("Socket is closed")
        if (!connected) throw SocketException("Socket is not connected")
        return local.outputStream
    }

    override fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
        }
        if (connected) {
            try {
                local.shutdownInput()
            } catch (e: IOException) {
                // Already down.
            }
            try {
                local.shutdownOutput()
            } catch (e: IOException) {
                // Already down.
            }
        }
        try {
            local.close()
        } catch (e: IOException) {
            // Nothing more to let go of.
        }
    }

    override fun shutdownInput() {
        inputDown = true
        local.shutdownInput()
    }

    override fun shutdownOutput() {
        outputDown = true
        local.shutdownOutput()
    }

    override fun isConnected(): Boolean = connected

    override fun isClosed(): Boolean = closed

    override fun isBound(): Boolean = connected

    override fun isInputShutdown(): Boolean = inputDown

    override fun isOutputShutdown(): Boolean = outputDown

    override fun setSoTimeout(timeout: Int) {
        require(timeout >= 0) { "timeout can't be negative" }
        timeoutMillis = timeout
        if (connected && !closed) local.soTimeout = timeout
    }

    override fun getSoTimeout(): Int = timeoutMillis

    // An HTTP client sets these on every socket; they mean nothing for a socket file.
    override fun setTcpNoDelay(on: Boolean) = Unit

    override fun getTcpNoDelay(): Boolean = true

    override fun setKeepAlive(on: Boolean) = Unit

    override fun getKeepAlive(): Boolean = false

    override fun setSoLinger(on: Boolean, linger: Int) = Unit

    override fun getSoLinger(): Int = -1

    override fun setReuseAddress(on: Boolean) = Unit

    override fun getReuseAddress(): Boolean = false

    override fun setOOBInline(on: Boolean) = Unit

    override fun getOOBInline(): Boolean = false

    override fun setTrafficClass(tc: Int) = Unit

    override fun getTrafficClass(): Int = 0

    override fun setSendBufferSize(size: Int) = Unit

    override fun getSendBufferSize(): Int = BUFFER_BYTES

    override fun setReceiveBufferSize(size: Int) = Unit

    override fun getReceiveBufferSize(): Int = BUFFER_BYTES

    override fun setPerformancePreferences(connectionTime: Int, latency: Int, bandwidth: Int) = Unit

    override fun bind(bindpoint: SocketAddress?) = Unit

    override fun getInetAddress(): InetAddress? = if (connected) InetAddress.getLoopbackAddress() else null

    override fun getLocalAddress(): InetAddress = InetAddress.getLoopbackAddress()

    override fun getPort(): Int = 0

    override fun getLocalPort(): Int = -1

    override fun getRemoteSocketAddress(): SocketAddress? = if (connected) InetSocketAddress(InetAddress.getLoopbackAddress(), 0) else null

    override fun getLocalSocketAddress(): SocketAddress? = null

    override fun getChannel(): java.nio.channels.SocketChannel? = null

    override fun sendUrgentData(data: Int) {
        throw SocketException("not supported on a socket file")
    }

    override fun toString(): String = "FileSocket(${path.substringAfterLast('/')}, connected=$connected, closed=$closed)"

    /** A read that ran into the time limit says so the way a network socket does. */
    private class TimeoutAwareInput(source: InputStream) : FilterInputStream(source) {
        override fun read(): Int = timed { super.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = timed { super.read(b, off, len) }

        private inline fun timed(read: () -> Int): Int = try {
            read()
        } catch (e: IOException) {
            // The system's "try again" for a read that waited as long as it was allowed.
            if (e !is SocketTimeoutException && e.message?.contains("Try again", ignoreCase = true) == true) {
                throw SocketTimeoutException("Read timed out").apply { initCause(e) }
            }
            throw e
        }
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
    }
}
