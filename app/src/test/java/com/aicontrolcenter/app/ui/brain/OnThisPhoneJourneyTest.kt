package com.aicontrolcenter.app.ui.brain

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.app.testing.AppRobot
import com.aicontrolcenter.app.ui.theme.AppTheme
import com.aicontrolcenter.core.localbrain.LocalBrainTexts
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.testkit.LocalBrainSamples.checkerEntry
import com.aicontrolcenter.testkit.LocalBrainSamples.workerEntry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * "On this phone" as the owner goes through it: from Models and from Settings, the five set-up steps from the first
 * download to "Use my on-phone team", Copy report after a test, and Back. The screen without the model store is one
 * sentence; every target can be tapped with a finger and is read as one phrase.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class OnThisPhoneJourneyTest {
    @get:Rule val compose = createComposeRule()

    private var robot: AppRobot? = null

    @After
    fun stop() {
        robot?.close()
    }

    /** Presses the button showing [text] through its click action, as TalkBack does: a snackbar may cover it. */
    private fun AppRobot.pressText(text: String) = apply {
        compose.onAllNodes(hasText(text) and hasClickAction()).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun app(): AppRobot = AppRobot(compose).given { graph.start().join() }.launch().also { robot = it }

    @Test
    fun `the five steps from Models - download, test, copy the report, use the team, go back`() {
        val app = app()
        val store = app.app.localModels
        app.openSectionViaMore("Models")
            .assertShown(ON_THIS_PHONE_ENTRY)
            .tapItemContaining(ON_THIS_PHONE_ENTRY)
            .assertShown(PHONE_SETUP_TITLE)
            .assertShown("0 of 5 done")

        // Step 1 leads to the worker's card, whose one main button downloads it.
        app.pressDescribed("Step 1, Download the worker, Not done")
            .scrollListTo("Download 2.7 GB")
            .tap("Download 2.7 GB")
        assertEquals(listOf(workerEntry.id), store.started.toList())
        app.scrollListTo("Pause").assertShown("Pause")
        runBlocking { store.completeDownload(workerEntry.id) }
        app.scrollListTo(PHONE_SETUP_TITLE).waitUntilShown("1 of 5 done")

        // Step 2, the checker.
        app.pressDescribed("Step 2, Download the checker").scrollListTo("Download 5.2 GB").tap("Download 5.2 GB")
        runBlocking { store.completeDownload(checkerEntry.id) }
        app.scrollListTo(PHONE_SETUP_TITLE).waitUntilShown("2 of 5 done")

        // Step 3: test the worker, and copy its report.
        app.pressDescribed("Step 3, Test the worker")
            .scrollListTo("Test this model")
            .tap("Test this model")
            .scrollListTo("Test: Works.")
            .waitUntilShown("Test: Works.")
            .scrollListTo(COPY_REPORT_LABEL)
            .tap(COPY_REPORT_LABEL)
            .waitUntilShown("The report is copied.")
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        val copied = clipboard.primaryClip!!.getItemAt(0).text.toString()
        assertTrue(copied.contains("Sample worker") && copied.contains("Result: Works."), copied)

        // Step 5 without step 4: the team can be used with a tested worker.
        app.scrollListTo(USE_TEAM_LABEL).pressText(USE_TEAM_LABEL).waitUntilShown("Your on-phone team is in use.")
        app.scrollListTo(PHONE_SETUP_TITLE).waitUntilShown("4 of 5 done")
        runBlocking {
            assertTrue(app.app.agents.getAll().all { OnPhoneModels.isOnPhoneId(it.modelId) })
        }

        app.scrollListTo(GO_BACK_LABEL).pressText(GO_BACK_LABEL).waitUntilShown("Your agents use their other models again.")
        runBlocking { assertTrue(app.app.agents.getAll().none { OnPhoneModels.isOnPhoneId(it.modelId) }) }
        app.back().assertShown(ON_THIS_PHONE_ENTRY)
    }

    @Test
    fun `Settings leads to On this phone, and Back returns`() {
        app().openSectionViaMore("Settings")
            .scrollTo(OPEN_ON_THIS_PHONE)
            .assertShown(ON_THIS_PHONE_ENTRY)
            .tap(OPEN_ON_THIS_PHONE)
            .assertShown(PHONE_SETUP_TITLE)
            .back()
            .assertShown(OPEN_ON_THIS_PHONE)
    }

    @Test
    fun `Delete asks first and the card then offers Download again`() {
        val app = app()
        runBlocking {
            app.app.localModels.startDownload(workerEntry.id)
            app.app.localModels.completeDownload(workerEntry.id)
        }
        app.openSectionViaMore("Models").tapItemContaining(ON_THIS_PHONE_ENTRY)
            .scrollListTo("Delete")
            .tap("Delete")
            .assertShown("Delete Sample worker?")
            .tapInDialog("Delete")
            .waitUntilShown("Sample worker was deleted from this phone.")
            .scrollListTo("Download again")
            .assertShown("Its file is not on this phone any more.")
    }

    @Test
    fun `without the model store the screen is one sentence with nothing to tap but Back`() {
        var backs = 0
        compose.setContent {
            AppTheme(darkTheme = true) { OnThisPhoneScreen(OnThisPhoneUiState(isLoading = false, available = false), OnThisPhoneNavigation(onBack = { backs++ })) }
        }
        compose.waitForIdle()
        assertEquals(1, compose.onAllNodesWithText(LocalBrainTexts.UNAVAILABLE).fetchSemanticsNodes().size)
        val tappable = compose.onAllNodes(hasClickAction())
        assertEquals(1, tappable.fetchSemanticsNodes().size, "only the back arrow can be tapped")
        tappable[0].performClick()
        assertEquals(1, backs)
    }

    @Test
    @Config(qualifiers = "w360dp-h740dp-xhdpi", fontScale = 1.5f)
    fun `at 360 dp and font 1_5 every target is at least 48 dp and each step is read as one phrase with where it leads`() {
        val app = app()
        runBlocking {
            app.app.localModels.startDownload(workerEntry.id)
            app.app.localModels.completeDownload(workerEntry.id)
        }
        app.openSectionViaMore("Models").tapItemContaining(ON_THIS_PHONE_ENTRY)
        val step = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()
            .first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.startsWith("Step 1,") == true }
        assertEquals(listOf("Step 1, Download the worker, Done"), step.config[SemanticsProperties.ContentDescription])
        assertEquals("Show the worker", step.config[SemanticsActions.OnClick].label)

        // Walk the whole list: every clickable node on the way is big enough for a finger.
        val seen = HashSet<String>()
        repeat(12) {
            for (node in compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()) {
                val bounds = node.boundsInRoot
                val name = (node.config.getOrNull(SemanticsProperties.ContentDescription) ?: node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }).toString()
                seen += name
                if (name == "[Back]") continue // the shared top bar's arrow, 48 dp to touch around a 40 dp button
                with(compose.density) {
                    // A node cut by the edge of the list is measured where it is fully shown.
                    val list = compose.onAllNodes(androidx.compose.ui.test.hasScrollToNodeAction()).onFirst().fetchSemanticsNode().boundsInRoot
                    if (bounds.top > list.top + 1f && bounds.bottom < list.bottom - 1f) {
                        assertTrue(bounds.height.toDp() >= 47.5.dp, "$name is ${bounds.height.toDp()} high")
                        assertTrue(bounds.width.toDp() >= 47.5.dp, "$name is ${bounds.width.toDp()} wide")
                    }
                }
            }
            compose.onAllNodes(androidx.compose.ui.test.hasScrollToNodeAction()).onFirst()
                .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 900f) }
            compose.waitForIdle()
        }
        assertTrue(seen.any { "Test this model" in it }, seen.toString())
        assertTrue(seen.any { ADD_FILE_LABEL in it }, seen.toString())
    }
}
