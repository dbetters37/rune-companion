package com.aicontrolcenter.device.brain

import android.content.Context
import com.aicontrolcenter.core.localbrain.LocalModelStore

/**
 * The model files of "On this phone" on Android, built from one [Context]: the catalogue, the
 * downloads and the files in the app's own storage that no backup takes.
 *
 * Not built yet: [store] says that on-phone models are not available in this build. When it is
 * built, this class is where it is put together; its constructor and [store] are what the app's
 * wiring calls.
 *
 * Construction touches no file and no system service: storage is read when the store is first used,
 * off the main thread.
 *
 * @param context any context; only the application context is kept.
 */
class LocalModelsLayer(context: Context) {
    @Suppress("unused")
    private val appContext: Context = context.applicationContext ?: context

    /** The owner's store of model files; one per process. */
    val store: LocalModelStore = LocalModelStore.Unavailable
}
