package com.aicontrolcenter.app.ui.brain

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicontrolcenter.app.brain.ModelTestRun
import com.aicontrolcenter.app.brain.ModelTests
import com.aicontrolcenter.app.ui.components.UserMessage
import com.aicontrolcenter.core.localbrain.BrainNotice
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainSlotState
import com.aicontrolcenter.core.localbrain.InstalledLocalModel
import com.aicontrolcenter.core.localbrain.LocalBrainHost
import com.aicontrolcenter.core.localbrain.LocalModelDownload
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.LocalModelStart
import com.aicontrolcenter.core.localbrain.LocalModelStorage
import com.aicontrolcenter.core.localbrain.LocalModelStore
import com.aicontrolcenter.core.localbrain.OnPhoneRole
import com.aicontrolcenter.core.localbrain.OnPhoneTeam
import com.aicontrolcenter.core.localbrain.OnPhoneTeamState
import com.aicontrolcenter.core.operator.OwnerResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A dialog the screen shows before it acts. */
@Immutable
sealed interface OnThisPhoneDialog {
    /** The phone is on mobile data: download anyway? */
    data class MobileData(val id: LocalModelId, val title: String, val size: String, val resume: Boolean) : OnThisPhoneDialog

    data class Delete(val id: LocalModelId, val title: String, val size: String) : OnThisPhoneDialog
}

/**
 * "On this phone": the five set-up steps, the on-phone team, the models with one clear button each, what is loaded,
 * warnings and storage. Everything is read from the ports; every tap goes to the store, the engine host or the team,
 * and a refusal comes back as one sentence ([OnThisPhoneUiState.message]).
 *
 * @param registered the on-phone models the registry holds (also after their file was deleted): "Download again".
 * @param phone the phone's model and Android version, for "Copy report".
 * @param app this app's name and version, for "Copy report".
 */
