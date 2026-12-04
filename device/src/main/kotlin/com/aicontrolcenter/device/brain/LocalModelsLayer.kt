package com.aicontrolcenter.device.brain

import android.content.Context
import com.aicontrolcenter.core.localbrain.LocalModelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The model files of "On this phone" on Android, built from one [Context]: the catalogue ([OnPhoneCatalogue]), the
 * downloads and the files in the app's own storage that no backup takes (`noBackupFilesDir/brain/models`).
 *
 * Construction touches no file and no system service: storage is read when the store is first used, off the main
 * thread ([AndroidLocalModelStore.start] reads it at once and goes on with a download the phone interrupted).
 *
 * @param context any context; only the application context is kept.
 */
class LocalModelsLayer(context: Context) {
    private val appContext: Context = context.applicationContext ?: context

    /** Lives as long as the process: downloads run here. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            // Never from https to plain http on a redirect.
            .followSslRedirects(false)
            .build()
    }

    private val real: AndroidLocalModelStore by lazy {
        AndroidLocalModelStore(
            catalogue = OnPhoneCatalogue.ENTRIES,
            folder = modelsFolder(appContext),
            http = client,
            network = AndroidModelNetwork(appContext),
            space = AndroidFreeSpace,
            picked = AndroidPickedFiles(appContext),
            holds = AndroidTransferHolds(appContext),
            scope = scope,
        )
    }

    /** The owner's store of model files; one per process. Built at first use. */
    val store: LocalModelStore by lazy { real }

    /** Reads storage now and goes on with a download the phone interrupted; call once the app has started. */
    fun start() = real.start()

    companion object {
        /** Where the model files live: internal, not in any backup (brief D10). */
        fun modelsFolder(context: Context): File = File(File(context.noBackupFilesDir, "brain"), "models")
    }
}
