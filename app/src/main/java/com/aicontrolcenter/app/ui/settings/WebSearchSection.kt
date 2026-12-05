package com.aicontrolcenter.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aicontrolcenter.app.ui.components.AppCard
import com.aicontrolcenter.app.ui.components.RowDivider
import com.aicontrolcenter.app.ui.components.RowText
import com.aicontrolcenter.app.ui.components.SectionHeader
import com.aicontrolcenter.app.ui.components.SecretTextField
import com.aicontrolcenter.app.ui.components.SwitchRow
import com.aicontrolcenter.app.ui.theme.Spacing

/**
 * Settings › Web search (5 December 2026): what leaves the phone when agents search the web, the look-up before a fact
 * check, and the owner's optional Brave Search key.
 */
@Composable
fun WebSearchSection(viewModel: WebSearchSettingsViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    if (state.isLoading) return
    Column(modifier = modifier) {
        SectionHeader("Web search")
        AppCard {
            RowText(
                title = "Search engine: ${state.engine}",
                description = when {
                    state.localOnly -> WEB_SEARCH_LOCAL_ONLY
                    state.operatorOff -> "$WEB_SEARCH_OPERATOR_OFF $WEB_SEARCH_WHAT_LEAVES"
                    else -> WEB_SEARCH_WHAT_LEAVES
                },
            )
            RowDivider(Modifier.padding(vertical = Spacing.sm))
            SwitchRow(
                title = "Look facts up before a fact check",
                description = FACT_LOOKUP_SWITCH,
                checked = state.lookupOn,
                onCheckedChange = viewModel::setLookupOn,
            )
            RowDivider(Modifier.padding(vertical = Spacing.sm))
            RowText(title = "Brave Search key (optional)", description = BRAVE_KEY_TEXT)
            if (state.braveKeySet) {
                Text(
                    "A key is saved. It is kept encrypted on this phone and is never shown again.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = Spacing.sm),
                )
            }
            SecretTextField(
                state = viewModel.keyField,
                label = if (state.braveKeySet) "Replace the key" else "Brave Search key",
                modifier = Modifier.padding(top = Spacing.sm),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                Button(onClick = viewModel::saveKey, modifier = Modifier.heightIn(min = 48.dp)) { Text("Save key") }
                if (state.braveKeySet) {
                    OutlinedButton(onClick = viewModel::removeKey, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove key") }
                }
            }
            state.message?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = Spacing.sm).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

/** What leaves the phone when an agent searches. */
const val WEB_SEARCH_WHAT_LEAVES: String =
    "When an agent searches the web, the search words go to the search engine, with this phone's network address. " +
        "The app takes email addresses, web addresses and long numbers out of the words first. Every search is in the " +
        "activity log: the agent's \"Search the web for\" entry with its words, and the request with the place it went to. " +
        "Agents only get search results and pages, never answers from another AI."

/** Said first while Phone operator is off: the web tools need it. */
const val WEB_SEARCH_OPERATOR_OFF: String =
    "Phone operator is off, so agents do not search the web or read web pages, and facts are not looked up. " +
        "Turn on Phone operator above to let them."

/** Said instead while local-only mode is on. */
const val WEB_SEARCH_LOCAL_ONLY: String =
    "Local-only mode is on, so nothing is searched: no search words leave this phone."

/** Under the look-up switch. */
const val FACT_LOOKUP_SWITCH: String =
    "Before checking the facts in a result, the checker picks up to 3 statements it cannot be sure of, and the app " +
        "searches the web for them with the Reviewer's web search tool. What it finds helps the check. A statement nobody " +
        "can confirm is noted, not counted as a mistake. Work that used your files, photos, screen or memories is not " +
        "looked up, so nothing from them goes into search words. Off: results are checked from what the checker already knows."

/** About the Brave key. */
const val BRAVE_KEY_TEXT: String =
    "Without a key, searches use Wikipedia. With your own key from Brave (api.search.brave.com), searches use Brave's " +
        "web search instead, which covers the whole web; Brave then learns the search words and your key. " +
        "The app uses only Brave's plain web search, never its AI answers."
