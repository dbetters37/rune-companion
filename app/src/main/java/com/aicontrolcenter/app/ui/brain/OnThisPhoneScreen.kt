package com.aicontrolcenter.app.ui.brain

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.aicontrolcenter.app.BuildConfig
import com.aicontrolcenter.app.di.LocalAppGraph
import com.aicontrolcenter.app.ui.components.AppCard
import com.aicontrolcenter.app.ui.components.ConfirmDialog
import com.aicontrolcenter.app.ui.components.InfoBanner
import com.aicontrolcenter.app.ui.components.NeutralChip
import com.aicontrolcenter.app.ui.components.RowDivider
import com.aicontrolcenter.app.ui.components.ScreenScaffold
import com.aicontrolcenter.app.ui.components.SectionHeader
import com.aicontrolcenter.app.ui.components.icon
import com.aicontrolcenter.app.ui.components.readableWidth
import com.aicontrolcenter.app.ui.icons.AppIcons
import com.aicontrolcenter.app.ui.icons.ChevronRight
import com.aicontrolcenter.app.ui.icons.Copy
import com.aicontrolcenter.app.ui.icons.Download
import com.aicontrolcenter.app.ui.icons.Import
import com.aicontrolcenter.app.ui.icons.OnDevice
import com.aicontrolcenter.app.ui.icons.Pause
import com.aicontrolcenter.app.ui.icons.StatusNotDone
import com.aicontrolcenter.app.ui.icons.Stop
import com.aicontrolcenter.app.ui.theme.Spacing
import com.aicontrolcenter.app.ui.theme.StatusTone
import com.aicontrolcenter.app.ui.theme.appColors
import com.aicontrolcenter.core.ModelId
import com.aicontrolcenter.core.localbrain.LocalBrainTexts
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.core.localbrain.OnPhoneRole
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/*
 * "On this phone": the screen of the models that run on the phone itself. Reached from Models and from Settings
 * (OnThisPhoneEntries.kt). From the top: what this is, the five set-up steps, the on-phone team, warnings, the models
 * with one clear main button each, what is loaded now and the room the files take. Its words come from
 * OnThisPhoneState.kt.
 */

/**
 * Where the screen leads; supplied by the navigation shell (`AppNavHost`), which calls this constructor: keep it.
 *
 * @param onOpenModel the registry's page of an on-phone model (its name, notes, speed and reliability).
 * @param onOpenAgents the Agents section, to see which model each agent uses after the team was changed.
 * @param onOpenSettings Settings, scrolled to its "On this phone" part.
 */
class OnThisPhoneNavigation(
    val onBack: () -> Unit,
    val onOpenModel: (ModelId) -> Unit = {},
    val onOpenAgents: () -> Unit = {},
    val onOpenSettings: () -> Unit = {},
)

/** What the screen's buttons do. */
class OnThisPhoneActions(
    val onDownload: (LocalModelId) -> Unit = {},
    val onPause: (LocalModelId) -> Unit = {},
    val onContinue: (LocalModelId) -> Unit = {},
    val onCancelDownload: (LocalModelId) -> Unit = {},
    val onUseMobileData: (LocalModelId) -> Unit = {},
    val onTest: (LocalModelId) -> Unit = {},
    val onCancelTest: (LocalModelId) -> Unit = {},
    val onCopyReport: (LocalModelId) -> Unit = {},
    val onUseAs: (LocalModelId, OnPhoneRole) -> Unit = { _, _ -> },
    val onDelete: (LocalModelId) -> Unit = {},
    val onUseTeam: () -> Unit = {},
    val onGoBack: () -> Unit = {},
    val onStop: (LocalModelId) -> Unit = {},
    val onAddFile: () -> Unit = {},
    val onConfirmDialog: () -> Unit = {},
    val onDismissDialog: () -> Unit = {},
    val onMessageShown: () -> Unit = {},
)

