package com.aicontrolcenter.app.ui.settings

import android.content.res.AssetManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.aicontrolcenter.app.ui.components.AppCard
import com.aicontrolcenter.app.ui.components.ScreenScaffold
import com.aicontrolcenter.app.ui.components.readableWidth
import com.aicontrolcenter.app.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One open-source part the app ships, with its licence text in full. */
data class OpenSourceNotice(val title: String, val fileName: String, val text: String)

/**
 * The licence files the app ships (the engine module's `assets/licences/`): the engine that runs models on this phone is
 * built from these open-source parts, and their licences ask for the text to travel with the app.
 */
object OpenSourceNotices {
    /** Where the files are in the app's assets. */
    const val FOLDER: String = "licences"

    /** The screen's first line. */
    const val INTRO: String =
        "The engine that runs models on this phone is built from these open-source parts. Each one's licence is shown in full."

    /** "llama.cpp-LICENSE.txt" → "llama.cpp": the file's name without the words every file has. */
    fun titleOf(fileName: String): String =
        fileName.removeSuffix(".txt").removeSuffix("-LICENSE").removeSuffix("-NOTICE")

    /** Every licence file, in name order; none when the folder is missing. */
    fun load(assets: AssetManager): List<OpenSourceNotice> =
        (assets.list(FOLDER) ?: emptyArray()).sorted().map { name ->
            val text = assets.open("$FOLDER/$name").use { it.readBytes().toString(Charsets.UTF_8) }
            OpenSourceNotice(titleOf(name), name, text)
        }
}

/** Settings › About › Open-source notices: the list of licences, each opened in place to read it in full. */
@Composable
fun OpenSourceNoticesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val notices by produceState<List<OpenSourceNotice>?>(initialValue = null) {
        value = withContext(Dispatchers.IO) { runCatching { OpenSourceNotices.load(context.assets) }.getOrDefault(emptyList()) }
    }
    ScreenScaffold(title = "Open-source notices", onBack = onBack) { padding ->
        val shown = notices
        if (shown == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@ScreenScaffold
        }
        LazyColumn(
            modifier = Modifier.padding(padding).readableWidth().fillMaxSize(),
            contentPadding = PaddingValues(start = Spacing.screen, end = Spacing.screen, top = Spacing.xs, bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            item(key = "intro") {
                Text(
                    if (shown.isEmpty()) "This build ships no open-source notices." else OpenSourceNotices.INTRO,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(shown, key = { it.fileName }) { notice -> NoticeCard(notice) }
        }
    }
}

@Composable
private fun NoticeCard(notice: OpenSourceNotice) {
    var open by rememberSaveable(notice.fileName) { mutableStateOf(false) }
    AppCard {
        Text(notice.title, style = MaterialTheme.typography.titleMedium)
        Text(notice.fileName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (open) "Hide the licence" else "Show the licence")
        }
        if (open) {
            Text(
                notice.text,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.fillMaxWidth().padding(top = Spacing.xs),
            )
        }
    }
}
