package com.aicontrolcenter.app.ui.brain

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicontrolcenter.app.brain.ModelTestRun
import com.aicontrolcenter.app.testing.MainDispatcherRule
import com.aicontrolcenter.app.testing.TestApp
import com.aicontrolcenter.core.localbrain.LocalModelDownload
import com.aicontrolcenter.core.localbrain.LocalModelStart
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.core.localbrain.OnPhoneRole
import com.aicontrolcenter.testkit.LocalBrainSamples.checkerEntry
import com.aicontrolcenter.testkit.LocalBrainSamples.workerEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The view model of "On this phone" over the app's graph with the fake store and engine host. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class OnThisPhoneViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val collectors = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun stop() {
        collectors.cancel()
        scope.cancel()
    }

    private fun run(block: suspend () -> Unit) = runBlocking { withTimeout(30_000) { block() } }

    private suspend fun world(): Pair<TestApp, OnThisPhoneViewModel> {
        val app = TestApp(scope)
        app.graph.start().join()
        val graph = app.graph
        val vm = OnThisPhoneViewModel(
            store = graph.localModels, host = graph.localBrain, team = graph.onPhoneTeam, tests = graph.onPhoneAssembly.tests,
            registered = app.models.observeAll().map { list -> list.mapNotNullTo(HashSet()) { OnPhoneModels.localId(it) } },
            now = { app.clock.current }, phone = "Test phone, Android 15", app = "AI Control Center test",
        )
        collectors.launch { vm.uiState.collect {} }
        return app to vm
    }

    private suspend fun OnThisPhoneViewModel.settled(check: (OnThisPhoneUiState) -> Boolean): OnThisPhoneUiState =
        withTimeout(5_000) { uiState.first { !it.isLoading && check(it) } }

    @Test
    fun `the screen loads with the catalogue, nothing done and the room on the phone`() = run {
        val (_, vm) = world()
        val state = vm.settled { it.storage != null }
        assertEquals(listOf(workerEntry.id, checkerEntry.id, com.aicontrolcenter.testkit.LocalBrainSamples.biggerEntry.id), state.models.map { it.id })
        assertEquals("0 of 5 done", state.checklist.summary)
        assertTrue(state.storage!!.startsWith("No model files on this phone yet."))
    }

    @Test
    fun `Download starts the transfer, and on mobile data asks first, then downloads with mobile data allowed`() = run {
        val (app, vm) = world()
        vm.settled { true }
        app.localModels.onMobileData = true
        vm.download(workerEntry.id)
        val dialog = assertIs<OnThisPhoneDialog.MobileData>(vm.settled { it.dialog != null }.dialog)
        assertEquals("Sample worker", dialog.title)
        assertEquals("2.7\u00A0GB", dialog.size)
        assertTrue(app.localModels.started.isEmpty())

        vm.confirmMobileData()
        assertEquals(listOf(workerEntry.id), app.localModels.started.toList())
        val state = vm.settled { it.models.first().actions.first() == ModelAction.PAUSE }
        assertNull(state.dialog)

        app.localModels.completeDownload(workerEntry.id)
        val done = vm.settled { it.checklist.steps[0].done }
        assertEquals("1 of 5 done", done.checklist.summary)
        assertEquals("Sample worker", done.team!!.worker)
        val withRoom = vm.settled { it.storage?.startsWith("Model files use") == true }
        assertTrue(withRoom.storage!!.startsWith("Model files use 2.7\u00A0GB."), withRoom.storage)
    }

    @Test
    fun `not enough room is said in one sentence with both sizes`() = run {
        val (app, vm) = world()
        vm.settled { true }
        app.localModels.freeBytes = 1_000_000_000
        vm.download(checkerEntry.id)
        val text = vm.settled { it.message != null }.message!!.text
        assertTrue(text.startsWith("There is not enough free room on this phone for Sample checker. What is still to download needs about 5.2\u00A0GB"), text)
        assertTrue(text.contains("so it needs 6.2\u00A0GB free; 1.0\u00A0GB is free now."), text)
    }

    @Test
    fun `Pause, Continue and Cancel go to the store`() = run {
        val (app, vm) = world()
        vm.settled { true }
        vm.download(workerEntry.id)
        app.localModels.progress(workerEntry.id, 1_000_000)
        vm.pause(workerEntry.id)
        assertIs<LocalModelDownload.Paused>(app.localModels.downloads.value[workerEntry.id])
        assertEquals(listOf(ModelAction.CONTINUE, ModelAction.CANCEL_DOWNLOAD), vm.settled { it.models[0].actions.first() == ModelAction.CONTINUE }.models[0].actions)
        vm.resume(workerEntry.id)
        assertTrue(app.localModels.downloads.value[workerEntry.id]!!.isActive)
        vm.cancelDownload(workerEntry.id)
        assertEquals(listOf(ModelAction.DOWNLOAD), vm.settled { it.models[0].actions == listOf(ModelAction.DOWNLOAD) }.models[0].actions)
    }

    @Test
    fun `Delete asks first, stops the model's engine and deletes the file`() = run {
        val (app, vm) = world()
        vm.settled { true }
        vm.download(workerEntry.id)
        app.localModels.completeDownload(workerEntry.id)
        vm.settled { it.checklist.steps[0].done }
        vm.askDelete(workerEntry.id)
        val dialog = assertIs<OnThisPhoneDialog.Delete>(vm.settled { it.dialog != null }.dialog)
        assertEquals("Sample worker", dialog.title)
        vm.confirmDelete()
        assertEquals(listOf(workerEntry.id.value), app.localBrain.stopCalls.toList())
        assertEquals(listOf(workerEntry.id), app.localModels.deleted.toList())
        val after = vm.settled { it.message != null }
        assertEquals("Sample worker was deleted from this phone.", after.message!!.text)
        // Its record is still in the registry: the card offers Download again.
        assertEquals(ModelAction.DOWNLOAD_AGAIN, vm.settled { it.models[0].actions.first() == ModelAction.DOWNLOAD_AGAIN }.models[0].actions.first())
    }

    @Test
    fun `Test this model shows the verdict and the report is ready to copy, with the phone and the app`() = run {
        val (app, vm) = world()
        vm.settled { true }
        vm.download(workerEntry.id)
        app.localModels.completeDownload(workerEntry.id)
        vm.settled { it.checklist.steps[0].done }
        vm.test(workerEntry.id)
        val state = vm.settled { it.models[0].test?.verdict != null }
        assertEquals("Works.", state.models[0].test!!.verdict)
        assertTrue(state.checklist.steps[2].done)
        val report = assertNotNull(vm.report(workerEntry.id))
        assertTrue(report.contains("Sample worker"))
        assertTrue(report.contains("Test phone, Android 15"))
        assertTrue(report.contains("AI Control Center test"))
        vm.reportCopied()
        assertTrue(vm.settled { it.message != null }.message!!.text.startsWith("The report is copied."))
        assertIs<ModelTestRun.Finished>(app.graph.onPhoneAssembly.tests.state.value[workerEntry.id])
    }

    @Test
    fun `Use my on-phone team and going back say what changed`() = run {
        val (app, vm) = world()
        vm.settled { true }
        vm.useTeam()
        assertEquals("Choose a worker first: download a model and tap \"Use as worker\".", vm.settled { it.message != null }.message!!.text)
        vm.messageShown()

        vm.download(workerEntry.id)
        app.localModels.completeDownload(workerEntry.id)
        vm.settled { it.team?.canUse == true }
        vm.useTeam()
        val used = vm.settled { it.message != null && it.team!!.inUse }
        val agents = app.agents.getAll().size
        assertEquals(
            "Your on-phone team is in use. $agents agents changed. The Reviewer uses the worker too, because no checker is on this phone.",
            used.message!!.text,
        )
        assertTrue(used.checklist.steps[4].done)
        vm.messageShown()

        vm.goBack()
        val back = vm.settled { it.message != null && !it.team!!.inUse }
        assertEquals("Your agents use their other models again.", back.message!!.text)
    }

    @Test
    fun `Use as checker gives the role and says so`() = run {
        val (app, vm) = world()
        vm.settled { true }
        app.localModels.install(com.aicontrolcenter.testkit.LocalBrainSamples.biggerEntry)
        vm.useAs(com.aicontrolcenter.testkit.LocalBrainSamples.biggerEntry.id, OnPhoneRole.CHECKER)
        assertEquals("Sample bigger is now the checker.", vm.settled { it.message != null }.message!!.text)
        assertEquals(com.aicontrolcenter.testkit.LocalBrainSamples.biggerEntry.id, app.settings.get().onPhoneTeam.checker)
    }

    @Test
    fun `a file added from the phone is copied by the store`() = run {
        val (app, vm) = world()
        vm.settled { true }
        vm.addFile("content://downloads/my-model.gguf")
        assertEquals(listOf("content://downloads/my-model.gguf"), app.localModels.imported.toList())
        app.localModels.nextStart = LocalModelStart.Refused("That file is not a model file.")
        vm.addFile("content://downloads/photo.jpg")
        assertEquals("That file is not a model file.", vm.settled { it.message != null }.message!!.text)
    }
}
