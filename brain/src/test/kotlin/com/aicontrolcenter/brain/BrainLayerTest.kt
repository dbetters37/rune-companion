package com.aicontrolcenter.brain

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.brain.host.AndroidPhoneState
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainStartException
import com.aicontrolcenter.core.localbrain.BrainStartFailure
import com.aicontrolcenter.testkit.LocalBrainSamples
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import javax.net.SocketFactory
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The layer as the app builds it. Here (the JVM) the app has no native libraries unpacked, which is
 * exactly a copy of the app without an engine for the phone's processor: it says so plainly and
 * starts nothing. The engine itself runs in the device tests (src/androidTest).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class BrainLayerTest {
    private val layer = BrainLayer(ApplicationProvider.getApplicationContext<Application>())

    @Test
    fun withoutTheNativeLibrariesEveryStartIsRefusedInPlainWords() = runTest {
        assertEquals(BrainReadiness.Unavailable(AndroidPhoneState.NO_ENGINE), layer.host.readiness())
        val refused = runCatching { layer.host.acquire(LocalBrainSamples.worker.toSpec()) }.exceptionOrNull()
        assertTrue(refused is BrainStartException, "$refused")
        assertEquals(BrainStartFailure.UNAVAILABLE, refused.failure)
        assertEquals(AndroidPhoneState.NO_ENGINE, refused.message)
        val probe = layer.host.probe(LocalBrainSamples.worker.toSpec())
        assertEquals(BrainStartFailure.UNAVAILABLE, probe.failure?.start)
        assertEquals(emptyList(), layer.host.slots.value)
    }

    @Test
    fun theSocketFileIsReachedThroughALocalSocketAndLoopbackThroughThePlatform() {
        val file = layer.sockets.socketFactory(BrainEndpoint.UnixSocket("/data/user/0/app/no_backup/brain/run/brain0.sock"))
        assertNotSame(SocketFactory.getDefault(), file)
        assertSame(SocketFactory.getDefault(), layer.sockets.socketFactory(BrainEndpoint.Loopback(4321, "k".repeat(43))))
        // Creating an unconnected socket opens nothing.
        file.createSocket().use { assertEquals(false, it.isConnected) }
    }

    @Test
    fun onlyTheEnginesOwnProcessesCountAsEngineProcesses() {
        assertTrue(BrainLayer.isEngineProcessName("com.aicontrolcenter.hq:brain0"))
        assertTrue(BrainLayer.isEngineProcessName("com.aicontrolcenter.hq:brain1"))
        assertEquals(false, BrainLayer.isEngineProcessName("com.aicontrolcenter.hq"))
        assertEquals(false, BrainLayer.isEngineProcessName("com.aicontrolcenter.hq:scripts"))
        assertEquals(false, BrainLayer.isEngineProcessName("com.brainy.app"))
        assertEquals(false, BrainLayer.isEngineProcessName(null))
        // The tests' own process is the app's main one.
        assertEquals(false, BrainLayer.isEngineProcess())
    }
}
