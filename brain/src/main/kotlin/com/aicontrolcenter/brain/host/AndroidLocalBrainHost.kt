package com.aicontrolcenter.brain.host

import android.content.Context
import android.util.Base64
import com.aicontrolcenter.core.localbrain.BrainSockets
import com.aicontrolcenter.core.localbrain.LocalBrainHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.security.SecureRandom

/**
 * The engine host of the app ([LocalBrainHost]): [BrainHostCore]'s rules over Android's services,
 * memory readings and local sockets. One per app process; built by `BrainLayer`.
 *
 * Building it touches no system service and starts nothing: an engine process starts when a model is
 * first asked for.
 */
internal object AndroidLocalBrainHost {
    fun create(context: Context, sockets: BrainSockets): LocalBrainHost = create(context, sockets, AndroidPhoneState(context))

    /** [create] with another reading of the phone: the device tests move the socket file out of reach with it. */
    fun create(context: Context, sockets: BrainSockets, phone: AndroidPhoneState): BrainHostCore {
        val random = SecureRandom()
        return BrainHostCore(
            launcher = AndroidEngineLauncher(context),
            phone = phone,
            client = EngineHttpClient(sockets),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            now = System::currentTimeMillis,
            safeModes = SafeModes(file = phone::safeModeFile, buildStamp = phone::buildStamp),
            newKey = {
                // 256 random bits, kept in memory only, handed to the engine process over the binder and to the HTTP
                // client as its bearer key.
                val bytes = ByteArray(KEY_BYTES).also(random::nextBytes)
                Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            },
        )
    }

    private const val KEY_BYTES = 32
}
