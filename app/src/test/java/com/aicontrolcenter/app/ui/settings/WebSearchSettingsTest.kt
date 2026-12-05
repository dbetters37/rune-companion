package com.aicontrolcenter.app.ui.settings

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.app.operator.OwnerWebSearchKey
import com.aicontrolcenter.app.operator.WebSearchKeyReader
import com.aicontrolcenter.app.operator.WebSearchKeys
import com.aicontrolcenter.app.ui.theme.AppTheme
import com.aicontrolcenter.testkit.InMemorySecretVault
import com.aicontrolcenter.testkit.InMemorySettingsRepository
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Settings › Web search (5 December 2026): what leaves the phone in plain words, the look-up switch, and the owner's own
 * Brave Search key, stored in the key vault like the providers' keys and never shown again.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class WebSearchSettingsTest {
    @get:Rule val compose = createComposeRule()

    private val settings = InMemorySettingsRepository()
    private val vault = InMemorySecretVault()

    private fun show(): WebSearchSettingsViewModel {
        val viewModel = WebSearchSettingsViewModel(settings, OwnerWebSearchKey(vault))
        compose.setContent { AppTheme { WebSearchSection(viewModel) } }
        compose.waitForIdle()
        return viewModel
    }

    @Test
    fun `the card says what leaves the phone, Wikipedia is used without a key, and the look-up switch is stored`() {
        show()
        compose.onNodeWithText("Search engine: ${WebSearchSettingsUiState.WIKIPEDIA}").assertExists()
        compose.onNodeWithText(WEB_SEARCH_WHAT_LEAVES, substring = true).assertExists()
        compose.onNodeWithText(BRAVE_KEY_TEXT).assertExists()
        assertTrue(runBlocking { settings.get().factLookup }, "on by default")
        compose.onNodeWithText("Look facts up before a fact check").performClick()
        compose.waitForIdle()
        assertFalse(runBlocking { settings.get().factLookup })
    }

    @Test
    fun `a saved key goes to the vault, the field is emptied, and removing it goes back to Wikipedia`() {
        val viewModel = show()
        compose.onNodeWithText("Save key").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Type or paste your Brave Search key first.").assertExists()

        viewModel.keyField.setTextAndPlaceCursorAtEnd("  brave-owner-key  ")
        compose.onNodeWithText("Save key").performClick()
        compose.waitForIdle()
        assertEquals("brave-owner-key", runBlocking { vault.get(WebSearchKeys.BRAVE_ALIAS) })
        assertEquals("", viewModel.keyField.text.toString(), "the key is not kept on the screen")
        compose.onNodeWithText("Search engine: ${WebSearchSettingsUiState.BRAVE}").assertExists()
        compose.onNodeWithText("brave-owner-key", substring = true).assertDoesNotExist()
        assertEquals("brave-owner-key", runBlocking { WebSearchKeyReader(vault).read() }, "the search reads it for its request")

        compose.onNodeWithText("Remove key").performClick()
        compose.waitForIdle()
        assertNull(runBlocking { vault.get(WebSearchKeys.BRAVE_ALIAS) })
        assertFalse(runBlocking { WebSearchKeyReader(vault).isSet() })
        compose.onNodeWithText("Search engine: ${WebSearchSettingsUiState.WIKIPEDIA}").assertExists()
    }

    @Test
    fun `with Phone operator off the card says nothing is searched until it is turned on`() {
        runBlocking { settings.update { it.copy(operatorEnabled = false) } }
        show()
        compose.onNodeWithText(WEB_SEARCH_OPERATOR_OFF, substring = true).assertExists()
    }

    @Test
    fun `in local-only mode the card says nothing is searched`() {
        runBlocking { settings.update { it.copy(localOnlyMode = true) } }
        show()
        compose.onNodeWithText(WEB_SEARCH_LOCAL_ONLY).assertExists()
    }
}
