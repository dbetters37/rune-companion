package com.aicontrolcenter.testkit

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.agents.AgentKind
import com.aicontrolcenter.core.agents.AgentProfile
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainNotice
import com.aicontrolcenter.core.localbrain.BrainPhase
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainStartException
import com.aicontrolcenter.core.localbrain.BrainStartFailure
import com.aicontrolcenter.core.localbrain.BrainStop
import com.aicontrolcenter.core.localbrain.LocalBrainTexts
import com.aicontrolcenter.core.localbrain.LocalModelDownload
import com.aicontrolcenter.core.localbrain.LocalModelFailure
import com.aicontrolcenter.core.localbrain.LocalModelFileCheck
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.LocalModelOrigin
import com.aicontrolcenter.core.localbrain.LocalModelStart
import com.aicontrolcenter.core.localbrain.LocalModelStore
import com.aicontrolcenter.core.localbrain.LocalModelWait
import com.aicontrolcenter.core.localbrain.OnPhoneRole
import com.aicontrolcenter.core.localbrain.OnPhoneTeamRules
import com.aicontrolcenter.core.localbrain.ReadOnlyLocalModels
import com.aicontrolcenter.core.operator.OwnerResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The on-phone fakes behave as the contracts say, so tests written against them hold against the real parts. */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalBrainFakesTest {
    private val worker = LocalBrainSamples.worker
    private val checker = LocalBrainSamples.checker

    // --- the engine host ---

    @Test
    fun `an engine starts once, is reused for an equal spec and shows its phases`() = runTest {
        val host = FakeLocalBrainHost { currentTime }
        host.loadMillis = 4_000
        host.processMemoryBytes = 3_000_000_000
        assertEquals(emptyList(), host.slots.value)

        val first = async { host.acquire(worker.toSpec()) }
        runCurrent()
        assertEquals(listOf(BrainPhase.LOADING), host.slots.value.map { it.phase })
        val lease = first.await()
        assertEquals(4_000, currentTime, "the time to load passes inside acquire")
        val slot = host.slots.value.single()
        assertEquals(0, slot.slot)
        assertEquals(worker.id, slot.modelId)
        assertEquals(BrainPhase.BUSY, slot.phase)
        assertEquals(3_000_000_000, slot.processMemoryBytes)
        assertEquals(BrainEndpoint.UnixSocket("/fake/brain/sample-worker.sock"), lease.endpoint)
        assertNull(lease.stopped.value)

        lease.close()
        lease.close()
        assertEquals(BrainPhase.READY, host.slots.value.single().phase)
        host.acquire(worker.toSpec()).use { again -> assertEquals(lease.spec, again.spec) }
        assertEquals(4_000, currentTime, "a loaded engine is handed out at once")
        assertEquals(1, host.starts.size)
        assertEquals(2, host.acquired.size)

        // Another spec of the same model is another engine in the same slot.
        host.acquire(worker.toSpec(threads = 2)).close()
        assertEquals(2, host.starts.size)
        assertEquals(listOf(0), host.slots.value.map { it.slot })
    }

    @Test
    fun `one generation at a time - a second caller waits for the first lease, whatever its model`() = runTest {
        val host = FakeLocalBrainHost()
        val first = host.acquire(worker.toSpec())
        val second = async { host.acquire(checker.toSpec()) }
        runCurrent()
        assertFalse(second.isCompleted, "the checker waits while the worker answers")
        assertEquals(1, host.openLeases.size)
        first.close()
        val lease = second.await()
        assertEquals(listOf(BrainPhase.READY, BrainPhase.BUSY), host.slots.value.map { it.phase })
        assertEquals(listOf(0, 1), host.slots.value.map { it.slot })

        // A caller that gives up while waiting leaves the queue; the next one is served.
        val impatient = launch { host.acquire(worker.toSpec()) }
        runCurrent()
        impatient.cancel()
        lease.close()
        host.acquire(worker.toSpec()).close()
        assertEquals(0, host.openLeases.size)

        // A third model takes the slot not used longest; its engine gives way.
        val third = LocalBrainSamples.installed(LocalBrainSamples.biggerEntry)
        host.acquire(third.toSpec()).close()
        assertEquals(setOf(worker.id, third.id), host.slots.value.map { it.modelId }.toSet())
    }

    @Test
    fun `a start fails in each typed way and the slot says why`() = runTest {
        val host = FakeLocalBrainHost()
        val expected = mapOf(
            BrainStartFailure.FILE_MISSING to BrainStop.START_REFUSED,
            BrainStartFailure.NOT_ENOUGH_MEMORY to BrainStop.LOW_MEMORY,
            BrainStartFailure.START_REFUSED to BrainStop.START_REFUSED,
            BrainStartFailure.STOPPED_WHILE_LOADING to BrainStop.CRASHED_WHILE_LOADING,
            BrainStartFailure.COULD_NOT_CONNECT to BrainStop.COULD_NOT_CONNECT,
        )
        for ((failure, stop) in expected) {
            host.startFailures += failure
            val thrown = assertFailsWith<BrainStartException> { host.acquire(worker.toSpec()) }
            assertEquals(failure, thrown.failure)
            assertEquals(failure.sentence, thrown.message)
            assertEquals(stop, thrown.stopped?.why)
            val slot = host.slots.value.single()
            assertEquals(BrainPhase.STOPPED, slot.phase)
            assertEquals(stop, slot.stopped?.why)
        }
        // The turn was given back each time: the next start works.
        host.acquire(worker.toSpec()).close()
        assertEquals(BrainPhase.READY, host.slots.value.single().phase)

        host.ready = BrainReadiness.Unavailable(LocalBrainTexts.UNAVAILABLE)
        assertEquals(BrainStartFailure.UNAVAILABLE, assertFailsWith<BrainStartException> { host.acquire(worker.toSpec()) }.failure)
        assertFalse(host.probe(worker.toSpec()).works)
    }

    @Test
    fun `an engine the phone ends shows in its slot and in the open lease`() = runTest {
        val host = FakeLocalBrainHost()
        val lease = host.acquire(worker.toSpec())
        host.kill(worker.id, BrainStop.LOW_MEMORY, detail = "REASON_LOW_MEMORY")
        assertEquals(BrainStop.LOW_MEMORY, lease.stopped.value?.why)
        assertEquals("REASON_LOW_MEMORY", host.slots.value.single().stopped?.detail)
        lease.close()
        assertEquals(BrainPhase.STOPPED, host.slots.value.single().phase)
        // The next call starts it again.
        host.acquire(worker.toSpec()).close()
        assertEquals(2, host.starts.size)

        // Ended while it loads: the start fails with the reason.
        val hold = CompletableDeferred<Unit>()
        host.holdLoading = hold
        host.kill(worker.id, BrainStop.ASKED)
        val loading = async { runCatching { host.acquire(worker.toSpec()) } }
        runCurrent()
        assertEquals(BrainPhase.LOADING, host.slots.value.single().phase)
        host.kill(worker.id, BrainStop.CRASHED_WHILE_LOADING)
        hold.complete(Unit)
        val failure = assertIs<BrainStartException>(loading.await().exceptionOrNull())
        assertEquals(BrainStartFailure.STOPPED_WHILE_LOADING, failure.failure)
        assertEquals(BrainStop.CRASHED_WHILE_LOADING, failure.stopped?.why)
    }

    @Test
    fun `the owner's Stop ends an engine, and Stop all also fails the callers that wait`() = runTest {
        val host = FakeLocalBrainHost()
        val lease = host.acquire(worker.toSpec())
        val waiting = async { runCatching { host.acquire(checker.toSpec()) } }
        runCurrent()
        host.stopAll()
        assertEquals(BrainStop.ASKED, lease.stopped.value?.why)
        lease.close()
        assertEquals(BrainStartFailure.STOPPED_BY_OWNER, assertIs<BrainStartException>(waiting.await().exceptionOrNull()).failure)
        assertEquals(listOf("*"), host.stopCalls.toList())

        host.acquire(checker.toSpec()).close()
        host.stop(checker.id)
        assertEquals(BrainStop.ASKED, host.slots.value.first { it.modelId == checker.id }.stopped?.why)
        host.stop(LocalModelId("unknown"))
        assertEquals(listOf("*", "sample-checker", "unknown"), host.stopCalls.toList())
    }

    @Test
    fun `Test this model waits its turn and answers what the test scripted`() = runTest {
        val host = FakeLocalBrainHost { 42 }
        host.noticeSet.value = setOf(BrainNotice.ONE_MODEL_AT_A_TIME)
        val lease = host.acquire(worker.toSpec())
        val probe = async { host.probe(checker.toSpec()) }
        runCurrent()
        assertFalse(probe.isCompleted)
        lease.close()
        val result = probe.await()
        assertTrue(result.works)
        assertEquals(42, result.at)
        assertEquals(checker.id, result.spec.modelId)
        assertEquals(setOf(BrainNotice.ONE_MODEL_AT_A_TIME), host.notices.value)

        host.probeResult = { LocalBrainSamples.workingProbe(it).copy(usedTool = false) }
        assertFalse(host.probe(worker.toSpec()).works)
        assertEquals(2, host.probes.size)
    }

    // --- the model store ---

    @Test
    fun `a download walks waiting, running, verifying and done, and the file is then installed`() = runTest {
        val store = FakeLocalModelStore()
        val id = LocalBrainSamples.workerEntry.id
        assertEquals(emptyList(), store.installed())
        assertNull(store.find(id))
        assertEquals(LocalModelStart.Started(id), store.startDownload(id))
        assertEquals(LocalModelStart.Started(id), store.startDownload(id), "a second tap changes nothing")
        assertEquals(listOf(id), store.started.toList())
        assertIs<LocalModelDownload.Waiting>(store.downloads.value.getValue(id))

        store.waitFor(id, LocalModelWait.NETWORK)
        assertEquals(LocalModelWait.NETWORK, (store.downloads.value.getValue(id) as LocalModelDownload.Waiting).why)
        store.progress(id, 1_000_000_000, bytesPerSecond = 9_000_000)
        val running = assertIs<LocalModelDownload.Running>(store.downloads.value.getValue(id))
        assertEquals(1_000_000_000L to 2_740_937_888L, running.bytesDone to running.bytesTotal)
        assertEquals(1_000_000_000, store.storage().usedBytes)

        store.pauseDownload(id)
        assertEquals(LocalModelDownload.Paused(id, 1_000_000_000, 2_740_937_888), store.downloads.value[id])
        assertEquals(LocalModelStart.Started(id), store.resumeDownload(id))
        assertEquals(1_000_000_000, (store.downloads.value.getValue(id) as LocalModelDownload.Waiting).bytesDone)

        store.verifying(id)
        assertTrue(store.downloads.value.getValue(id).isActive)
        assertNull(store.find(id), "not offered before the check passed")
        val model = store.finish(id)
        assertEquals(LocalModelDownload.Done(id, model), store.downloads.value[id])
        assertEquals(listOf(model), store.observeInstalled().first())
        assertEquals(model, ReadOnlyLocalModels(store).find(id))
        assertEquals(LocalModelStart.AlreadyInstalled(model), store.startDownload(id))
        assertEquals(LocalModelFileCheck.INTACT, store.verify(id))
        store.dismiss(id)
        assertEquals(emptyMap(), store.downloads.value)
        assertEquals(2_740_937_888, store.storage().usedBytes)

        assertTrue(store.delete(id))
        assertFalse(store.delete(id))
        assertEquals(LocalModelFileCheck.MISSING, store.verify(id))
        assertEquals(listOf(id), store.deleted.toList())
    }

    @Test
    fun `a start is refused for room, mobile data, an unknown file, or as the test says`() = runTest {
        val store = FakeLocalModelStore()
        val id = LocalBrainSamples.checkerEntry.id
        store.freeBytes = 5_000_000_000
        assertEquals(LocalModelStart.NotEnoughSpace(5_154_941_280 + LocalModelStore.SPARE_BYTES, 5_000_000_000), store.startDownload(id))
        store.freeBytes = 64_000_000_000
        store.onMobileData = true
        assertEquals(LocalModelStart.OnMobileData(5_154_941_280), store.startDownload(id))
        assertEquals(LocalModelStart.Started(id), store.startDownload(id, allowMobileData = true))
        assertIs<LocalModelStart.Refused>(store.startDownload(LocalModelId("not-offered")))
        store.nextStart = LocalModelStart.NoNetwork
        assertEquals(LocalModelStart.NoNetwork, store.resumeDownload(id))

        // A wrong file is deleted and starts from nothing; a lost connection goes on from where it stopped.
        store.progress(id, 2_000_000_000)
        store.fail(id, LocalModelFailure.NO_NETWORK, detail = "SocketException")
        val lost = assertIs<LocalModelDownload.Failed>(store.downloads.value.getValue(id))
        assertTrue(lost.resumable)
        assertEquals(2_000_000_000, lost.bytesDone)
        store.onMobileData = false
        store.resumeDownload(id)
        store.progress(id, 5_154_941_280)
        store.fail(id, LocalModelFailure.WRONG_FILE)
        val wrong = assertIs<LocalModelDownload.Failed>(store.downloads.value.getValue(id))
        assertFalse(wrong.resumable)
        assertEquals(0, wrong.bytesDone)
        assertEquals("The downloaded file is not the expected one, so it was deleted.", wrong.why.sentence)
        store.cancelDownload(id)
        assertEquals(LocalModelDownload.Cancelled(id), store.downloads.value[id])
        assertEquals(emptyList(), store.installed())
    }

    @Test
    fun `a file the owner adds is copied under an id of its own and installed with default settings`() = runTest {
        val store = FakeLocalModelStore()
        val started = assertIs<LocalModelStart.Started>(store.importFile("content://com.android.providers.downloads.documents/document/My%20Model.Q4.gguf"))
        assertEquals(LocalModelId("file-my-20model.q4"), started.id)
        assertTrue(store.downloads.value.getValue(started.id).fromThisPhone)
        val model = store.completeDownload(started.id)
        assertEquals(LocalModelOrigin.ADDED_BY_OWNER, model.origin)
        assertFalse(model.scoredByUs)
        assertEquals(8_192, model.settings.contextWindow)
        assertEquals(listOf(model), store.installed())
        // The same name again gets another id.
        val second = assertIs<LocalModelStart.Started>(store.importFile("content://com.android.providers.downloads.documents/document/My%20Model.Q4.gguf"))
        assertEquals(LocalModelId("file-my-20model.q4-2"), second.id)
        assertEquals(2, store.imported.size)
    }

    @Test
    fun `reads of the installed files wait for storage instead of answering none`() = runTest {
        val store = FakeLocalModelStore(installed = listOf(worker))
        val hold = CompletableDeferred<Unit>()
        store.holdReads = hold
        val found = async { store.find(worker.id) }
        runCurrent()
        assertFalse(found.isCompleted)
        hold.complete(Unit)
        assertEquals(worker, found.await())
    }

    // --- the on-phone team ---

    private fun agent(id: String, kind: AgentKind) = AgentProfile(id = AgentId(id), name = id, kind = kind, createdAt = 1, updatedAt = 1)

    @Test
    fun `the fake team follows the rules over the installed files and records what it would assign`() = runTest {
        val store = FakeLocalModelStore(installed = listOf(worker))
        val team = FakeOnPhoneTeam(store)
        team.agents = listOf(agent("agt_director", AgentKind.DIRECTOR), agent("agt_reviewer", AgentKind.REVIEWER))

        assertEquals(OwnerResult.Refused(OnPhoneTeamRules.NO_WORKER), team.use())
        assertEquals(OwnerResult.Refused(OnPhoneTeamRules.FILE_NOT_INSTALLED), team.setRole(OnPhoneRole.CHECKER, checker.id))
        assertIs<OwnerResult.Done<*>>(team.setRole(OnPhoneRole.WORKER, worker.id))
        val used = assertIs<OwnerResult.Done<*>>(team.use()).value as com.aicontrolcenter.core.localbrain.OnPhoneTeamChange
        assertEquals(2, used.agentsChanged)
        assertTrue(used.checkerIsWorker)
        assertTrue(team.state.first().inUse)
        assertEquals(setOf(team.modelIdOf(worker.id)), team.agents.map { it.modelId }.toSet())

        // The checker arrives: the Reviewer gets it at once, because the team is in use.
        store.install(checker)
        team.setRole(OnPhoneRole.CHECKER, checker.id)
        assertEquals(team.modelIdOf(checker.id), team.agents.first { it.kind == AgentKind.REVIEWER }.modelId)
        assertEquals(3, team.assignments.size)

        team.refuseNext = "Not now."
        assertEquals(OwnerResult.Refused("Not now."), team.goBack())
        val back = assertIs<OwnerResult.Done<*>>(team.goBack()).value as com.aicontrolcenter.core.localbrain.OnPhoneTeamChange
        assertEquals(2, back.agentsChanged)
        assertFalse(back.state.inUse)
        assertTrue(team.agents.all { it.modelId == null })
        assertEquals(listOf("use", "setRole CHECKER sample-checker", "setRole WORKER sample-worker", "use", "setRole CHECKER sample-checker", "goBack", "goBack"), team.calls.toList())
    }

    @Test
    fun `a fake team without a store accepts any file`() = runTest {
        val team = FakeOnPhoneTeam()
        assertIs<OwnerResult.Done<*>>(team.setRole(OnPhoneRole.WORKER, LocalModelId("anything")))
        assertIs<OwnerResult.Done<*>>(team.use())
        advanceUntilIdle()
        assertEquals(LocalModelId("anything"), team.current.value.worker)
    }
}
