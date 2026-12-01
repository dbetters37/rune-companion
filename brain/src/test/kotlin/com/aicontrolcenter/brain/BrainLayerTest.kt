package com.aicontrolcenter.brain

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainStartException
import com.aicontrolcenter.core.localbrain.BrainStartFailure
import com.aicontrolcenter.core.localbrain.LocalBrainTexts
import com.aicontrolcenter.testkit.LocalBrainSamples
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Until the engine is built the layer says so plainly, and starts nothing. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class BrainLayerTest {
    private val layer = BrainLayer(ApplicationProvider.getApplicationContext<Application>())

    @Test
    fun `without the engine every start is refused in plain words`() = runTest {
        assertEquals(BrainReadiness.Unavailable(LocalBrainTexts.UNAVAILABLE), layer.host.readiness())
        val refused = assertFailsWith<BrainStartException> { layer.host.acquire(LocalBrainSamples.worker.toSpec()) }
        assertEquals(BrainStartFailure.UNAVAILABLE, refused.failure)
        assertEquals(emptyList(), layer.host.slots.value)
        assertFailsWith<IllegalArgumentException> { layer.sockets.socketFactory(BrainEndpoint.UnixSocket("/nowhere/brain0.sock")) }
    }
}
