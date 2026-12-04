package com.aicontrolcenter.brain.host

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.os.RemoteException
import com.aicontrolcenter.brain.engine.BrainEngineService
import com.aicontrolcenter.brain.engine.EngineRequest
import com.aicontrolcenter.brain.engine.EngineState
import com.aicontrolcenter.brain.engine.IBrainEngine
import com.aicontrolcenter.brain.engine.toBundle
import com.aicontrolcenter.brain.engine.toStringMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Android's side of starting an engine: binds the slot's service ([BrainEngineService]), which makes
 * Android start its process, and watches the binding. The pattern is the script process's
 * (`app/.../scripts/ScriptProcessLauncher.kt`): a death of the process, a dropped binding, a dead
 * binding and a null binding all end it, and the app lets go at once and binds afresh for the next
 * start, so Android's own restart of a crashed service (with its growing waits) never applies.
 *
 * BINDING FLAGS: `BIND_AUTO_CREATE` and nothing else. Read in Android's rules for bound services: a
 * process bound without `BIND_NOT_FOREGROUND` gets its client's memory importance and is not put in
 * the background scheduling group while its client is not in it. The app's main process runs a
 * foreground service whenever agents work, so the engine keeps normal scheduling with the screen
 * off. `BIND_IMPORTANT` is left out on purpose: with the app on screen it would lift a process of
 * several gigabytes to the top level, where Android ends other things first to keep it. `BIND_WAIVE_PRIORITY`
 * and `BIND_NOT_FOREGROUND` would do the opposite of what is wanted. Not measured on a phone.
 */
internal class AndroidEngineLauncher(context: Context, private val sdkInt: Int = Build.VERSION.SDK_INT) : EngineLauncher {
    private val context: Context = context.applicationContext ?: context
    private val callbacks: Executor = Executors.newSingleThreadExecutor { Thread(it, "aicc-brain-binding").apply { isDaemon = true } }

    /** The process each slot ran last, by slot. */
    private val lastPids = ConcurrentHashMap<Int, Int>()

    override suspend fun launch(slot: Int, onEnded: () -> Unit): EngineProcess? {
        awaitGone(slot)
        return bind(slot, onEnded)
    }

    /**
     * Waits until the slot's previous engine process is gone. An engine ends itself when it is let go of, but Android
     * delivers that a moment later: a bind in between would reach the old process (whose service Android still holds)
     * and lose it a moment later, which would look like an engine that ended while loading. Ends it after a while.
     */
    private suspend fun awaitGone(slot: Int) {
        val pid = lastPids[slot] ?: return
        var waited = 0L
        while (isAlive(pid)) {
            if (waited >= GONE_WAIT_MILLIS) {
                if (pid != android.os.Process.myPid()) android.os.Process.killProcess(pid)
                if (waited >= GONE_WAIT_MILLIS * 2) break
            }
            delay(GONE_POLL_MILLIS)
            waited += GONE_POLL_MILLIS
        }
        lastPids.remove(slot, pid)
    }

    /** True while process [pid] exists and is not yet a zombie being taken away. */
    private fun isAlive(pid: Int): Boolean = try {
        val status = File("/proc/$pid/stat").readText()
        // The state comes after the name in brackets: "123 (name) S ...". Z and X are a process that has ended.
        val state = status.substringAfterLast(')').trim().firstOrNull()
        state != null && state != 'Z' && state != 'X'
    } catch (e: Exception) {
        false
    }

    private suspend fun bind(slot: Int, onEnded: () -> Unit): EngineProcess? = suspendCancellableCoroutine { continuation ->
        val intent = Intent(context, BrainEngineService.classOf(slot))
        val connection = Connection(context, onEnded) { process ->
            process?.pid?.let { lastPids[slot] = it }
            if (continuation.isActive) continuation.resume(process) else process?.release()
        }
        val bound = try {
            if (sdkInt >= Build.VERSION_CODES.Q) {
                context.bindService(intent, Context.BIND_AUTO_CREATE, callbacks, connection)
            } else {
                context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            }
        } catch (e: RuntimeException) {
            // A SecurityException or an IllegalArgumentException of a phone that does not allow it: refused.
            false
        }
        if (!bound) {
            // Android asks a client to unbind even a bind that returned false.
            connection.release()
            continuation.resume(null)
        } else {
            // The caller stopped waiting (its time ran out, or it was cancelled): nothing is left bound.
            continuation.invokeOnCancellation { connection.release() }
        }
    }

    private companion object {
        const val GONE_POLL_MILLIS = 50L
        const val GONE_WAIT_MILLIS = 3_000L
    }

    /** One binding: a [ServiceConnection] until the process is there, the [EngineProcess] from then on. */
    private class Connection(
        private val context: Context,
        private val onEnded: () -> Unit,
        private val onConnected: (EngineProcess?) -> Unit,
    ) : ServiceConnection, IBinder.DeathRecipient, EngineProcess {
        private val released = AtomicBoolean(false)
        private val ended = AtomicBoolean(false)
        private val answered = AtomicBoolean(false)

        @Volatile private var binder: IBinder? = null
        @Volatile private var engine: IBrainEngine? = null
        @Volatile override var pid: Int? = null
            private set

        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (released.get()) return
            if (service == null) {
                end()
                return
            }
            // A second connect on the same binding is Android restarting the service after its process died: that
            // engine is a new, empty process and not the one this binding was for.
            if (engine != null) {
                end()
                return
            }
            binder = service
            val bound = IBrainEngine.Stub.asInterface(service)
            try {
                service.linkToDeath(this, 0)
                pid = bound.pid()
            } catch (e: RemoteException) {
                end()
                return
            }
            engine = bound
            if (answered.compareAndSet(false, true)) onConnected(this)
        }

        override fun onServiceDisconnected(name: ComponentName?) = end()

        override fun onBindingDied(name: ComponentName?) = end()

        override fun onNullBinding(name: ComponentName?) = end()

        override fun binderDied() = end()

        /** The process is gone or was never there: let go, and say so once. */
        private fun end() {
            release()
            if (answered.compareAndSet(false, true)) onConnected(null)
            if (ended.compareAndSet(false, true)) onEnded()
        }

        override fun start(request: EngineRequest): Boolean = try {
            engine?.start(request.toMap().toBundle()) ?: false
        } catch (e: RemoteException) {
            false
        } catch (e: RuntimeException) {
            false
        }

        override fun state(): EngineState? = try {
            engine?.state()?.let { EngineState.of(it.toStringMap()) }
        } catch (e: RemoteException) {
            null
        } catch (e: RuntimeException) {
            null
        }

        override fun requestStop() {
            try {
                engine?.stop()
            } catch (e: RemoteException) {
                // Gone already.
            } catch (e: RuntimeException) {
                // The same.
            }
        }

        override fun kill() {
            // Only ever an engine process of this app: the id came from the engine's own binder.
            pid?.takeIf { it > 0 && it != android.os.Process.myPid() }?.let { android.os.Process.killProcess(it) }
            release()
        }

        override fun release() {
            if (!released.compareAndSet(false, true)) return
            binder?.let { runCatching { it.unlinkToDeath(this, 0) } }
            runCatching { context.unbindService(this) }
            // Letting go ends the engine's process (it ends itself when unbound); whoever waits for that hears it here
            // when the binder's own death notice was unlinked first.
            if (ended.compareAndSet(false, true)) onEnded()
        }
    }
}
