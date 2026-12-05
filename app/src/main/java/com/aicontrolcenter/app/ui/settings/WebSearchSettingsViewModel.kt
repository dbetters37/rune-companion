package com.aicontrolcenter.app.ui.settings

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicontrolcenter.app.operator.OwnerWebSearchKey
import com.aicontrolcenter.core.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What Settings › Web search shows. */
@Immutable
data class WebSearchSettingsUiState(
    val isLoading: Boolean = true,
    /** "Look facts up before a fact check" (`factLookup`). */
    val lookupOn: Boolean = true,
    /** Local-only mode is on: no search leaves the phone, whatever is set here. */
    val localOnly: Boolean = false,
    /** Phone operator is off: the web tools need it, so nothing is searched. */
    val operatorOff: Boolean = false,
    /** A Brave Search key is saved. */
    val braveKeySet: Boolean = false,
    /** Which search engine is used now, in words. */
    val engine: String = WIKIPEDIA,
    val message: String? = null,
) {
    companion object {
        const val WIKIPEDIA = "Wikipedia (no key needed)"
        const val BRAVE = "Brave Search, with your key"
    }
}

/**
 * Settings › Web search (5 December 2026): the look-up before a fact check, and the owner's own Brave Search key. The
 * key is written to the key vault and never read back: the field is emptied once it is saved.
 *
 * @param settings the owner's writer.
 * @param key the owner's Brave key port: saved or removed, never read.
 */
class WebSearchSettingsViewModel(
    private val settings: SettingsRepository,
    private val key: OwnerWebSearchKey,
) : ViewModel() {
    /** The key as it is typed; emptied (with its undo history) once saved. */
    val keyField = TextFieldState()

    private val keySet = MutableStateFlow(false)
    private val message = MutableStateFlow<String?>(null)

    val uiState: StateFlow<WebSearchSettingsUiState> = combine(settings.settings, keySet, message) { current, set, said ->
        WebSearchSettingsUiState(
            isLoading = false,
            lookupOn = current.factLookup,
            localOnly = current.localOnlyMode,
            operatorOff = !current.operatorEnabled,
            braveKeySet = set,
            engine = if (set) WebSearchSettingsUiState.BRAVE else WebSearchSettingsUiState.WIKIPEDIA,
            message = said,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WebSearchSettingsUiState())

    init {
        viewModelScope.launch { keySet.value = safely { key.isSet() } ?: false }
    }

    fun setLookupOn(on: Boolean) {
        viewModelScope.launch {
            if (safely { settings.update { it.copy(factLookup = on) } } == null) message.value = NOT_SAVED
        }
    }

    /** Saves what is in [keyField] as the Brave Search key. */
    fun saveKey() {
        val typed = keyField.text.toString().trim()
        if (typed.isEmpty()) {
            message.value = "Type or paste your Brave Search key first."
            return
        }
        viewModelScope.launch {
            if (safely { key.save(typed) } == null) {
                message.value = NOT_SAVED
                return@launch
            }
            keyField.clearText()
            keyField.undoState.clearHistory()
            keySet.value = true
            message.value = "Key saved. Searches now use Brave Search."
        }
    }

    /** Removes the saved key: searches use Wikipedia again. */
    fun removeKey() {
        viewModelScope.launch {
            if (safely { key.remove() } == null) {
                message.value = NOT_SAVED
                return@launch
            }
            keySet.value = false
            message.value = "Key removed. Searches use Wikipedia again."
        }
    }

    fun messageShown() {
        message.value = null
    }

    private suspend fun <T> safely(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val NOT_SAVED = "That change could not be saved. Try again."
    }
}
