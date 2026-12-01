package com.aicontrolcenter.app.di.wiring

import com.aicontrolcenter.app.di.Ports
import com.aicontrolcenter.core.activity.ActivityRecorder
import com.aicontrolcenter.core.agents.AgentManager
import com.aicontrolcenter.core.llm.ProviderManager
import com.aicontrolcenter.core.localbrain.OnPhoneTeam
import kotlinx.coroutines.CoroutineScope

/*
 * "On this phone", the owner's side: the on-phone team and what keeps the registry in step with the model files.
 * AppGraph builds one OnPhoneAssembly after the agent manager and exposes its team; the engine host, the model files
 * and the ON_DEVICE provider are wired in ProductionPorts and AppGraph.productionAdapterFactories.
 */

/**
 * The on-phone team (`core.localbrain.OnPhoneTeam`): which model is the worker and which the checker, giving them to
 * the agents and going back, and the registry records of the installed files (`OnPhoneModels`).
 *
 * Not built yet: [team] says that on-phone models are not available in this build, and nothing is collected. When it
 * is built, this class makes the real team from what it is given: of [ports] the model files (`localModels`), the
 * engine host (`localBrain`), the registry's stores, the settings (the team's record and the on-phone limits live in
 * `FrameworkSettings`), the clock and the ids. Whatever must follow the model files for as long as the app lives (the
 * registry, the activity log's note of a finished download) is collected in [appScope], started here, as the provider
 * re-checks are in `ModelsAssembly`.
 *
 * Everything here is the owner's: nothing agent-facing may hold this assembly or its team (the architecture tests
 * list `OnPhoneTeam` and `LocalModelStore`).
 *
 * @param agentManager changes an agent's model and fallback models, validated and logged.
 * @param providerManager the owner's provider manager, for what goes through it (a refresh of the provider's models).
 * @param activity where the owner's actions are logged.
 * @param appScope lives as long as the process.
 */
@Suppress("UNUSED_PARAMETER")
class OnPhoneAssembly(
    ports: Ports,
    agentManager: AgentManager,
    providerManager: ProviderManager,
    activity: ActivityRecorder,
    appScope: CoroutineScope,
) {
    /** Owner-only: the on-phone team. */
    val team: OnPhoneTeam = OnPhoneTeam.Unavailable
}
