package com.aicontrolcenter.brain.host

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.aicontrolcenter.brain.engine.EngineRuntime
import com.aicontrolcenter.brain.engine.NativeEngine
import com.aicontrolcenter.brain.engine.RotatingLog
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.PhoneHeat
import java.io.File
import java.io.IOException

/**
 * What the engine host reads from the phone ([PhoneState]): whether this build has an engine for its
 * processor, memory, heat, processor cores, Android's record of a dead engine process, and where an
 * engine's socket file and log live.
 *
 * Everything an engine writes lives under `no_backup/brain` in the app's private storage (D10: no
 * backup takes it): `run/brain<slot>.sock` and `logs/brain<slot>.log`, in folders only the app can
 * enter.
 */
internal class AndroidPhoneState(
    context: Context,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    /** Where the socket files go instead of `run/`; the device tests use a path too long for a socket with it. */
    private val socketFolder: File? = null,
) : PhoneState {
    private val context: Context = context.applicationContext ?: context
    private val activityManager: ActivityManager? get() = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    /** The folder of everything the engines write; made private on first use. */
    private val brainFolder: File by lazy { File(context.noBackupFilesDir, "brain") }

    private fun privateFolder(name: String): File = File(brainFolder, name).also { folder ->
        if (!folder.isDirectory) {
            folder.mkdirs()
            RotatingLog.ownerOnly(brainFolder)
            RotatingLog.ownerOnly(folder)
        }
    }

    override fun readiness(): BrainReadiness {
        val folder = context.applicationInfo.nativeLibraryDir?.let(::File)
        val names = try {
            folder?.list().orEmpty().toSet()
        } catch (e: SecurityException) {
            emptySet()
        }
        val engine = "lib${NativeEngine.NAME}.so" in names
        val processorCode = names.any { it.startsWith(EngineRuntime.PROCESSOR_CODE_PREFIX) && it.endsWith(".so") }
        return if (engine && processorCode) BrainReadiness.Ready else BrainReadiness.Unavailable(NO_ENGINE)
    }

    override fun fileSize(path: String): Long? = try {
        File(path).takeIf { it.isFile && it.canRead() }?.length()?.takeIf { it > 0 }
    } catch (e: SecurityException) {
        null
    }

    override fun memory(): MemoryReading? = try {
        val info = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(info)
        if (info.totalMem <= 0) null else MemoryReading(info.availMem, info.totalMem, info.threshold, info.lowMemory)
    } catch (e: RuntimeException) {
        null
    }

    override fun heat(): PhoneHeat {
        if (sdkInt < Build.VERSION_CODES.Q) return PhoneHeat.UNKNOWN
        val status = try {
            (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.currentThermalStatus
        } catch (e: RuntimeException) {
            null
        }
        return when (status) {
            null -> PhoneHeat.UNKNOWN
            PowerManager.THERMAL_STATUS_NONE -> PhoneHeat.NORMAL
            PowerManager.THERMAL_STATUS_LIGHT -> PhoneHeat.WARM
            PowerManager.THERMAL_STATUS_MODERATE, PowerManager.THERMAL_STATUS_SEVERE -> PhoneHeat.HOT
            else -> PhoneHeat.VERY_HOT
        }
    }

    override fun cores(): Int = Runtime.getRuntime().availableProcessors()

    override fun coreMaxFrequencies(): List<Long?> = (0 until cores()).map { core ->
        try {
            File("/sys/devices/system/cpu/cpu$core/cpufreq/cpuinfo_max_freq").readText().trim().toLongOrNull()
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }

    override fun exitRecord(pid: Int): ExitRecord? {
        if (sdkInt < Build.VERSION_CODES.R) return null
        return try {
            val manager = activityManager ?: return null
            val info = manager.getHistoricalProcessExitReasons(context.packageName, pid, 1).firstOrNull { it.pid == pid } ?: return null
            ExitRecord(
                kind = kindOf(info.reason),
                status = info.status,
                description = info.description,
                lowMemoryReported = ActivityManager.isLowMemoryKillReportSupported(),
            )
        } catch (e: RuntimeException) {
            null
        }
    }

    private fun kindOf(reason: Int): ExitKind = when (reason) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> ExitKind.LOW_MEMORY
        ApplicationExitInfo.REASON_SIGNALED -> ExitKind.SIGNALED
        ApplicationExitInfo.REASON_CRASH_NATIVE -> ExitKind.CRASH_NATIVE
        ApplicationExitInfo.REASON_CRASH -> ExitKind.CRASH
        ApplicationExitInfo.REASON_EXIT_SELF -> ExitKind.EXIT_SELF
        ApplicationExitInfo.REASON_ANR -> ExitKind.ANR
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> ExitKind.INITIALIZATION_FAILURE
        ApplicationExitInfo.REASON_USER_REQUESTED -> ExitKind.USER_REQUESTED
        ApplicationExitInfo.REASON_USER_STOPPED -> ExitKind.USER_STOPPED
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> ExitKind.EXCESSIVE_RESOURCE_USAGE
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> ExitKind.DEPENDENCY_DIED
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> ExitKind.PERMISSION_CHANGE
        ApplicationExitInfo.REASON_OTHER -> ExitKind.OTHER
        REASON_FREEZER -> ExitKind.FREEZER
        REASON_PACKAGE_UPDATED -> ExitKind.PACKAGE_UPDATED
        else -> ExitKind.UNKNOWN
    }

    override fun socketPath(slot: Int): String = File(socketFolder ?: privateFolder("run"), "brain$slot.sock").path

    override fun logPath(slot: Int): String = File(privateFolder("logs"), "brain$slot.log").path

    override fun logTail(slot: Int, lines: Int): List<String> = RotatingLog.tail(logPath(slot), lines)

    /** Where safe mode is remembered. */
    fun safeModeFile(): File = File(privateFolder("state"), "safe-mode")

    /** Changes with every install or update of the app. */
    fun buildStamp(): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
    } catch (e: Exception) {
        "unknown"
    }

    companion object {
        /** What the screen says when this copy of the app has no engine for the phone's processor. */
        const val NO_ENGINE: String = "This copy of the app has no model engine for this phone's processor, so models cannot run on it."

        // Constants of Android 14 and 15, by value, so that the class also loads on the versions before.
        private const val REASON_FREEZER = 14
        private const val REASON_PACKAGE_UPDATED = 16
    }
}
