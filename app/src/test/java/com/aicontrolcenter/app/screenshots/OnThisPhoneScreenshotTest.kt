package com.aicontrolcenter.app.screenshots

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.app.brain.ModelTestRun
import com.aicontrolcenter.app.ui.brain.OnThisPhoneFacts
import com.aicontrolcenter.app.ui.brain.OnThisPhoneNavigation
import com.aicontrolcenter.app.ui.brain.OnThisPhoneScreen
import com.aicontrolcenter.app.ui.brain.OnThisPhoneUiState
import com.aicontrolcenter.app.ui.brain.onThisPhoneStateOf
import com.aicontrolcenter.app.ui.theme.AppTheme
import com.aicontrolcenter.core.localbrain.BrainPhase
import com.aicontrolcenter.core.localbrain.BrainSlotState
import com.aicontrolcenter.core.localbrain.LocalModelDownload
import com.aicontrolcenter.core.localbrain.LocalModelStorage
import com.aicontrolcenter.core.localbrain.OnPhoneTeamState
import com.aicontrolcenter.device.brain.OnPhoneCatalogue
import com.aicontrolcenter.testkit.LocalBrainSamples
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Tall sizes so the whole list is in one picture. */
private const val TALL_PHONE = "w411dp-h2400dp-xhdpi"
private const val TALL_SMALL_PHONE = "w360dp-h4200dp-xhdpi"

/**
 * Pictures of "On this phone" with the real catalogue: a fresh phone, and part-way (the worker downloaded, tested and
 * loaded, the checker coming down), dark and light, at 411 dp and at 360 dp with font scale 1.5. Review material,
 * not golden files: recorded into `build/outputs/roborazzi` as `lb_phone_*.png`.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = TALL_PHONE)
class OnThisPhoneScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val worker = OnPhoneCatalogue.WORKER
    private val checker = OnPhoneCatalogue.CHECKER
    private val now = 1_800_000_000_000

    private fun fresh(): OnThisPhoneUiState = onThisPhoneStateOf(
        OnThisPhoneFacts(
            available = true, catalogue = OnPhoneCatalogue.ENTRIES, installed = emptyList(), downloads = emptyMap(), team = OnPhoneTeamState(),
            storage = LocalModelStorage(0, 41L shl 30), now = now,
        ),
    )

    private fun partWay(): OnThisPhoneUiState {
        val installed = LocalBrainSamples.installed(worker, installedAt = now - 3_600_000)
        val probe = LocalBrainSamples.workingProbe(installed.toSpec(), at = now - 600_000)
        return onThisPhoneStateOf(
            OnThisPhoneFacts(
                available = true, catalogue = OnPhoneCatalogue.ENTRIES, installed = listOf(installed),
                downloads = mapOf(checker.id to LocalModelDownload.Running(checker.id, bytesDone = 1_900_000_000, bytesTotal = checker.sizeBytes, bytesPerSecond = 6_000_000)),
                team = OnPhoneTeamState(worker = worker.id),
                slots = listOf(BrainSlotState(0, worker.id, BrainPhase.READY, processMemoryBytes = 3_400_000_000)),
                tests = mapOf(worker.id to ModelTestRun.Finished(worker.id, works = true, at = now - 600_000, result = probe, verdict = probe.verdict)),
                storage = LocalModelStorage(worker.sizeBytes + 1_900_000_000, 36L shl 30), now = now,
            ),
        )
    }

    private fun show(state: OnThisPhoneUiState, dark: Boolean) {
        compose.setContent { AppTheme(darkTheme = dark) { OnThisPhoneScreen(state, OnThisPhoneNavigation(onBack = {})) } }
        compose.waitForIdle()
    }

    private fun shoot(name: String) = compose.onRoot().captureRoboImage("build/outputs/roborazzi/lb_phone_$name.png")

    @Test
    fun freshDark() {
        show(fresh(), dark = true)
        shoot("fresh_dark")
    }

    @Test
    fun partWayDark() {
        show(partWay(), dark = true)
        shoot("partway_dark")
    }

    @Test
    fun partWayLight() {
        show(partWay(), dark = false)
        shoot("partway_light")
    }

    @Test
    @Config(qualifiers = TALL_SMALL_PHONE, fontScale = 1.5f)
    fun partWaySmallLargeFont() {
        show(partWay(), dark = false)
        shoot("partway_360_font150")
    }

    @Test
    @Config(qualifiers = "w360dp-h740dp-xhdpi", fontScale = 1.5f)
    fun firstScreenSmallLargeFont() {
        show(fresh(), dark = true)
        shoot("fresh_360_font150_first_screen")
    }
}
