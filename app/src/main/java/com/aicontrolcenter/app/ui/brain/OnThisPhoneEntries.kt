package com.aicontrolcenter.app.ui.brain

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.aicontrolcenter.app.ui.components.AppCard
import com.aicontrolcenter.app.ui.components.SectionHeader
import com.aicontrolcenter.app.ui.icons.AppIcons
import com.aicontrolcenter.app.ui.icons.ChevronRight
import com.aicontrolcenter.app.ui.icons.OnDevice
import com.aicontrolcenter.app.ui.theme.Spacing
import com.aicontrolcenter.core.localbrain.LocalBrainTexts

/*
 * The two ways into "On this phone": a card on Models › Providers and a part of Settings. Both are placed by shared
 * screens (`ProvidersTab`, `SettingsScreen`'s slot), which call the two functions below: keep their signatures.
 */

/** What both entries say about the screen behind them. Honest while nothing is built: the last sentence goes when it works. */
const val ON_THIS_PHONE_ENTRY: String =
    "Models that run on this phone itself: free to use, and nothing leaves the phone. Not available in this build yet."

/** Models › Providers: one card that opens the screen ([onOpen]). */
@Composable
fun OnThisPhoneModelsEntry(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    AppCard(modifier.fillMaxWidth(), onClick = onOpen) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.md), verticalAlignment = Alignment.CenterVertically) {
            Icon(AppIcons.OnDevice, contentDescription = null, tint = MaterialTheme.colorScheme.secondary, modifier = Modifier.size(24.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(LocalBrainTexts.TITLE, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(ON_THIS_PHONE_ENTRY, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(AppIcons.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
    }
}

/** Settings › On this phone: what it is and the way to the screen ([onOpen]). A slot of `SettingsScreen`. */
@Composable
fun OnThisPhoneSettingsSection(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        SectionHeader(LocalBrainTexts.TITLE)
        AppCard {
            Text(ON_THIS_PHONE_ENTRY, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(
                onClick = onOpen,
                modifier = Modifier.fillMaxWidth().padding(top = Spacing.md).heightIn(min = 48.dp),
            ) {
                Icon(AppIcons.OnDevice, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                Text(OPEN_ON_THIS_PHONE, modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
}

/** The Settings button's label. */
const val OPEN_ON_THIS_PHONE: String = "Open On this phone"
