package com.aicontrolcenter.app.di

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.app.testing.AppRobot
import com.aicontrolcenter.app.testing.TestApp
import com.aicontrolcenter.app.ui.brain.ON_THIS_PHONE_ENTRY
import com.aicontrolcenter.app.ui.brain.OPEN_ON_THIS_PHONE
import com.aicontrolcenter.app.ui.settings.SettingsAnchor
import com.aicontrolcenter.app.ui.shell.AppNavHost
import com.aicontrolcenter.app.ui.shell.OnThisPhoneRoute
import com.aicontrolcenter.app.ui.shell.Section
import com.aicontrolcenter.app.ui.shell.SettingsRoute
import com.aicontrolcenter.app.ui.shell.isTopLevel
import com.aicontrolcenter.app.ui.shell.section
import com.aicontrolcenter.app.ui.theme.AppTheme
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRequest
import com.aicontrolcenter.core.llm.LlmException
import com.aicontrolcenter.core.llm.ProviderConnection
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainSockets
import com.aicontrolcenter.core.localbrain.LocalBrainHost
import com.aicontrolcenter.core.localbrain.LocalBrainTexts
import com.aicontrolcenter.core.localbrain.LocalModelStart
import com.aicontrolcenter.core.localbrain.LocalModelStore
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.core.localbrain.OnPhoneRole
import com.aicontrolcenter.core.localbrain.OnPhoneTeam
import com.aicontrolcenter.core.localbrain.OnPhoneTeamState
import com.aicontrolcenter.core.operator.OwnerResult
import com.aicontrolcenter.core.registry.ConnectionStatus
import com.aicontrolcenter.core.registry.ProviderKind
import com.aicontrolcenter.data.DataLayer
import com.aicontrolcenter.data.DatabaseEncryption
import com.aicontrolcenter.framework.llm.Simulator
import com.aicontrolcenter.testkit.LocalBrainSamples
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The seams of "On this phone" before its parts are built: the ports and what the graph makes of them, the ON_DEVICE
 * provider in the production adapters, the route with its empty screen, and the two ways into it. Everything says
 * plainly that on-phone models are not available in this build, and nothing else in the app changes.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class OnPhoneSeamsTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var robot: AppRobot? = null
    private var data: DataLayer? = null

    @After
    fun stop() {
        robot?.close()
        scope.cancel()
        data?.let { runBlocking { it.close() } }
    }

    private fun shown(text: String): Boolean = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    // --- wiring ---

    @Test
    fun `without the parts every port says that on-phone models are not available`() = runBlocking {
        val defaults = TestApp(scope).ports.copy(localBrain = LocalBrainHost.Unavailable, localModels = LocalModelStore.Unavailable)
        val graph = AppGraph(defaults, scope, backgroundContext = kotlin.coroutines.EmptyCoroutineContext)
        val said = "On-phone models are not available in this build."
        assertEquals(BrainReadiness.Unavailable(said), graph.localBrain.readiness())
        assertEquals(emptyList(), graph.localModels.catalogue)
        assertEquals(LocalModelStart.Refused(said), graph.localModels.startDownload(LocalBrainSamples.workerEntry.id))
        assertSame(OnPhoneTeam.Unavailable, graph.onPhoneTeam)
        assertEquals(OnPhoneTeamState(), graph.onPhoneTeam.state.first())
        assertEquals(OwnerResult.Refused(said), graph.onPhoneTeam.use())
        assertEquals(OwnerResult.Refused(said), graph.onPhoneTeam.setRole(OnPhoneRole.WORKER, LocalBrainSamples.worker.id))
    }

    @Test
    fun `the production ports carry the engine and the model files, both not available yet`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val layer = DataLayer(context, databaseName = "on-phone-seams-test.db", databaseEncryption = DatabaseEncryption.None).also { data = it }
        val ports = createProductionPorts(context, layer)
        assertEquals(BrainReadiness.Unavailable(LocalBrainTexts.UNAVAILABLE), ports.localBrain.readiness())
        assertEquals(emptyList(), ports.localModels.installed())
        assertSame(BrainSockets.LoopbackOnly, ports.brainSockets)
    }

    @Test
    fun `the on-device provider is one of the production adapters and says the same`() = runBlocking {
        val app = TestApp(scope)
        val factories = productionAdapterFactories(app.ports)
        assertEquals(
            listOf(ProviderKind.SIMULATOR, ProviderKind.OPENAI_COMPATIBLE, ProviderKind.OLLAMA, ProviderKind.GEMINI, ProviderKind.ANTHROPIC, ProviderKind.ON_DEVICE),
            factories.map { it.kind },
        )
        val adapter = factories.last().create(ProviderConnection(OnPhoneModels.provider(now = 1), apiKey = null))
        val request = ChatRequest(model = "sample-worker", messages = listOf(ChatMessage.user("Hello")))
        assertEquals(LocalBrainTexts.UNAVAILABLE, assertFailsWith<LlmException.Unsupported> { adapter.client.chat(request) }.message)
        assertEquals(ConnectionStatus.ERROR, adapter.checkHealth().status)
        assertEquals(emptyList(), app.localBrain.acquired.toList(), "no engine was asked for")
        // The app's own start-up registers no on-phone provider and no on-phone model: the registry is as before.
        app.graph.start().join()
        assertEquals(listOf(Simulator.PROVIDER_ID), app.providers.getAll().map { it.id })
        assertTrue(app.models.getAll().none { OnPhoneModels.isOnPhoneId(it.id) })
        assertEquals(OnPhoneTeamState(), app.settings.get().onPhoneTeam)
    }

    // --- the route and the empty screen ---

    @Test
    fun `the route opens the empty screen in the Models section, with one honest sentence and nothing to tap but Back`() {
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
        assertTrue(shown("On this phone"))
        assertTrue(shown(LocalBrainTexts.UNAVAILABLE))
        assertEquals(Section.MODELS, compose.runOnIdle { nav.currentDestination!!.section() })
        assertFalse(compose.runOnIdle { nav.currentDestination!!.isTopLevel() })
        val clickable = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()
        assertEquals(1, clickable.size, "only the back arrow can be tapped")
        // Settings can be opened scrolled to its "On this phone" part.
        compose.runOnUiThread { nav.navigate(SettingsRoute(SettingsAnchor.ON_THIS_PHONE)) }
        compose.waitForIdle()
        assertEquals(Section.SETTINGS, compose.runOnIdle { nav.currentDestination!!.section() })
    }

    // --- the two ways in ---

    @Test
    fun `Models leads to On this phone, and Back returns`() {
        val app = AppRobot(compose).given { graph.start().join() }.launch().also { robot = it }
        app.openSectionViaMore("Models")
            .assertShown("On this phone")
            .assertShown(ON_THIS_PHONE_ENTRY)
            .tapItemContaining(ON_THIS_PHONE_ENTRY)
            .assertShown(LocalBrainTexts.UNAVAILABLE)
            .assertNotShown("Add provider")
            .back()
            .assertShown("Add provider")
            .assertShown("Find servers on this phone")
    }

    @Test
    fun `Settings leads to On this phone`() {
        val app = AppRobot(compose).given { graph.start().join() }.launch().also { robot = it }
        app.openSectionViaMore("Settings")
            .scrollTo(OPEN_ON_THIS_PHONE)
            .assertShown(ON_THIS_PHONE_ENTRY)
            .tap(OPEN_ON_THIS_PHONE)
            .assertShown(LocalBrainTexts.UNAVAILABLE)
            .back()
            .assertShown(OPEN_ON_THIS_PHONE)
    }
}
