package com.aicontrolcenter.app.ui.brain

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.app.testing.AppRobot
import com.aicontrolcenter.app.testing.TestApp
import com.aicontrolcenter.app.ui.theme.AppTheme
import com.aicontrolcenter.core.localbrain.LocalBrainTexts
import com.aicontrolcenter.core.localbrain.OnPhoneRole
import com.aicontrolcenter.core.localbrain.OnPhoneTeam
import com.aicontrolcenter.core.localbrain.OnPhoneTeamState
import com.aicontrolcenter.core.operator.OwnerResult
import com.aicontrolcenter.testkit.LocalBrainSamples
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * "On this phone" while it is not built: the screen is one honest sentence with nothing to tap but Back, both ways
 * into it work, and the on-phone team refuses in the same words. This test goes when the screen is built: its own
 * tests take its place.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class OnThisPhoneNotBuiltTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var robot: AppRobot? = null

    @After
    fun stop() {
        robot?.close()
        scope.cancel()
    }

    @Test
    fun `the screen says in one sentence that on-phone models are not available, and offers nothing but Back`() {
        var backs = 0
        compose.setContent { AppTheme(darkTheme = true) { OnThisPhoneRoute(OnThisPhoneNavigation(onBack = { backs++ })) } }
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText("On this phone").fetchSemanticsNodes().isNotEmpty())
        assertEquals(1, compose.onAllNodesWithText("On-phone models are not available in this build.").fetchSemanticsNodes().size)
        val tappable = compose.onAllNodes(hasClickAction())
        assertEquals(1, tappable.fetchSemanticsNodes().size, "only the back arrow can be tapped")
        tappable[0].performClick()
        assertEquals(1, backs)
    }

    @Test
    fun `the on-phone team is not available either`() = runBlocking {
        val team = TestApp(scope).graph.onPhoneTeam
        assertSame(OnPhoneTeam.Unavailable, team)
        assertEquals(OnPhoneTeamState(), team.state.first())
        assertEquals(OwnerResult.Refused(LocalBrainTexts.UNAVAILABLE), team.use())
        assertEquals(OwnerResult.Refused(LocalBrainTexts.UNAVAILABLE), team.setRole(OnPhoneRole.WORKER, LocalBrainSamples.worker.id))
        assertEquals(OwnerResult.Refused(LocalBrainTexts.UNAVAILABLE), team.goBack())
    }

    @Test
    fun `Models leads to On this phone, and Back returns`() {
        val app = AppRobot(compose).given { graph.start().join() }.launch().also { robot = it }
        app.openSectionViaMore("Models")
            .assertShown(ON_THIS_PHONE_ENTRY)
            .tapItemContaining(ON_THIS_PHONE_ENTRY)
            .assertShown(LocalBrainTexts.UNAVAILABLE)
            .assertNotShown("Add provider")
            .back()
            .assertShown("Add provider")
            .assertShown("Find servers on this phone")
    }

    @Test
    fun `Settings leads to On this phone, and Back returns`() {
        val app = AppRobot(compose).given { graph.start().join() }.launch().also { robot = it }
        app.openSectionViaMore("Settings")
            .scrollTo(OPEN_ON_THIS_PHONE)
            .assertShown(ON_THIS_PHONE_ENTRY)
            .tap(OPEN_ON_THIS_PHONE)
            .assertShown(LocalBrainTexts.UNAVAILABLE)
            .back()
            .assertShown(OPEN_ON_THIS_PHONE)
    }
}
