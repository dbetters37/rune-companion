package com.aicontrolcenter.brain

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
}
