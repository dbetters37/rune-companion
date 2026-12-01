package com.aicontrolcenter.app.di

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.app.testing.TestApp
import com.aicontrolcenter.app.ui.settings.SettingsAnchor
import com.aicontrolcenter.app.ui.shell.AppNavHost
import com.aicontrolcenter.app.ui.shell.OnThisPhoneRoute
import com.aicontrolcenter.app.ui.shell.Section
import com.aicontrolcenter.app.ui.shell.SettingsRoute
import com.aicontrolcenter.app.ui.shell.isTopLevel
import com.aicontrolcenter.app.ui.shell.section
import com.aicontrolcenter.app.ui.theme.AppTheme
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.LocalBrainHost
import com.aicontrolcenter.core.localbrain.LocalModelStart
import com.aicontrolcenter.core.localbrain.LocalModelStore
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.core.localbrain.OnPhoneTeamState
import com.aicontrolcenter.core.registry.ProviderKind
import com.aicontrolcenter.data.DataLayer
import com.aicontrolcenter.data.DatabaseEncryption
import com.aicontrolcenter.framework.llm.Simulator
import com.aicontrolcenter.testkit.LocalBrainSamples
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The seams of "On this phone" in the app's wiring and navigation: the ports and what the graph makes of them, the
 * ON_DEVICE provider among the production adapters, and the route. What is checked here holds whether or not the
 * engine, the provider and the screen behind the seams are built; each of those has its own tests where it lives
 * (`:brain`, `:providers`, `ui/brain`).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class OnPhoneSeamsTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var data: DataLayer? = null

    @After
    fun stop() {
        scope.cancel()
        data?.let { runBlocking { it.close() } }
    }

    @Test
    fun `the graph hands on the ports it was given, and without the Android side they say not available`() = runBlocking {
        val app = TestApp(scope)
        assertSame(app.localBrain, app.graph.localBrain)
        assertSame(app.localModels, app.graph.localModels)

        // Ports as they are when nothing fills them: what a build without the on-phone parts runs with.
        val defaults = app.ports.copy(localBrain = LocalBrainHost.Unavailable, localModels = LocalModelStore.Unavailable)
        val graph = AppGraph(defaults, scope, backgroundContext = EmptyCoroutineContext)
        val said = "On-phone models are not available in this build."
        assertEquals(BrainReadiness.Unavailable(said), graph.localBrain.readiness())
        assertEquals(emptyList(), graph.localModels.catalogue)
        assertEquals(LocalModelStart.Refused(said), graph.localModels.startDownload(LocalBrainSamples.workerEntry.id))
    }

    @Test
    fun `building the production ports starts no engine and no download`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val layer = DataLayer(context, databaseName = "on-phone-seams-test.db", databaseEncryption = DatabaseEncryption.None).also { data = it }
        val ports = createProductionPorts(context, layer)
        assertEquals(emptyList(), ports.localBrain.slots.value)
        assertTrue(ports.localModels.downloads.value.values.none { it.isActive })
    }

    @Test
    fun `the on-device provider is one of the production adapters, and the app's start registers nothing on-phone by itself`() = runBlocking {
        val app = TestApp(scope)
        val factories = productionAdapterFactories(app.ports)
        assertEquals(
            listOf(ProviderKind.SIMULATOR, ProviderKind.OPENAI_COMPATIBLE, ProviderKind.OLLAMA, ProviderKind.GEMINI, ProviderKind.ANTHROPIC, ProviderKind.ON_DEVICE),
            factories.map { it.kind },
        )
        assertEquals(emptyList(), app.localBrain.acquired.toList(), "making the adapters asks for no engine")
        // With no model file on the phone the registry is as it was before: no on-phone provider, no on-phone model.
        app.graph.start().join()
        assertEquals(listOf(Simulator.PROVIDER_ID), app.providers.getAll().map { it.id })
        assertTrue(app.models.getAll().none { OnPhoneModels.isOnPhoneId(it.id) })
        assertEquals(OnPhoneTeamState(), app.settings.get().onPhoneTeam)
        assertEquals(emptyList(), app.localBrain.starts.toList())
    }

    @Test
    fun `the route opens On this phone in the Models section, and Settings can be opened at its On this phone part`() {
        val app = TestApp(scope)
        lateinit var nav: NavHostController
        compose.setContent {
            AppTheme(darkTheme = true) {
                CompositionLocalProvider(LocalAppGraph provides app.graph) {
                    nav = rememberNavController()
                    AppNavHost(nav)
                }
            }
        }
        compose.runOnUiThread { nav.navigate(OnThisPhoneRoute) }
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText("On this phone").fetchSemanticsNodes().isNotEmpty(), "the screen's title")
        assertEquals(Section.MODELS, compose.runOnIdle { nav.currentDestination!!.section() })
        assertFalse(compose.runOnIdle { nav.currentDestination!!.isTopLevel() })
        compose.runOnUiThread { nav.navigate(SettingsRoute(SettingsAnchor.ON_THIS_PHONE)) }
        compose.waitForIdle()
        assertEquals(Section.SETTINGS, compose.runOnIdle { nav.currentDestination!!.section() })
    }
}
