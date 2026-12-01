package com.aicontrolcenter.brain

import android.app.Application
import android.content.Context
import com.aicontrolcenter.core.localbrain.BrainSockets
import com.aicontrolcenter.core.localbrain.LocalBrainHost

/**
 * The engine side of "On this phone", built from one [Context] the way `DeviceLayer` is: the
 * composition root creates a single instance per process and hands its members to the app as the
 * core ports they implement.
 *
 * The engine is not built yet: [host] says that on-phone models are not available in this build,
 * and [sockets] reaches loopback only. When it is built, this class is where it is put together;
 * its constructor and these two members are what the app's wiring calls.
 *
 * Construction touches no system service and starts no process: an engine starts when a model is
 * first asked for.
 *
 * @param context any context; only the application context is kept.
 */
class BrainLayer(context: Context) {
    @Suppress("unused")
    private val appContext: Context = context.applicationContext ?: context

    /** Starts, lends and stops the engines; one per process. */
    val host: LocalBrainHost = LocalBrainHost.Unavailable

    /** Opens the channel to an engine for the provider's HTTP client. */
    val sockets: BrainSockets = BrainSockets.LoopbackOnly

    companion object {
        /**
         * What every engine process is named after the app's own process name: ":brain0", ":brain1" (the services of
         * this module's manifest declare `android:process` with this in front).
         */
        const val PROCESS_SUFFIX: String = ":brain"

        /**
         * True in an engine process. An engine process is an ordinary process of the app, so Android creates the app's
         * application object in it too; the application class asks here first and does nothing there (no notification
         * is touched, no crash note installed, no database or graph ever built).
         */
        fun isEngineProcess(): Boolean = isEngineProcessName(Application.getProcessName())

        /** [isEngineProcess] for a process name: the part after the package name starts with [PROCESS_SUFFIX]. */
        fun isEngineProcessName(processName: String?): Boolean {
            val name = processName ?: return false
            val colon = name.indexOf(':')
            return colon >= 0 && name.startsWith(PROCESS_SUFFIX, startIndex = colon)
        }
    }
}