class OnThisPhoneViewModel(
    private val store: LocalModelStore,
    private val host: LocalBrainHost,
    private val team: OnPhoneTeam,
    private val tests: ModelTests,
    registered: Flow<Set<LocalModelId>> = flowOf(emptySet()),
    private val now: () -> Long = System::currentTimeMillis,
    private val phone: String? = null,
    private val app: String? = null,
) : ViewModel() {

    private data class Local(val dialog: OnThisPhoneDialog? = null, val isBusy: Boolean = false, val message: UserMessage? = null)

    private val local = MutableStateFlow(Local())
    private val storage = MutableStateFlow<LocalModelStorage?>(null)
    private val readiness = MutableStateFlow<BrainReadiness>(BrainReadiness.Ready)
    private var messageCounter = 0L

    private val available = store !== LocalModelStore.Unavailable

    private val installed: Flow<List<InstalledLocalModel>?> = if (available) store.observeInstalled().onStart<List<InstalledLocalModel>?> { emit(null) } else flowOf(emptyList())

    private val files = combine(installed, store.downloads, team.state, registered.onStart { emit(emptySet()) }) { i, d, t, r -> Files(i, d, t, r) }
    private val engine = combine(host.slots, host.notices, readiness, tests.state) { s, n, r, t -> Engine(s, n, r, t) }

    private data class Files(val installed: List<InstalledLocalModel>?, val downloads: Map<LocalModelId, LocalModelDownload>, val team: OnPhoneTeamState, val registered: Set<LocalModelId>)

    private data class Engine(val slots: List<BrainSlotState>, val notices: Set<BrainNotice>, val readiness: BrainReadiness, val tests: Map<LocalModelId, ModelTestRun>)

    val uiState: StateFlow<OnThisPhoneUiState> = combine(files, engine, storage, local) { files, engine, storage, local ->
        val installed = files.installed
        if (installed == null) {
            OnThisPhoneUiState()
        } else {
            onThisPhoneStateOf(
                OnThisPhoneFacts(
                    available = available, catalogue = store.catalogue, installed = installed, downloads = files.downloads,
                    team = files.team, registered = files.registered, slots = engine.slots, notices = engine.notices,
                    readiness = engine.readiness, tests = engine.tests, storage = storage, now = now(),
                ),
            ).copy(dialog = local.dialog, isBusy = local.isBusy, message = local.message)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OnThisPhoneUiState())

    init {
        viewModelScope.launch { readiness.value = runCatching { host.readiness() }.getOrElse { BrainReadiness.Unavailable(it.message ?: "") } }
        // The room used and free, read again whenever a file arrives or goes and when a transfer changes its stage
        // (not on every progress step).
        viewModelScope.launch {
            val changes = if (available) {
                merge(
                    store.observeInstalled().map { list -> list.map { it.id } }.distinctUntilChanged(),
                    store.downloads.map { all -> all.mapValues { it.value::class } }.distinctUntilChanged(),
                )
            } else {
                emptyFlow()
            }
            changes.collect { refreshStorage() }
        }
    }

    private suspend fun refreshStorage() {
        if (!available) return
        storage.value = runCatching { store.storage() }.getOrNull()
    }

    // --- downloads ---

    fun download(id: LocalModelId) = act { answer(id, store.startDownload(id), resume = false) }

    fun pause(id: LocalModelId) = act { store.pauseDownload(id) }

    fun resume(id: LocalModelId) = act { answer(id, store.resumeDownload(id), resume = true) }

    fun cancelDownload(id: LocalModelId) = act {
        store.cancelDownload(id)
        store.dismiss(id)
        refreshStorage()
    }

    /** The owner said yes to mobile data in [OnThisPhoneDialog.MobileData]. */
    fun confirmMobileData() {
        val dialog = local.value.dialog as? OnThisPhoneDialog.MobileData ?: return
        local.update { it.copy(dialog = null) }
        act {
            val result = if (dialog.resume) store.resumeDownload(dialog.id, allowMobileData = true) else store.startDownload(dialog.id, allowMobileData = true)
            answer(dialog.id, result, dialog.resume)
        }
    }

    /** "Use mobile data" on a download that waits for Wi-Fi. */
    fun allowMobileData(id: LocalModelId) = act { answer(id, store.startDownload(id, allowMobileData = true), resume = true) }

    private fun answer(id: LocalModelId, result: LocalModelStart, resume: Boolean) {
        val title = titleOf(id)
        when (result) {
            is LocalModelStart.Started, is LocalModelStart.AlreadyInstalled -> Unit
            is LocalModelStart.NotEnoughSpace -> {
                val files = (result.neededBytes - LocalModelStore.SPARE_BYTES).coerceAtLeast(0)
                say(
                    "There is not enough free room on this phone for $title. What is still to download needs about ${sizeText(files)}, " +
                        "and a little room must stay free, so it needs ${sizeText(result.neededBytes)} free; ${sizeText(result.freeBytes)} is free now. " +
                        "Delete something and try again.",
                )
            }
            is LocalModelStart.OnMobileData ->
                local.update { it.copy(dialog = OnThisPhoneDialog.MobileData(id, title, sizeText(result.sizeBytes), resume)) }
            LocalModelStart.NoNetwork -> say("This phone has no internet connection. Connect to Wi-Fi and tap Download again.")
            is LocalModelStart.Refused -> say(result.sentence)
        }
    }

    // --- installed files ---

    fun askDelete(id: LocalModelId) {
        val model = uiState.value.models.firstOrNull { it.id == id } ?: return
        local.update { it.copy(dialog = OnThisPhoneDialog.Delete(id, model.title, model.size)) }
    }

    fun confirmDelete() {
        val dialog = local.value.dialog as? OnThisPhoneDialog.Delete ?: return
        local.update { it.copy(dialog = null) }
        act {
            // The store does not know engines: stop this model's first. The stop holds (no engine starts on the file while it
            // is deleted); once the file is gone nothing can start on it, so the hold is lifted for a later download.
            host.stop(dialog.id)
            try {
                if (store.delete(dialog.id)) say("${dialog.title} was deleted from this phone.")
            } finally {
                host.allowAgain(dialog.id)
            }
            refreshStorage()
        }
    }

    fun dismissDialog() = local.update { it.copy(dialog = null) }

    /** "Add a model file from this phone": [contentUri] is what the system's file picker returned. */
    fun addFile(contentUri: String) = act {
        when (val result = store.importFile(contentUri)) {
            is LocalModelStart.Started, is LocalModelStart.AlreadyInstalled -> Unit
            is LocalModelStart.NotEnoughSpace -> say(
                "There is not enough free room on this phone for that file: it needs ${sizeText(result.neededBytes)} free, and ${sizeText(result.freeBytes)} is free.",
            )
            is LocalModelStart.Refused -> say(result.sentence)
            else -> say("The file could not be added.")
        }
    }

    fun pickerUnavailable() = say("This phone has no file picker, so a file cannot be added here.")

    // --- roles and the team ---

    fun useAs(id: LocalModelId, role: OnPhoneRole) = act {
        when (val result = team.setRole(role, id)) {
            is OwnerResult.Done -> say("${titleOf(id)} is now the ${role.title.lowercase()}.")
            is OwnerResult.Refused -> say(result.reason)
        }
    }

    fun useTeam() = act {
        when (val result = team.use()) {
            is OwnerResult.Done -> {
                val change = result.value
                say(
                    buildString {
                        append("Your on-phone team is in use. ")
                        append(if (change.agentsChanged == 1) "1 agent changed." else "${change.agentsChanged} agents changed.")
                        if (change.checkerIsWorker) append(" The Reviewer uses the worker too, because no checker is on this phone.")
                        change.leftAlone.forEach { append(" ").append(it) }
                    },
                )
            }
            is OwnerResult.Refused -> say(result.reason)
        }
    }

    fun goBack() = act {
        when (val result = team.goBack()) {
            is OwnerResult.Done -> say((listOf("Your agents use their other models again.") + result.value.leftAlone).joinToString(" "))
            is OwnerResult.Refused -> say(result.reason)
        }
    }

    // --- engines and tests ---

    fun stopModel(id: LocalModelId) = act {
        host.stop(id)
        say("${titleOf(id)} is stopped. Work that needs it waits until you tap \"Test this model\" on it, which starts it again.")
    }

    fun test(id: LocalModelId) = act {
        val model = store.installed().firstOrNull { it.id == id }
        if (model == null) say("That model's file is not on this phone.") else tests.start(model)
    }

    fun cancelTest(id: LocalModelId) = tests.cancel(id)

    /** The plain-text report of [id]'s last test, for the clipboard; null when there is none in this start of the app. */
    fun report(id: LocalModelId): String? {
        val run = tests.state.value[id] as? ModelTestRun.Finished ?: return null
        val result = run.result ?: return null
        return result.report(modelTitle = titleOf(id), phone = phone, app = app)
    }

    fun reportCopied() = say("The report is copied. Paste it into a message to whoever helps you.")

    fun messageShown() = local.update { it.copy(message = null) }

    private fun say(text: String) = local.update { it.copy(message = UserMessage(text, ++messageCounter)) }

    private fun titleOf(id: LocalModelId): String =
        uiState.value.models.firstOrNull { it.id == id }?.title ?: store.catalogue.firstOrNull { it.id == id }?.title ?: id.value

    private fun act(block: suspend () -> Unit) {
        viewModelScope.launch {
            local.update { it.copy(isBusy = true) }
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                say("That did not work: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                local.update { it.copy(isBusy = false) }
            }
        }
    }
}
