package com.aicontrolcenter.brain.engine

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.aicontrolcenter.brain.BrainLayer

/**
 * One slot's engine process (D2): a normal, not exported service of the app that runs in a process
 * of its own (":brain0", ":brain1"), so that a fault in the model server's native code, or the
 * phone taking the memory back, ends this process and never the app.
 *
 * Only the app binds it ([com.aicontrolcenter.brain.host.AndroidEngineLauncher]). The process lives
 * exactly as long as it is bound: when the app lets go, or asks it to stop, it ends itself, which
 * gives the model's memory back at once. The application object of this process does nothing
 * (`BrainLayer.isEngineProcess()`), so nothing else of the app is built here.
 */
abstract class BrainEngineService : Service() {
    private lateinit var runtime: EngineRuntime

    private val binder = object : IBrainEngine.Stub() {
        override fun pid(): Int = Process.myPid()

        override fun start(request: Bundle?): Boolean = runtime.start(request?.let { EngineRequest.of(it.toStringMap()) })

        override fun stop() = runtime.stop()

        override fun state(): Bundle = runtime.state().toMap().toBundle()
    }

    override fun onCreate() {
        super.onCreate()
        runtime = EngineRuntime(nativeLibraryDir = applicationInfo.nativeLibraryDir, endProcess = ::endThisProcess)
        // An error nothing caught ends the process quietly: the app hears of it from the binding and says so in its
        // own words; a crash dialog of the system would help nobody.
        if (isEngineProcess()) Thread.setDefaultUncaughtExceptionHandler { _, _ -> endThisProcess() }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onUnbind(intent: Intent?): Boolean {
        runtime.released()
        return false
    }

    override fun onDestroy() {
        runtime.released()
        super.onDestroy()
    }

    private fun isEngineProcess(): Boolean = BrainLayer.isEngineProcess()

    private fun endThisProcess() {
        // Only ever the engine's own process: in a test that runs the service in its own process, nothing is ended.
        if (isEngineProcess()) Process.killProcess(Process.myPid())
    }

    companion object {
        /** The service class of a slot. */
        fun classOf(slot: Int): Class<out BrainEngineService> = when (slot) {
            0 -> BrainEngineService0::class.java
            1 -> BrainEngineService1::class.java
            else -> throw IllegalArgumentException("There are two engine slots, not slot $slot.")
        }

        const val SLOTS: Int = 2
    }
}

/** The engine process of slot 0 (`android:process=":brain0"`). */
class BrainEngineService0 : BrainEngineService()

/** The engine process of slot 1 (`android:process=":brain1"`). */
class BrainEngineService1 : BrainEngineService()

internal fun Map<String, String>.toBundle(): Bundle = Bundle(size).also { bundle -> forEach { (key, value) -> bundle.putString(key, value) } }

internal fun Bundle.toStringMap(): Map<String, String> = buildMap {
    for (key in keySet()) getString(key)?.let { put(key, it) }
}
