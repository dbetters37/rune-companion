package com.aicontrolcenter.app.ui.brain

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.aicontrolcenter.app.ui.components.ScreenScaffold
import com.aicontrolcenter.app.ui.components.readableWidth
import com.aicontrolcenter.app.ui.theme.Spacing
import com.aicontrolcenter.core.ModelId
import com.aicontrolcenter.core.localbrain.LocalBrainTexts

/*
 * "On this phone": the screen of the models that run on the phone itself. Reached from Models and from Settings
 * (OnThisPhoneEntries.kt). Not built yet: the screen says so in one sentence and offers nothing to tap.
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

/** The route's screen, as the navigation shell shows it: this signature is what `AppNavHost` calls. */
@Composable
fun OnThisPhoneRoute(navigation: OnThisPhoneNavigation) {
    OnThisPhoneScreen(onBack = navigation.onBack)
}

@Composable
fun OnThisPhoneScreen(onBack: () -> Unit) {
    ScreenScaffold(title = LocalBrainTexts.TITLE, onBack = onBack) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .readableWidth()
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = Spacing.screen, end = Spacing.screen, top = Spacing.lg, bottom = Spacing.xl),
        ) {
            Text(
                LocalBrainTexts.UNAVAILABLE,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
