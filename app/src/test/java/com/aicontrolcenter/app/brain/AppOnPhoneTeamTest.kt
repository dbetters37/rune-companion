package com.aicontrolcenter.app.brain

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.app.testing.TestApp
import com.aicontrolcenter.app.testing.serveModel
import com.aicontrolcenter.core.activity.ActivityFilter
import com.aicontrolcenter.core.agents.AgentKind
import com.aicontrolcenter.core.agents.toDraft
import com.aicontrolcenter.core.localbrain.LocalModelFailure
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.core.localbrain.OnPhoneRole
import com.aicontrolcenter.core.localbrain.OnPhoneTeamRules
import com.aicontrolcenter.core.localbrain.OnPhoneTeamState
import com.aicontrolcenter.core.operator.OwnerResult
import com.aicontrolcenter.core.registry.ModelStatus
import com.aicontrolcenter.testkit.LocalBrainSamples
import com.aicontrolcenter.testkit.ScriptedLlmClient
import com.aicontrolcenter.testkit.LocalBrainSamples.checkerEntry
import com.aicontrolcenter.testkit.LocalBrainSamples.workerEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The on-phone team as the app wires it: the registry follows the model files, a downloaded catalogue file takes its
 * suggested role, "Use my on-phone team" and going back change the agents through the agent manager, the downloads
 * and the choices are in the activity log, and "Test this model" keeps its outcome across a restart.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class AppOnPhoneTeamTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun stop() = scope.cancel()

    private fun run(block: suspend () -> Unit) = runBlocking { withTimeout(30_000) { block() } }

    private suspend fun started(): TestApp = TestApp(scope).also { it.graph.start().join() }

    private suspend fun TestApp.download(id: LocalModelId) {
        localModels.startDownload(id)
        localModels.completeDownload(id)
    }

    private suspend fun TestApp.titles(): List<String> = activityLog.recent(ActivityFilter(), limit = 200).map { it.title }

    @Test
    fun `a download registers the on-phone model and makes it the worker by itself, and both are in the log`() = run {
        val app = started()
        app.download(workerEntry.id)

        val provider = assertNotNull(app.providers.get(OnPhoneModels.PROVIDER_ID))
        assertTrue(OnPhoneModels.isOnPhone(provider))
        val record = assertNotNull(app.models.get(OnPhoneModels.modelId(workerEntry.id)))
        assertEquals(ModelStatus.AVAILABLE, record.status)
        assertEquals(OnPhoneTeamState(worker = workerEntry.id), app.settings.get().onPhoneTeam)
        assertEquals(OnPhoneTeamState(worker = workerEntry.id), app.graph.onPhoneTeam.state.first())

        val titles = app.titles()
        assertTrue("Downloading the model file: Sample worker" in titles, titles.toString())
        assertTrue("Model file downloaded: Sample worker" in titles, titles.toString())
        assertTrue("On this phone: Sample worker is now the worker" in titles, titles.toString())

        app.download(checkerEntry.id)
        assertEquals(OnPhoneTeamState(worker = workerEntry.id, checker = checkerEntry.id), app.settings.get().onPhoneTeam)
    }

    @Test
    fun `a second worker download does not take the role away from the chosen one`() = run {
        val app = started()
        app.download(workerEntry.id)
        app.localModels.install(LocalBrainSamples.biggerEntry)
        assertEquals(workerEntry.id, app.settings.get().onPhoneTeam.worker)
    }

    @Test
    fun `Use my on-phone team gives every agent the worker and the Reviewer the checker, and going back restores them`() = run {
        val app = started()
        val before = app.agents.getAll().associate { it.id to (it.modelId to it.fallbackModelIds) }
        assertTrue(before.size >= 2, "the starter team is there")
        val team = app.graph.onPhoneTeam
        assertEquals(OwnerResult.Refused(OnPhoneTeamRules.NO_WORKER), team.use())

        app.download(workerEntry.id)
        app.download(checkerEntry.id)
        val change = assertIs<OwnerResult.Done<*>>(team.use()).value
        assertEquals(before.size, (change as com.aicontrolcenter.core.localbrain.OnPhoneTeamChange).agentsChanged)
        for (agent in app.agents.getAll()) {
            val expected = if (agent.kind == AgentKind.REVIEWER) checkerEntry.id else workerEntry.id
            assertEquals(OnPhoneModels.modelId(expected), agent.modelId, agent.name)
            assertEquals(emptyList(), agent.fallbackModelIds)
        }
        assertTrue(app.settings.get().onPhoneTeam.inUse)
        assertTrue("Using my on-phone team" in app.titles())

        assertIs<OwnerResult.Done<*>>(team.goBack())
        assertEquals(before, app.agents.getAll().associate { it.id to (it.modelId to it.fallbackModelIds) })
        assertEquals(false, app.settings.get().onPhoneTeam.inUse)
        assertTrue("Went back to my other models" in app.titles())
    }

    @Test
    fun `Use my on-phone team leaves no agent with a model or a fallback off the phone, and going back restores the fallbacks`() = run {
        val app = started()
        // Every agent on a cloud model with a cloud fallback, as an owner who used cloud providers would have it.
        val cloud = app.serveModel(ScriptedLlmClient.replies("ok"), name = "Cloud (test)", baseUrl = "https://cloud.example.com/v1", modelName = "cloud-1")
        val spare = app.serveModel(ScriptedLlmClient.replies("ok"), name = "Spare (test)", baseUrl = "https://spare.example.com/v1", modelName = "spare-1")
        for (agent in app.agents.getAll()) {
            app.graph.agentManager.update(agent.id, agent.toDraft().copy(modelId = cloud.id, fallbackModelIds = listOf(spare.id)))
        }
        val before = app.agents.getAll().associate { it.id to (it.modelId to it.fallbackModelIds) }
        assertTrue(before.values.all { it.second == listOf(spare.id) })

        app.download(workerEntry.id)
        app.download(checkerEntry.id)
        assertIs<OwnerResult.Done<*>>(app.graph.onPhoneTeam.use())
        val snapshot = app.graph.registryDirectory.snapshot()
        for (agent in app.agents.getAll()) {
            for (id in listOfNotNull(agent.modelId) + agent.fallbackModelIds) {
                val model = assertNotNull(snapshot.modelsById[id], "${agent.name}: $id is registered")
                assertTrue(OnPhoneModels.isOnPhone(snapshot.provider(model)), "${agent.name} would reach $id, which is not on the phone")
            }
            assertNotNull(agent.modelId, agent.name)
        }

        assertIs<OwnerResult.Done<*>>(app.graph.onPhoneTeam.goBack())
        assertEquals(before, app.agents.getAll().associate { it.id to (it.modelId to it.fallbackModelIds) })
    }

    @Test
    fun `an agent whose change is refused is left as it was and named, and going back still restores the others`() = run {
        val app = started()
        val all = app.agents.getAll()
        // A stored profile that no longer passes the checks: the agent manager refuses any update of it.
        val broken = all.first { it.kind != AgentKind.DIRECTOR }.let { it.copy(name = "x".repeat(500)) }
        app.agents.upsert(broken)
        val before = app.agents.getAll().associate { it.id to (it.modelId to it.fallbackModelIds) }
        app.download(workerEntry.id)

        val change = assertIs<OwnerResult.Done<*>>(app.graph.onPhoneTeam.use()).value as com.aicontrolcenter.core.localbrain.OnPhoneTeamChange
        assertEquals(before.size - 1, change.agentsChanged)
        assertTrue(change.leftAlone.single().contains("was left as it was"), change.leftAlone.toString())
        assertEquals(before[broken.id], app.agents.get(broken.id)!!.let { it.modelId to it.fallbackModelIds })
        assertTrue(app.settings.get().onPhoneTeam.inUse)

        assertIs<OwnerResult.Done<*>>(app.graph.onPhoneTeam.goBack())
        assertEquals(before, app.agents.getAll().associate { it.id to (it.modelId to it.fallbackModelIds) })
    }

    @Test
    fun `choosing another checker while the team is in use gives it to the Reviewer at once`() = run {
        val app = started()
        app.download(workerEntry.id)
        val team = app.graph.onPhoneTeam
        assertIs<OwnerResult.Done<*>>(team.use())
        val reviewer = app.agents.getAll().first { it.kind == AgentKind.REVIEWER }
        assertEquals(OnPhoneModels.modelId(workerEntry.id), app.agents.get(reviewer.id)!!.modelId, "no checker yet: the worker")

        // A checker that arrives while the team is in use takes the role by itself and goes to the Reviewer.
        app.download(checkerEntry.id)
        assertEquals(OnPhoneModels.modelId(checkerEntry.id), app.agents.get(reviewer.id)!!.modelId)

        app.localModels.install(LocalBrainSamples.biggerEntry)
        assertIs<OwnerResult.Done<*>>(team.setRole(OnPhoneRole.CHECKER, LocalBrainSamples.biggerEntry.id))
        assertEquals(OnPhoneModels.modelId(LocalBrainSamples.biggerEntry.id), app.agents.get(reviewer.id)!!.modelId)
        assertTrue("On this phone: Sample bigger is now the checker" in app.titles())
    }

    @Test
    fun `a role refuses a file that is not on the phone`() = run {
        val app = started()
        assertEquals(OwnerResult.Refused(OnPhoneTeamRules.FILE_NOT_INSTALLED), app.graph.onPhoneTeam.setRole(OnPhoneRole.WORKER, workerEntry.id))
    }

    @Test
    fun `deleting a file keeps its record as unavailable and clears its role`() = run {
        val app = started()
        app.download(workerEntry.id)
        app.localModels.delete(workerEntry.id)
        val record = assertNotNull(app.models.get(OnPhoneModels.modelId(workerEntry.id)))
        assertEquals(ModelStatus.UNAVAILABLE, record.status)
        assertNull(app.settings.get().onPhoneTeam.worker)

        // Downloading it again brings the record back.
        app.download(workerEntry.id)
        assertEquals(ModelStatus.AVAILABLE, app.models.get(OnPhoneModels.modelId(workerEntry.id))!!.status)
        assertEquals(workerEntry.id, app.settings.get().onPhoneTeam.worker)
    }

    @Test
    fun `a stopped and a paused download are logged once each, progress writes nothing`() = run {
        val app = started()
        val store = app.localModels
        store.startDownload(workerEntry.id)
        store.progress(workerEntry.id, 10)
        store.progress(workerEntry.id, 20)
        store.pauseDownload(workerEntry.id)
        store.resumeDownload(workerEntry.id)
        store.fail(workerEntry.id, LocalModelFailure.NO_NETWORK)
        val titles = app.titles().filter { "Sample worker" in it }.reversed()
        assertEquals(
            listOf(
                "Downloading the model file: Sample worker",
                "Downloading the model file paused: Sample worker",
                "Downloading the model file again: Sample worker",
                "Downloading the model file stopped: Sample worker",
            ),
            titles,
        )
    }

    @Test
    fun `Test this model runs the engine host's test, logs it, and its outcome comes back after a restart`() = run {
        val app = started()
        app.download(workerEntry.id)
        val model = app.localModels.installed().first()
        val hold = CompletableDeferred<Unit>()
        app.localBrain.holdProbe = hold
        val tests = app.graph.onPhoneAssembly.tests
        tests.start(model)
        assertIs<ModelTestRun.Running>(tests.state.value[model.id])
        hold.complete(Unit)
        val finished = withTimeout(5_000) { tests.state.first { it[model.id] is ModelTestRun.Finished } }[model.id] as ModelTestRun.Finished
        assertTrue(finished.works)
        assertNotNull(finished.result)
        assertTrue(app.titles().any { it == "${ModelTests.TITLE_PREFIX} Sample worker" })

        val again = ModelTests(app.localBrain, scope, app.graph.activityRecorder, app.activityLog, app.clock)
        again.restore()
        val restored = assertIs<ModelTestRun.Finished>(again.state.value[model.id])
        assertTrue(restored.works)
        assertNull(restored.result, "the full report is not kept")
    }

    @Test
    fun `a test can be cancelled`() = run {
        val app = started()
        app.download(workerEntry.id)
        val model = app.localModels.installed().first()
        app.localBrain.holdProbe = CompletableDeferred()
        val tests = app.graph.onPhoneAssembly.tests
        tests.start(model)
        tests.cancel(model.id)
        assertIs<ModelTestRun.Cancelled>(tests.state.value[model.id])
    }
}