/** The route's screen, as the navigation shell shows it: this signature is what `AppNavHost` calls. */
@Composable
fun OnThisPhoneRoute(navigation: OnThisPhoneNavigation) {
    val graph = LocalAppGraph.current
    val viewModel = viewModel {
        OnThisPhoneViewModel(
            store = graph.localModels,
            host = graph.localBrain,
            team = graph.onPhoneTeam,
            tests = graph.onPhoneAssembly.tests,
            registered = graph.ports.models.observeAll().map { list -> list.mapNotNullTo(HashSet()) { OnPhoneModels.localId(it) } }.distinctUntilChanged(),
            now = { graph.clock.now() },
            phone = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}",
            app = "AI Control Center ${BuildConfig.VERSION_NAME}",
        )
    }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { viewModel.addFile(it.toString()) } }
    OnThisPhoneScreen(
        state = state,
        navigation = navigation,
        actions = OnThisPhoneActions(
            onDownload = viewModel::download,
            onPause = viewModel::pause,
            onContinue = viewModel::resume,
            onCancelDownload = viewModel::cancelDownload,
            onUseMobileData = viewModel::allowMobileData,
            onTest = viewModel::test,
            onCancelTest = viewModel::cancelTest,
            onCopyReport = { id ->
                viewModel.report(id)?.let { report ->
                    scope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Model test report", report)))
                        viewModel.reportCopied()
                    }
                }
            },
            onUseAs = viewModel::useAs,
            onDelete = viewModel::askDelete,
            onUseTeam = viewModel::useTeam,
            onGoBack = viewModel::goBack,
            onStop = viewModel::stopModel,
            onAddFile = {
                try {
                    picker.launch(arrayOf("*/*"))
                } catch (_: ActivityNotFoundException) {
                    viewModel.pickerUnavailable()
                }
            },
            onConfirmDialog = {
                when (state.dialog) {
                    is OnThisPhoneDialog.MobileData -> viewModel.confirmMobileData()
                    is OnThisPhoneDialog.Delete -> viewModel.confirmDelete()
                    null -> Unit
                }
            },
            onDismissDialog = viewModel::dismissDialog,
            onMessageShown = viewModel::messageShown,
        ),
    )
}

/** The rows of the screen, in order: a step of the checklist scrolls to its row by [key]. */
private sealed interface PhoneRow {
    val key: String

    data object Intro : PhoneRow { override val key = "intro" }
    data object Checklist : PhoneRow { override val key = "checklist" }
    data object Team : PhoneRow { override val key = TEAM_KEY }
    data class Header(val title: String) : PhoneRow { override val key = "header:$title" }
    data class Warning(val index: Int, val warning: WarningUi) : PhoneRow { override val key = "warning:$index" }
    data class Model(val card: ModelCardUi) : PhoneRow { override val key = modelKey(card.id) }
    data object NothingLoaded : PhoneRow { override val key = "nothing-loaded" }
    data class Loaded(val model: LoadedModelUi) : PhoneRow { override val key = "loaded:${model.id.value}" }
    data object Storage : PhoneRow { override val key = "storage" }
}

private const val TEAM_KEY = "team"

private fun modelKey(id: LocalModelId) = "model:${id.value}"

private fun rowsOf(state: OnThisPhoneUiState): List<PhoneRow> = buildList {
    add(PhoneRow.Intro)
    add(PhoneRow.Checklist)
    add(PhoneRow.Team)
    if (state.warnings.isNotEmpty()) {
        add(PhoneRow.Header(WARNINGS_TITLE))
        state.warnings.forEachIndexed { i, w -> add(PhoneRow.Warning(i, w)) }
    }
    add(PhoneRow.Header(MODELS_TITLE))
    state.models.forEach { add(PhoneRow.Model(it)) }
    add(PhoneRow.Header(LOADED_TITLE))
    if (state.loaded.isEmpty()) add(PhoneRow.NothingLoaded) else state.loaded.forEach { add(PhoneRow.Loaded(it)) }
    add(PhoneRow.Header(STORAGE_TITLE))
    add(PhoneRow.Storage)
}

const val WARNINGS_TITLE: String = "Warnings"
const val MODELS_TITLE: String = "Models"
const val LOADED_TITLE: String = "Loaded now"
const val STORAGE_TITLE: String = "Storage"
const val TEAM_TITLE: String = "Your on-phone team"
const val USE_TEAM_LABEL: String = "Use my on-phone team"
const val GO_BACK_LABEL: String = "Go back to my other models"
const val ADD_FILE_LABEL: String = "Add a model file from this phone"
const val COPY_REPORT_LABEL: String = "Copy report"
const val NOTHING_LOADED: String =
    "No model is loaded. A model loads when an agent or a test needs it, and is unloaded again after a while without work, to free memory."
const val ADD_FILE_NOTE: String =
    "For a model file you already have on this phone. The app cannot check a file you add, and agents may work badly with it."

