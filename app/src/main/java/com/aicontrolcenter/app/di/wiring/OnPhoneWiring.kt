package com.aicontrolcenter.app.di.wiring

import com.aicontrolcenter.app.brain.AppOnPhoneTeam
import com.aicontrolcenter.app.brain.ModelDownloadLog
import com.aicontrolcenter.app.brain.ModelTests
import com.aicontrolcenter.app.di.Ports
import com.aicontrolcenter.core.activity.ActivityRecorder
import com.aicontrolcenter.core.agents.AgentManager
import com.aicontrolcenter.core.llm.ProviderManager
import com.aicontrolcenter.core.localbrain.LocalModelStore
import com.aicontrolcenter.core.localbrain.OnPhoneTeam
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/*
 * "On this phone", the owner's side: the on-phone team and what keeps the registry in step with the model files.
 * AppGraph builds one OnPhoneAssembly after the agent manager and exposes its team; the engine host, the model files
 * and the ON_DEVICE provider are wired in ProductionPorts and AppGraph.productionAdapterFactories.
 */

/**
 * The on-phone team (`core.localbrain.OnPhoneTeam`): which model is the worker and which the checker, giving them to
 * the agents and going back, and the registry records of the installed files (`OnPhoneModels`).
 *
 * For as long as the app lives it follows the model files in [appScope]: every change of the installed files brings
 * the registry and the team in step ([AppOnPhoneTeam.syncRegistry]; the first read of the files also lets the store go
 * on with a download the phone interrupted), and every download is written into the activity log as the owner's own
 * action ([ModelDownloadLog]). In a build without the model store nothing is collected and the team says that
 * on-phone models are not available.
 *
 * Everything here is the owner's: nothing agent-facing may hold this assembly or its team (the architecture tests
 * list `OnPhoneTeam` and `LocalModelStore`).
 *
 * @param agentManager changes an agent's model and fallback models, validated and logged.
 * @param providerManager the owner's provider manager (not needed: the records are written straight to the registry's
 *   stores, as the rules in `OnPhoneModels` say; kept for the constructor the graph calls).
 * @param activity where the owner's actions are logged.
 * @param appScope lives as long as the process.
 */
class OnPhoneAssembly(
    ports: Ports,
    agentManager: AgentManager,
    @Suppress("UNUSED_PARAMETER") providerManager: ProviderManager,
    activity: ActivityRecorder,
    appScope: CoroutineScope,
) {
    private val available = ports.localModels !== LocalModelStore.Unavailable

    private val appTeam: AppOnPhoneTeam? = if (!available) {
        null
    } else {
        AppOnPhoneTeam(
            models = ports.localModels, agents = ports.agents, agentManager = agentManager, providers = ports.providers,
            registry = ports.models, settings = ports.settings, activity = activity, clock = ports.clock,
            suggested = { id -> ports.localModels.catalogue.firstOrNull { it.id == id }?.suggestedRole },
        )
    }

    /** Owner-only: the on-phone team. */
    val team: OnPhoneTeam = appTeam ?: OnPhoneTeam.Unavailable

    /** Owner-only: "Test this model" for the whole app; a test goes on when the owner leaves the screen. */
    val tests: ModelTests = ModelTests(ports.localBrain, appScope, activity, ports.activityLog, ports.clock)

    init {
        val real = appTeam
        if (real != null) {
            val store = ports.localModels
            appScope.launch {
                guarded { store.observeInstalled().collect { installed -> guarded { real.syncRegistry(installed) } } }
            }
            val log = ModelDownloadLog(store, activity)
            appScope.launch {
                guarded { store.downloads.collect { guarded { log.onChange(it) } } }
            }
            appScope.launch { guarded { tests.restore() } }
        }
    }

    /** A failure of one sync or one log line never ends the collection (the next change tries again). */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            // Kept quiet: the registry and the log catch up at the next change.
        }
    }
}
