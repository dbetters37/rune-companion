package com.aicontrolcenter.device.brain

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.StatFs
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.io.InputStream

/** Android's view of the connection: none, metered (mobile data, a metered hotspot) or not. */
class AndroidModelNetwork(context: Context) : ModelNetwork {
    private val connectivity: ConnectivityManager? by lazy { context.applicationContext.getSystemService(ConnectivityManager::class.java) }

    @SuppressLint("MissingPermission") // ACCESS_NETWORK_STATE is declared by the app.
    override fun kind(): ConnectionKind {
        val manager = connectivity ?: return ConnectionKind.UNMETERED
        return try {
            val active = manager.activeNetwork ?: return ConnectionKind.NONE
            val caps = manager.getNetworkCapabilities(active) ?: return ConnectionKind.NONE
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return ConnectionKind.NONE
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) ConnectionKind.UNMETERED else ConnectionKind.METERED
        } catch (e: RuntimeException) {
            // A refused question never stops a download: the transfer finds out by itself.
            ConnectionKind.UNMETERED
        }
    }
}

/** Free room on the storage that holds the folder, as Android counts it for this app. */
object AndroidFreeSpace : FreeSpace {
    override fun freeBytes(folder: File): Long = try {
        StatFs((if (folder.exists()) folder else folder.parentFile ?: folder).absolutePath).availableBytes
    } catch (e: IllegalArgumentException) {
        folder.usableSpace
    }
}

/** A file the owner picked with the system's file picker ("Add a model file from this phone"). */
class AndroidPickedFiles(context: Context) : PickedFiles {
    private val resolver by lazy { context.applicationContext.contentResolver }

    override fun describe(contentUri: String): Pair<String, Long?>? {
        val uri = Uri.parse(contentUri)
        if (uri.scheme != "content") return null
        return try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val nameAt = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeAt = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameAt >= 0) cursor.getString(nameAt) else null
                val size = if (sizeAt >= 0 && !cursor.isNull(sizeAt)) cursor.getLong(sizeAt).takeIf { it > 0 } else null
                (name?.takeIf { it.isNotBlank() } ?: "model.gguf") to size
            }
        } catch (e: RuntimeException) {
            null
        }
    }

    override fun open(contentUri: String): InputStream {
        val uri = Uri.parse(contentUri)
        if (uri.scheme != "content") throw IOException("Not a picked file.")
        return resolver.openInputStream(uri) ?: throw IOException("The file could not be opened.")
    }
}

/**
 * A partial wake lock (and a Wi-Fi lock) while bytes are asked for or read, so a transfer goes on with the screen off.
 * The store takes them for one attempt at a time and lets go while it waits for a connection or before a try again. The
 * wake lock has a time-out and is taken again while bytes arrive, so a read that hangs cannot keep the phone awake for
 * long; the Wi-Fi lock (which has no time-out of its own) is let go with it when the attempt ends. Needs
 * the normal permission WAKE_LOCK, which the app declares. Keeping the app's process alive in the background is the
 * app's foreground service's job, not this one's.
 */
class AndroidTransferHolds(context: Context) : TransferHolds {
    private val power: PowerManager? by lazy { context.applicationContext.getSystemService(PowerManager::class.java) }
    private val wifi: WifiManager? by lazy { context.applicationContext.getSystemService(WifiManager::class.java) }

    @SuppressLint("WakelockTimeout")
    override fun hold(): TransferHolds.Handle {
        val wake = try {
            power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG)?.apply {
                setReferenceCounted(false)
                acquire(TIMEOUT_MS)
            }
        } catch (e: RuntimeException) {
            null
        }
        @Suppress("DEPRECATION")
        val wifiLock = try {
            wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, TAG)?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: RuntimeException) {
            null
        }
        return object : TransferHolds.Handle {
            private var takenAt = System.currentTimeMillis()

            override fun renew() {
                val at = System.currentTimeMillis()
                if (at - takenAt < RENEW_MS) return
                takenAt = at
                try {
                    wake?.acquire(TIMEOUT_MS)
                } catch (e: RuntimeException) {
                    // Keep going without it.
                }
            }

            override fun close() {
                try {
                    if (wake?.isHeld == true) wake.release()
                } catch (e: RuntimeException) {
                    // Already released by its time-out.
                }
                try {
                    if (wifiLock?.isHeld == true) wifiLock.release()
                } catch (e: RuntimeException) {
                    // Nothing to do.
                }
            }
        }
    }

    private companion object {
        const val TAG = "aicc:model-download"
        const val TIMEOUT_MS = 10L * 60 * 1000
        const val RENEW_MS = 5L * 60 * 1000
    }
}