@Composable
fun OnThisPhoneScreen(state: OnThisPhoneUiState, navigation: OnThisPhoneNavigation, actions: OnThisPhoneActions = OnThisPhoneActions()) {
    ScreenScaffold(title = LocalBrainTexts.TITLE, onBack = navigation.onBack, message = state.message, onMessageShown = actions.onMessageShown) { padding ->
        if (!state.available) {
            Column(Modifier.padding(padding).readableWidth().fillMaxSize().padding(start = Spacing.screen, end = Spacing.screen, top = Spacing.lg)) {
                Text(LocalBrainTexts.UNAVAILABLE, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            }
            return@ScreenScaffold
        }
        val rows = rowsOf(state)
        val list = rememberLazyListState()
        val scope = rememberCoroutineScope()
        fun scrollTo(key: String) {
            val index = rows.indexOfFirst { it.key == key }
            if (index >= 0) scope.launch { list.animateScrollToItem(index) }
        }
        LazyColumn(
            state = list,
            modifier = Modifier.padding(padding).readableWidth().fillMaxSize(),
            contentPadding = PaddingValues(start = Spacing.screen, end = Spacing.screen, top = Spacing.lg, bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            items(rows, key = { it.key }) { row ->
                when (row) {
                    PhoneRow.Intro -> Intro()
                    PhoneRow.Checklist -> if (state.isLoading) {
                        AppCard { Text("Reading what is on this phone…", style = MaterialTheme.typography.bodyMedium) }
                    } else {
                        ChecklistCard(state.checklist) { step -> scrollTo(step.target?.let(::modelKey) ?: TEAM_KEY) }
                    }
                    PhoneRow.Team -> state.team?.let { TeamCard(it, actions, navigation.onOpenAgents) }
                    is PhoneRow.Header -> SectionHeader(row.title, Modifier.padding(top = Spacing.sm))
                    is PhoneRow.Warning -> InfoBanner(row.warning.text, tone = row.warning.tone)
                    is PhoneRow.Model -> ModelCard(row.card, actions)
                    PhoneRow.NothingLoaded -> Text(NOTHING_LOADED, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    is PhoneRow.Loaded -> LoadedRow(row.model, actions.onStop)
                    PhoneRow.Storage -> StorageCard(state.storage, actions.onAddFile)
                }
            }
        }
        when (val dialog = state.dialog) {
            is OnThisPhoneDialog.MobileData -> ConfirmDialog(
                title = "Download on mobile data?",
                message = "This phone is on mobile data, not Wi-Fi. ${dialog.title} is ${dialog.size}: downloading it can use up your " +
                    "data plan or cost money. On Wi-Fi it costs nothing.",
                confirmLabel = "Use mobile data",
                dismissLabel = "Wait for Wi-Fi",
                onConfirm = actions.onConfirmDialog,
                onDismiss = actions.onDismissDialog,
                cautionary = true,
                icon = AppIcons.Download,
            )
            is OnThisPhoneDialog.Delete -> ConfirmDialog(
                title = "Delete ${dialog.title}?",
                message = "Its file (${dialog.size}) is removed from this phone. Agents that use it cannot work until you download it again " +
                    "or go back to your other models.",
                confirmLabel = "Delete",
                onConfirm = actions.onConfirmDialog,
                onDismiss = actions.onDismissDialog,
                destructive = true,
                icon = AppIcons.Delete,
            )
            null -> Unit
        }
    }
}

@Composable
private fun Intro() {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        ON_THIS_PHONE_INTRO.forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun ChecklistCard(checklist: PhoneChecklistUi, onStep: (PhoneStepUi) -> Unit) {
    AppCard {
        Text(PHONE_SETUP_TITLE, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.semantics { heading() })
        Row(
            modifier = Modifier.padding(top = Spacing.xs).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            if (checklist.allDone) Icon(AppIcons.StatusReady, contentDescription = null, tint = appColors.ready, modifier = Modifier.size(textSize(20.sp)))
            Text(checklist.summary, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        }
        checklist.steps.forEach { step ->
            RowDivider(Modifier.padding(vertical = Spacing.xs))
            StepRow(step) { onStep(step) }
        }
    }
}

@Composable
private fun StepRow(step: PhoneStepUi, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = Spacing.touchTarget)
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClickLabel = step.step.destination, onClick = onClick)
            .clearAndSetSemantics { contentDescription = step.spoken }
            .padding(vertical = Spacing.sm),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        Box(
            modifier = Modifier.size(textSize(28.sp)).background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(step.step.number.toString(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Text(step.step.title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            val tone = if (step.done) StatusTone.READY else StatusTone.INFO
            StatusLine(if (step.done) AppIcons.StatusReady else AppIcons.StatusNotDone, step.statusLabel, tone)
            step.hint?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Icon(AppIcons.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterVertically).size(24.dp))
    }
}

/** An icon and words in the tone's colour, never colour alone; the icon grows with the font. */
@Composable
private fun StatusLine(icon: ImageVector, text: String, tone: StatusTone, modifier: Modifier = Modifier) {
    val color = appColors.status(tone)
    Row(modifier, verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.padding(top = textSize(1.sp)).size(textSize(18.sp)))
        Text(text, style = MaterialTheme.typography.titleSmall, color = color)
    }
}

@Composable
private fun TeamCard(team: TeamUi, actions: OnThisPhoneActions, onOpenAgents: () -> Unit) {
    AppCard {
        Text(TEAM_TITLE, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.semantics { heading() })
        if (team.inUse) StatusLine(StatusTone.READY.icon, "In use", StatusTone.READY, Modifier.padding(top = Spacing.xs))
        Column(Modifier.padding(top = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            RoleLine(OnPhoneRole.WORKER.title, team.worker)
            RoleLine(OnPhoneRole.CHECKER.title, team.checker)
        }
        Text(team.sentence, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = Spacing.sm))
        if (team.inUse) {
            OutlinedButton(onClick = actions.onGoBack, modifier = Modifier.fillMaxWidth().padding(top = Spacing.md).heightIn(min = Spacing.touchTarget)) {
                Text(GO_BACK_LABEL)
            }
            TextButton(onClick = onOpenAgents, modifier = Modifier.heightIn(min = Spacing.touchTarget)) { Text("See which model each agent uses") }
        } else {
            Button(onClick = actions.onUseTeam, enabled = team.canUse, modifier = Modifier.fillMaxWidth().padding(top = Spacing.md).heightIn(min = Spacing.touchTarget)) {
                Icon(AppIcons.OnDevice, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                Text(USE_TEAM_LABEL, modifier = Modifier.padding(start = Spacing.sm))
            }
        }
    }
}

@Composable
private fun RoleLine(role: String, model: String) {
    Row(Modifier.semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Text("$role:", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(model, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelCard(card: ModelCardUi, actions: OnThisPhoneActions) {
    AppCard {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Text(
                card.title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            Text(card.size, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (card.roles.isNotEmpty()) {
            FlowRow(Modifier.padding(top = Spacing.xs), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                card.roles.forEach { NeutralChip(it) }
            }
        }
        Text(card.description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = Spacing.xs))
        card.licence?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = Spacing.xs)) }
        Column(Modifier.padding(top = Spacing.md).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            StatusLine(card.tone.icon, card.status, card.tone)
        }
        card.progress?.let { progress ->
            if (progress >= 0f) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm))
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm))
            }
        }
        card.note?.let { InfoBanner(it, modifier = Modifier.padding(top = Spacing.sm)) }
        card.test?.let { TestPart(card.id, it, actions.onCopyReport) }
        val main = card.actions.firstOrNull()
        if (main != null) {
            Button(
                onClick = { act(card.id, main, actions) },
                modifier = Modifier.fillMaxWidth().padding(top = Spacing.md).heightIn(min = Spacing.touchTarget),
            ) {
                Icon(iconOf(main), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                Text(mainLabel(card, main), modifier = Modifier.padding(start = Spacing.sm))
            }
        }
        val others = card.actions.drop(1)
        if (others.isNotEmpty()) {
            FlowRow(Modifier.padding(top = Spacing.xs), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                others.forEach { action ->
                    val destructive = action == ModelAction.DELETE || action == ModelAction.CANCEL_DOWNLOAD
                    TextButton(
                        onClick = { act(card.id, action, actions) },
                        modifier = Modifier.heightIn(min = Spacing.touchTarget),
                        colors = if (destructive) ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error) else ButtonDefaults.textButtonColors(),
                    ) { Text(action.label) }
                }
            }
        }
    }
}

/** The main button's words: the size on Download, "Test again" once a test has finished. */
private fun mainLabel(card: ModelCardUi, main: ModelAction): String = when {
    main == ModelAction.DOWNLOAD -> card.downloadLabel
    main == ModelAction.TEST && card.test?.running == false -> TEST_AGAIN_LABEL
    else -> main.label
}

const val TEST_AGAIN_LABEL: String = "Test again"

private fun act(id: LocalModelId, action: ModelAction, actions: OnThisPhoneActions) = when (action) {
    ModelAction.DOWNLOAD, ModelAction.DOWNLOAD_AGAIN -> actions.onDownload(id)
    ModelAction.PAUSE -> actions.onPause(id)
    ModelAction.CONTINUE, ModelAction.TRY_AGAIN -> actions.onContinue(id)
    ModelAction.USE_MOBILE_DATA -> actions.onUseMobileData(id)
    ModelAction.CANCEL_DOWNLOAD -> actions.onCancelDownload(id)
    ModelAction.TEST -> actions.onTest(id)
    ModelAction.CANCEL_TEST -> actions.onCancelTest(id)
    ModelAction.USE_AS_WORKER -> actions.onUseAs(id, OnPhoneRole.WORKER)
    ModelAction.USE_AS_CHECKER -> actions.onUseAs(id, OnPhoneRole.CHECKER)
    ModelAction.DELETE -> actions.onDelete(id)
}

private fun iconOf(action: ModelAction): ImageVector = when (action) {
    ModelAction.DOWNLOAD, ModelAction.DOWNLOAD_AGAIN, ModelAction.USE_MOBILE_DATA -> AppIcons.Download
    ModelAction.PAUSE -> AppIcons.Pause
    ModelAction.CONTINUE, ModelAction.TRY_AGAIN, ModelAction.TEST -> AppIcons.Play
    ModelAction.CANCEL_DOWNLOAD, ModelAction.CANCEL_TEST -> AppIcons.Stop
    ModelAction.USE_AS_WORKER, ModelAction.USE_AS_CHECKER -> AppIcons.OnDevice
    ModelAction.DELETE -> AppIcons.Delete
}

/** The outcome of "Test this model": the verdict first, what was measured, and Copy report where it is seen. */
@Composable
private fun TestPart(id: LocalModelId, test: ModelTestUi, onCopy: (LocalModelId) -> Unit) {
    RowDivider(Modifier.padding(top = Spacing.md, bottom = Spacing.sm))
    Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        if (test.running) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                CircularProgressIndicator(modifier = Modifier.size(textSize(18.sp)), strokeWidth = 2.dp)
                Text("Testing this model…", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            }
        } else {
            val tone = if (test.works) StatusTone.READY else StatusTone.ATTENTION
            StatusLine(tone.icon, "Test: ${test.verdict.orEmpty()}", tone)
            test.whenText?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        test.lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface) }
    }
    if (test.canCopy) {
        FilledTonalButton(onClick = { onCopy(id) }, modifier = Modifier.padding(top = Spacing.sm).heightIn(min = Spacing.touchTarget)) {
            Icon(AppIcons.Copy, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
            Text(COPY_REPORT_LABEL, modifier = Modifier.padding(start = Spacing.sm))
        }
        Text(
            "The report holds what was measured and this phone's details, for whoever helps you.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun LoadedRow(model: LoadedModelUi, onStop: (LocalModelId) -> Unit) {
    AppCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(model.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                StatusLine(model.tone.icon, model.state, model.tone)
            }
            if (model.canStop) {
                OutlinedButton(
                    onClick = { onStop(model.id) },
                    modifier = Modifier.heightIn(min = Spacing.touchTarget).semantics { contentDescription = "Stop ${model.title}" },
                ) {
                    Icon(AppIcons.Stop, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                    Text("Stop", modifier = Modifier.padding(start = Spacing.sm))
                }
            }
        }
    }
}

@Composable
private fun StorageCard(storage: String?, onAddFile: () -> Unit) {
    AppCard {
        Text(storage ?: "Reading the room on this phone…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        OutlinedButton(onClick = onAddFile, modifier = Modifier.fillMaxWidth().padding(top = Spacing.md).heightIn(min = Spacing.touchTarget)) {
            Icon(AppIcons.Import, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
            Text(ADD_FILE_LABEL, modifier = Modifier.padding(start = Spacing.sm))
        }
        Text(ADD_FILE_NOTE, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = Spacing.xs))
    }
}

/** [size] in dp, so an icon beside text grows with the owner's font size as the text does. */
@Composable
private fun textSize(size: TextUnit): Dp = with(LocalDensity.current) { size.toDp() }
