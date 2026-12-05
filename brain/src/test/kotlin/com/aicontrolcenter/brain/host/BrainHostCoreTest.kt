package com.aicontrolcenter.brain.host

import com.aicontrolcenter.brain.engine.EngineChannel
import com.aicontrolcenter.brain.engine.EnginePhase
import com.aicontrolcenter.core.localbrain.BrainEndpoint
import com.aicontrolcenter.core.localbrain.BrainNotice
import com.aicontrolcenter.core.localbrain.BrainPhase
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainStartException
import com.aicontrolcenter.core.localbrain.BrainStartFailure
import com.aicontrolcenter.core.localbrain.BrainStop
import com.aicontrolcenter.core.localbrain.LocalModelId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The engine host's rules, against fake engine processes and a fake phone. */
@OptIn(ExperimentalCoroutinesApi::class)
class BrainHostCoreTest {
    private val engines = FakeEngines()
    private val phone = FakePhone()
    private val safeModes = SafeModes(file = { null }, buildStamp = { "1" })
    private var keys = 0

    private fun TestScope.host(timings: HostTimings = HostTimings()): BrainHostCore = BrainHostCore(
        launcher = engines, phone = phone, client = engines, scope = backgroundScope, now = { testScheduler.currentTime },
        safeModes = safeModes, newKey = { "k".repeat(42) + (keys++ % 10) }, timings = timings,
    )

    // --- starting and lending ---

    @Test
    fun `a model is started in its own process and lent over the socket file`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        assertEquals(emptyList(), host.slots.value)

        val lease = host.acquire(worker)

        val process = engines.of(0)
        assertEquals(BrainEndpoint.UnixSocket(phone.socketPath(0)), lease.endpoint)
        assertEquals(EngineChannel.SocketFile(phone.socketPath(0)), process.request?.channel)
        assertEquals("worker", process.request?.modelId)
        assertEquals(16_384, process.request?.contextWindow)
        assertEquals(6, process.request?.threads, "the fast cores of an eight-core phone, at most six")
        assertEquals(false, process.request?.safeMode)
        val slot = host.slots.value.single()
        assertEquals(BrainPhase.BUSY, slot.phase)
        assertEquals(0, slot.slot)
        assertEquals(LocalModelId("worker"), slot.modelId)
        assertNull(lease.stopped.value)

        lease.close()
        lease.close()
        assertEquals(BrainPhase.READY, host.slots.value.single().phase)
        assertEquals(emptySet(), host.notices.value)
    }

    @Test
    fun `a slot shows loading until the engine has answered its health check`() = runTest {
        val host = host()
        engines.onStart = { }
        val asking = async { host.acquire(phone.model("worker")) }
        advanceTimeBy(5_000)
        assertEquals(BrainPhase.LOADING, host.slots.value.single().phase)
        assertFalse(asking.isCompleted)

        engines.of(0).finishLoading()
        val lease = asking.await()
        assertEquals(BrainPhase.BUSY, host.slots.value.single().phase)
        assertNotNull(host.slots.value.single().processMemoryBytes)
        lease.close()
    }

    @Test
    fun `an engine is reused for an equal spec and restarted for another`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        host.acquire(worker).close()
        host.acquire(worker).close()
        assertEquals(1, engines.processes.size, "an equal spec reuses the running engine")

        host.acquire(worker.copy(contextWindow = 8_192)).close()
        assertEquals(2, engines.processes.size, "other settings are another engine")
        assertFalse(engines.processes[0].alive)
        assertEquals(8_192, engines.of(0).request?.contextWindow)
        assertEquals(1, host.slots.value.size, "the model keeps its slot")
    }

    @Test
    fun `only one lease is open at a time and waiters are served in the order they asked`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        val checker = phone.model("checker")
        val first = host.acquire(worker)
        val order = mutableListOf<String>()
        val second = launch { host.acquire(checker).also { order += "second" }.close() }
        runCurrent()
        val third = launch { host.acquire(worker).also { order += "third" }.close() }
        advanceTimeBy(60_000)
        assertEquals(emptyList(), order, "nobody is served while the first lease is open")
        assertEquals(1, engines.processes.size, "the second model is not even loaded while it waits its turn")

        first.close()
        second.join()
        third.join()
        assertEquals(listOf("second", "third"), order)
    }

    @Test
    fun `a caller cancelled while waiting leaves the queue`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        val first = host.acquire(worker)
        val waiting = launch { host.acquire(worker) }
        runCurrent()
        waiting.cancelAndJoin()
        first.close()

        host.acquire(worker).close()
        assertEquals(BrainPhase.READY, host.slots.value.single().phase)
    }

    @Test
    fun `a caller cancelled while its model loads leaves no engine behind`() = runTest {
        val host = host()
        engines.onStart = { }
        val asking = launch { host.acquire(phone.model("worker")) }
        advanceTimeBy(2_000)
        assertEquals(1, engines.live.size)

        asking.cancelAndJoin()
        advanceUntilIdle()
        assertEquals(0, engines.live.size)
        assertEquals(BrainStop.ASKED, host.slots.value.single().stopped?.why)
        // The turn was given back.
        engines.onStart = { it.finishLoading() }
        host.acquire(phone.model("worker")).close()
    }

    // --- two slots ---

    @Test
    fun `two models hold a slot each and a third takes the place of the one not used longest`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        val checker = phone.model("checker")
        val third = phone.model("bigger")
        host.acquire(worker).close()
        host.acquire(checker).close()
        assertEquals(listOf(0 to "worker", 1 to "checker"), host.slots.value.map { it.slot to it.modelId.value })
        assertEquals(2, engines.live.size)
        host.acquire(worker).close()

        host.acquire(third).close()
        assertEquals(listOf(0 to "worker", 1 to "bigger"), host.slots.value.map { it.slot to it.modelId.value })
        assertEquals(listOf("worker", "bigger"), engines.live.map { it.request?.modelId })
    }

    // --- memory (D9) ---

    @Test
    fun `when memory is short the idle engine is stopped before the second model is loaded`() = runTest {
        val host = host()
        val worker = phone.model("worker", bytes = 3L shl 30)
        val checker = phone.model("checker", bytes = 5L shl 30)
        host.acquire(worker).close()
        phone.reading = MemoryReading(availableBytes = 5L shl 30, totalBytes = 16L shl 30, thresholdBytes = 512L shl 20)

        host.acquire(checker).close()

        assertEquals(listOf("checker"), engines.live.map { it.request?.modelId })
        val stopped = host.slots.value.first { it.modelId.value == "worker" }.stopped
        assertEquals(BrainStop.ASKED, stopped?.why)
        assertTrue(stopped?.detail.orEmpty().contains("make room"))
    }

    @Test
    fun `with memory to spare both models stay loaded`() = runTest {
        val host = host()
        host.acquire(phone.model("worker")).close()
        host.acquire(phone.model("checker")).close()
        assertEquals(2, engines.live.size)
        assertEquals(listOf(BrainPhase.READY, BrainPhase.READY), host.slots.value.map { it.phase })
    }

    @Test
    fun `a worker that needs most of the memory and the checker take turns, whatever memory looks free`() = runTest {
        val host = host()
        // The estimates of the catalogue: Qwen4 35B-A3B about 9.5 GB (its first file is 9.75 GB), the checker about 5.5 GB.
        val big = phone.model("qwen4", bytes = 9_752_076_384).copy(residentBytes = 9_500_000_000)
        val checker = phone.model("checker", bytes = 5_154_941_280, window = 8_192).copy(residentBytes = 5_500_000_000)
        phone.reading = MemoryReading(availableBytes = 14L shl 30, totalBytes = 16L shl 30, thresholdBytes = 512L shl 20)

        host.acquire(big).close()
        host.acquire(checker).close()
        assertEquals(listOf("checker"), engines.live.map { it.request?.modelId }, "the worker gave way to the checker")
        assertTrue(host.slots.value.first { it.modelId.value == "qwen4" }.stopped?.detail.orEmpty().contains("make room"))

        host.acquire(big).close()
        assertEquals(listOf("qwen4"), engines.live.map { it.request?.modelId }, "and the checker to the worker")
    }

    @Test
    fun `the smaller worker and the checker stay loaded side by side`() = runTest {
        val host = host()
        host.acquire(phone.model("qwen-4b", bytes = 2_740_937_888).copy(residentBytes = 3_300_000_000)).close()
        host.acquire(phone.model("checker", bytes = 5_154_941_280, window = 8_192).copy(residentBytes = 5_500_000_000)).close()
        assertEquals(2, engines.live.size)
    }

    @Test
    fun `a model that cannot fit is refused in plain words and nothing is started`() = runTest {
        val host = host()
        phone.reading = MemoryReading(availableBytes = 1L shl 30, totalBytes = 16L shl 30, thresholdBytes = 512L shl 20, low = true)
        val refused = assertFailsWith<BrainStartException> { host.acquire(phone.model("checker", bytes = 5L shl 30)) }
        assertEquals(BrainStartFailure.NOT_ENOUGH_MEMORY, refused.failure)
        assertEquals(BrainStop.LOW_MEMORY, refused.stopped?.why)
        assertEquals(0, engines.processes.size)
        assertEquals(BrainPhase.STOPPED, host.slots.value.single().phase)
    }

    @Test
    fun `after the phone ended an engine twice in a row only one model is kept loaded and the owner is told`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        val checker = phone.model("checker")
        repeat(2) {
            val lease = host.acquire(checker)
            val process = engines.of(0)
            phone.exits[process.pid] = ExitRecord(ExitKind.LOW_MEMORY)
            process.die()
            assertEquals(BrainStop.LOW_MEMORY, lease.stopped.first { it != null }?.why)
            lease.close()
        }
        assertEquals(setOf(BrainNotice.ONE_MODEL_AT_A_TIME), host.notices.value)

        host.acquire(checker).close()
        host.acquire(worker).close()
        assertEquals(listOf("worker"), engines.live.map { it.request?.modelId }, "the checker gave way although memory looks free")
    }

    @Test
    fun `a call that went through between two kills is not twice in a row`() = runTest {
        val host = host()
        val checker = phone.model("checker")
        repeat(2) {
            val lease = host.acquire(checker)
            val process = engines.of(0)
            phone.exits[process.pid] = ExitRecord(ExitKind.LOW_MEMORY)
            process.die()
            lease.stopped.first { it != null }
            lease.close()
            host.acquire(checker).close()
        }
        assertEquals(emptySet(), host.notices.value)
    }

    // --- failures of a start ---

    @Test
    fun `a missing file and a build without an engine are said before anything starts`() = runTest {
        val host = host()
        val missing = phone.model("worker").copy(modelPath = "/nowhere/worker.gguf")
        assertEquals(BrainStartFailure.FILE_MISSING, assertFailsWith<BrainStartException> { host.acquire(missing) }.failure)

        phone.ready = BrainReadiness.Unavailable(AndroidPhoneState.NO_ENGINE)
        val unavailable = assertFailsWith<BrainStartException> { host.acquire(phone.model("worker")) }
        assertEquals(BrainStartFailure.UNAVAILABLE, unavailable.failure)
        assertEquals(AndroidPhoneState.NO_ENGINE, unavailable.message)
        assertEquals(BrainReadiness.Unavailable(AndroidPhoneState.NO_ENGINE), host.readiness())
        assertEquals(0, engines.processes.size)
    }

    @Test
    fun `a process Android does not start is a refused start`() = runTest {
        val host = host()
        engines.launchRefused = true
        val refused = assertFailsWith<BrainStartException> { host.acquire(phone.model("worker")) }
        assertEquals(BrainStartFailure.START_REFUSED, refused.failure)
        assertEquals(BrainStop.START_REFUSED, host.slots.value.single().stopped?.why)

        // Android taking too long is the same refusal, and nothing stays bound.
        engines.launchRefused = false
        engines.holdLaunch = CompletableDeferred()
        val slow = assertFailsWith<BrainStartException> { host.acquire(phone.model("worker")) }
        assertEquals(BrainStartFailure.START_REFUSED, slow.failure)
        assertEquals(0, engines.live.size)
    }

    @Test
    fun `an engine that returns by itself refused its file or settings`() = runTest {
        val host = host()
        engines.onStart = { it.exit(1, "E srv  server_run_i: exiting due to model loading error") }
        val refused = assertFailsWith<BrainStartException> { host.acquire(phone.model("worker")) }
        assertEquals(BrainStartFailure.START_REFUSED, refused.failure)
        assertEquals(BrainStop.START_REFUSED, refused.stopped?.why)
        assertTrue(refused.stopped?.detail.orEmpty().contains("the engine returned 1"))
        assertTrue(refused.stopped?.detail.orEmpty().contains("model loading error"))
        assertEquals(0, engines.live.size, "the process is not left behind")
        assertEquals(emptySet(), host.notices.value)
    }

    @Test
    fun `an engine that never answers is ended after the time a model of its size may take`() = runTest {
        val host = host()
        engines.onStart = { }
        engines.obeysStop = false
        val started = testScheduler.currentTime
        val failed = assertFailsWith<BrainStartException> { host.acquire(phone.model("worker", bytes = 2L shl 30)) }
        assertEquals(BrainStartFailure.COULD_NOT_CONNECT, failed.failure)
        assertEquals(BrainStop.COULD_NOT_CONNECT, host.slots.value.single().stopped?.why)
        val waited = testScheduler.currentTime - started
        assertTrue(waited in 420_000..430_000, "three minutes and two more for each GiB, was $waited ms")
        assertEquals(1, engines.of(0).kills)
        assertEquals(0, engines.live.size)
    }

    @Test
    fun `an engine process that ends while loading fails the start with Android's reason`() = runTest {
        val host = host()
        engines.onStart = { process ->
            phone.exits[process.pid] = ExitRecord(ExitKind.CRASH_NATIVE, status = 4, description = "native crash")
            process.die()
        }
        val failed = assertFailsWith<BrainStartException> { host.acquire(phone.model("worker")) }
        assertEquals(BrainStartFailure.STOPPED_WHILE_LOADING, failed.failure)
        assertEquals(BrainStop.CRASHED_WHILE_LOADING, failed.stopped?.why)
        assertTrue(failed.stopped?.detail.orEmpty().contains("signal 4"))
        assertEquals(BrainPhase.STOPPED, host.slots.value.single().phase)
        assertTrue(engines.of(0).releases > 0, "the binding is let go at once, so Android does not restart the process by itself")
    }

    @Test
    fun `a low-memory kill while loading says so`() = runTest {
        val host = host()
        engines.onStart = { process ->
            phone.exits[process.pid] = ExitRecord(ExitKind.LOW_MEMORY)
            process.die()
        }
        val failed = assertFailsWith<BrainStartException> { host.acquire(phone.model("worker")) }
        assertEquals(BrainStartFailure.STOPPED_WHILE_LOADING, failed.failure)
        assertEquals(BrainStop.LOW_MEMORY, failed.stopped?.why)
    }

    // --- safe mode ---

    @Test
    fun `after two ends while loading in a row the next start uses the baseline processor code`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        engines.onStart = { process ->
            phone.exits[process.pid] = ExitRecord(ExitKind.CRASH_NATIVE, status = 4)
            process.die()
        }
        repeat(2) { assertFailsWith<BrainStartException> { host.acquire(worker) } }
        assertEquals(listOf(false, false), engines.processes.map { it.request?.safeMode })

        engines.onStart = { it.finishLoading() }
        val lease = host.acquire(worker)
        assertEquals(true, engines.of(0).request?.safeMode)
        assertTrue(host.slots.value.single().safeMode)
        lease.close()

        // Another model is not touched by it.
        host.acquire(phone.model("checker")).close()
        assertEquals(false, engines.of(1).request?.safeMode)
    }

    @Test
    fun `ends while loading that Android chose are not safe mode`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        val kinds = ArrayDeque(listOf(ExitRecord(ExitKind.FREEZER), ExitRecord(ExitKind.SIGNALED, status = 9), ExitRecord(ExitKind.EXCESSIVE_RESOURCE_USAGE)))
        engines.onStart = { process ->
            phone.exits[process.pid] = kinds.removeFirst()
            process.die()
        }
        repeat(3) { assertFailsWith<BrainStartException> { host.acquire(worker) } }
        engines.onStart = { it.finishLoading() }
        host.acquire(worker).close()
        assertEquals(false, engines.processes.last().request?.safeMode)
        assertFalse(host.slots.value.single().safeMode)
    }

    @Test
    fun `one end while loading followed by a good start is not safe mode`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        engines.onStart = { process -> process.die() }
        assertFailsWith<BrainStartException> { host.acquire(worker) }
        engines.onStart = { it.finishLoading() }
        host.acquire(worker).close()
        host.stop(worker.modelId)
        host.allowAgain(worker.modelId)
        engines.onStart = { process -> process.die() }
        assertFailsWith<BrainStartException> { host.acquire(worker) }
        engines.onStart = { it.finishLoading() }
        host.acquire(worker).close()
        assertEquals(false, engines.of(0).request?.safeMode)
    }

    // --- the channel's fallback ---

    @Test
    fun `an engine that cannot listen on the socket file is started again on a loopback port with a key`() = runTest {
        val host = host()
        engines.onStart = { process ->
            if (process.request?.channel is EngineChannel.SocketFile) {
                process.exit(1, "E srv  start: couldn't bind HTTP server socket", bindFailed = true)
            } else {
                process.finishLoading()
            }
        }
        val lease = host.acquire(phone.model("worker"))
        val endpoint = assertIs<BrainEndpoint.Loopback>(lease.endpoint)
        assertEquals(40_000, endpoint.port)
        assertEquals(43, endpoint.apiKey.length)
        assertEquals(setOf(BrainNotice.LOOPBACK_CHANNEL), host.notices.value)
        assertEquals(1, engines.live.size)
        lease.close()

        // From now on no socket file is tried, and every engine gets a key of its own.
        val other = host.acquire(phone.model("checker"))
        assertIs<EngineChannel.Loopback>(engines.of(1).request?.channel)
        assertTrue((other.endpoint as BrainEndpoint.Loopback).apiKey != endpoint.apiKey)
        other.close()
    }

    @Test
    fun `on loopback a health answer alone is not enough, the engine itself must say it holds the port`() = runTest {
        val host = host()
        engines.onStart = { process ->
            if (process.request?.channel is EngineChannel.SocketFile) process.exit(1, "E srv  start: couldn't bind HTTP server socket", bindFailed = true)
        }
        // Whatever listens on the port answers the public health check.
        engines.healthNow = EngineHealth.READY
        val asking = async { host.acquire(phone.model("worker")) }
        advanceTimeBy(5_000)
        assertFalse(asking.isCompleted, "not lent on the word of whatever answers on the port")
        engines.healthNow = null
        engines.processes.last().finishLoading()
        val lease = asking.await()
        assertIs<BrainEndpoint.Loopback>(lease.endpoint)
        lease.close()
    }

    @Test
    fun `a socket file the app cannot reach is given up for the loopback port`() = runTest {
        val host = host()
        engines.socketReachable = false
        engines.onStart = { }
        val asking = async { host.acquire(phone.model("worker")) }
        advanceTimeBy(9_000)
        assertEquals(1, engines.processes.size)
        advanceTimeBy(3_000)
        assertEquals(2, engines.processes.size, "after ten seconds without reaching the file the engine is started on loopback")
        engines.of(0).finishLoading()
        assertIs<BrainEndpoint.Loopback>(asking.await().endpoint)
        assertEquals(setOf(BrainNotice.LOOPBACK_CHANNEL), host.notices.value)
    }

    @Test
    fun `the socket file's grace counts from when the engine's server runs, not from the start request`() = runTest {
        val host = host()
        // A slow phone: the process and its libraries take longer than the grace before the server runs.
        engines.onStart = { it.phase = EnginePhase.STARTING }
        val asking = async { host.acquire(phone.model("worker")) }
        advanceTimeBy(30_000)
        assertEquals(1, engines.processes.size, "an engine still starting is no reason to change channels")
        engines.of(0).phase = EnginePhase.RUNNING
        engines.of(0).finishLoading()
        assertIs<BrainEndpoint.UnixSocket>(asking.await().endpoint)
        assertEquals(emptySet(), host.notices.value)
    }

    @Test
    fun `a socket file that is reached but slow to answer is not given up`() = runTest {
        val host = host()
        engines.healthNow = EngineHealth.NO_REPLY
        val asking = async { host.acquire(phone.model("worker")) }
        advanceTimeBy(60_000)
        assertEquals(1, engines.processes.size, "a slow answer is no reason to change channels")
        engines.healthNow = null
        assertIs<BrainEndpoint.UnixSocket>(asking.await().endpoint)
        assertEquals(emptySet(), host.notices.value)
    }

    @Test
    fun `an app whose network rules refuse plain http to its engine fails the start at once and says why`() = runTest {
        val host = host()
        engines.healthNow = EngineHealth.REFUSED_HERE
        val refused = assertFailsWith<BrainStartException> { host.acquire(phone.model("worker")) }
        assertEquals(BrainStartFailure.COULD_NOT_CONNECT, refused.failure)
        assertTrue("network rules" in refused.stopped?.detail.orEmpty(), "${refused.stopped}")
        assertEquals(1, engines.processes.size, "another channel would be refused the same way")
        assertEquals(emptySet(), host.notices.value)
        assertTrue(engines.live.isEmpty(), "the engine is not left running")
        assertTrue(testScheduler.currentTime < 5_000, "nothing is waited for: ${testScheduler.currentTime}")
    }

    @Test
    fun `a socket path too long for the system goes to loopback without trying`() = runTest {
        val host = host()
        phone.socketFolder = "/data/user/0/" + "a".repeat(100)
        val lease = host.acquire(phone.model("worker"))
        assertIs<BrainEndpoint.Loopback>(lease.endpoint)
        assertEquals(1, engines.processes.size)
        assertEquals(setOf(BrainNotice.LOOPBACK_CHANNEL), host.notices.value)
    }

    // --- stopping and dying ---

    @Test
    fun `the owner's stop ends the engine and an open lease sees it`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        val lease = host.acquire(worker)
        host.stop(worker.modelId)
        assertEquals(BrainStop.ASKED, lease.stopped.value?.why)
        assertEquals(BrainStop.ASKED, host.slots.value.single().stopped?.why)
        assertEquals(0, engines.live.size)
        assertEquals(1, engines.of(0).stopRequests)
        assertEquals(0, engines.of(0).kills, "an engine that stops when asked is not killed")
        lease.close()
        assertEquals(BrainPhase.STOPPED, host.slots.value.single().phase)

        // The stop holds: a call does not load it again at once, until the owner tests it again.
        assertEquals(BrainStartFailure.STOPPED_BY_OWNER, assertFailsWith<BrainStartException> { host.acquire(worker) }.failure)
        assertEquals(0, engines.live.size)
        host.probe(worker)
        host.acquire(worker).close()
        assertEquals(BrainPhase.READY, host.slots.value.single().phase)

        // Lifted without a test too (its file was deleted).
        host.stop(worker.modelId)
        host.allowAgain(worker.modelId)
        host.acquire(worker).close()
    }

    @Test
    fun `an engine that does not stop when asked is ended for it`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        host.acquire(worker).close()
        engines.obeysStop = false
        host.stop(worker.modelId)
        assertEquals(1, engines.of(0).kills)
        assertEquals(0, engines.live.size)
        assertEquals(BrainStop.ASKED, host.slots.value.single().stopped?.why)
    }

    @Test
    fun `a stop while the model loads fails the waiting start as stopped by the owner`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        engines.onStart = { }
        val asking = async { runCatching { host.acquire(worker) } }
        advanceTimeBy(3_000)
        host.stop(worker.modelId)
        val failure = asking.await().exceptionOrNull()
        assertEquals(BrainStartFailure.STOPPED_BY_OWNER, assertIs<BrainStartException>(failure).failure)
        assertEquals(0, engines.live.size)
    }

    @Test
    fun `stop all ends every engine and fails the starts that wait their turn`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        val checker = phone.model("checker")
        host.acquire(checker).close()
        val open = host.acquire(worker)
        val waiting = async { runCatching { host.acquire(checker) } }
        runCurrent()

        host.stopAll()
        assertEquals(0, engines.live.size)
        assertEquals(BrainStop.ASKED, open.stopped.value?.why)
        open.close()
        assertEquals(BrainStartFailure.STOPPED_BY_OWNER, assertIs<BrainStartException>(waiting.await().exceptionOrNull()).failure)
        assertEquals(listOf(BrainPhase.STOPPED, BrainPhase.STOPPED), host.slots.value.map { it.phase })
    }

    @Test
    fun `an engine the phone ends in the middle of an answer shows why in the lease and the slot`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        val lease = host.acquire(worker)
        val process = engines.of(0)
        // Android writes its record a moment after the process is gone.
        launch {
            delay(300)
            phone.exits[process.pid] = ExitRecord(ExitKind.SIGNALED, status = 9, lowMemoryReported = false)
        }
        process.die()
        val stopped = lease.stopped.first { it != null }
        assertEquals(BrainStop.LOW_MEMORY, stopped?.why)
        assertTrue(stopped?.detail.orEmpty().contains("signal 9"))
        assertEquals(BrainPhase.STOPPED, host.slots.value.single().phase)
        assertNull(host.slots.value.single().processMemoryBytes)
        lease.close()

        // The next call starts a fresh engine.
        host.acquire(worker).close()
        assertEquals(2, engines.processes.size)
    }

    @Test
    fun `an engine without a record of its end stopped unexpectedly`() = runTest {
        val host = host()
        val lease = host.acquire(phone.model("worker"))
        engines.of(0).die()
        val stopped = lease.stopped.first { it != null }
        assertEquals(BrainStop.CRASHED, stopped?.why)
        lease.close()
    }

    @Test
    fun `an engine that stopped answering is replaced on the next call`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        host.acquire(worker).close()
        // Its process is there but its channel is dead.
        engines.of(0).loaded = false
        val asking = async { host.acquire(worker) }
        advanceTimeBy(1_000)
        engines.of(0).finishLoading()
        asking.await().close()
        assertEquals(2, engines.processes.size)
        assertFalse(engines.processes[0].alive)
    }

    @Test
    fun `an engine nobody used for a quarter of an hour is stopped`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        host.acquire(worker).close()
        advanceTimeBy(14 * 60_000L)
        host.acquire(worker).close()
        advanceTimeBy(14 * 60_000L)
        assertEquals(1, engines.live.size, "used a minute before the first quarter of an hour was over")

        advanceTimeBy(2 * 60_000L)
        assertEquals(0, engines.live.size)
        val stopped = host.slots.value.single().stopped
        assertEquals(BrainStop.ASKED, stopped?.why)
        assertTrue(stopped?.detail.orEmpty().contains("without use"))
    }

    // --- "Test this model" ---

    @Test
    fun `the test loads the model, asks a question and for a tool, and reports the engine's own numbers`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        phone.logs[0] = listOf("0.00.1 I srv  server_run_i: model loaded")
        phone.heatNow = com.aicontrolcenter.core.localbrain.PhoneHeat.WARM

        val result = host.probe(worker)

        assertTrue(result.works, result.verdict)
        assertTrue(result.loaded && result.answered && result.usedTool)
        assertFalse(result.alreadyLoaded)
        assertEquals(420, result.reading?.tokens)
        assertEquals(7_000, result.reading?.millis)
        assertEquals(32, result.writing?.tokens)
        assertEquals(3_000, result.writing?.millis)
        assertEquals(3L shl 30, result.processMemoryBytes)
        assertEquals(12L shl 30, result.freeMemoryBytes)
        assertEquals(16L shl 30, result.totalMemoryBytes)
        assertEquals("code: test_1 | CPU : TEST = 1", result.processorFeatures)
        assertEquals(com.aicontrolcenter.core.localbrain.PhoneHeat.WARM, result.heat)
        assertEquals(6, result.threads)
        assertEquals(com.aicontrolcenter.core.localbrain.BrainChannel.SOCKET_FILE, result.channel)
        assertFalse(result.safeMode)
        assertEquals("0.00.1 I srv  server_run_i: model loaded", result.engineLog.first())
        assertTrue(result.engineLog.any { it.startsWith("host: engine memory: 3072 MB in all = 1024 MB of its own + 2048 MB pages of the model file") })
        assertEquals(2, engines.chats.size)
        // The engine stays loaded and is free again.
        assertEquals(BrainPhase.READY, host.slots.value.single().phase)

        val again = host.probe(worker)
        assertTrue(again.alreadyLoaded)
        assertEquals(1, engines.processes.size)
        // The report holds every line, and no line of it is a prompt.
        val report = again.report("Worker")
        assertTrue("it was already loaded" in report && "Processor features: code: test_1" in report)
        assertFalse("lighthouse" in report)
    }

    @Test
    fun `a model that answers but makes no tool call is said to be able to talk only`() = runTest {
        val host = host()
        engines.reply = { _, _ -> EngineReply(status = 200, text = "Once upon a time", promptTokens = 10, promptMillis = 5.0, writtenTokens = 4, writtenMillis = 2.0) }
        val result = host.probe(phone.model("stories"))
        assertTrue(result.loaded && result.answered)
        assertFalse(result.usedTool)
        assertNull(result.failure)
        assertEquals("Answers, but cannot use tools: agents could only talk with it.", result.verdict)
    }

    @Test
    fun `a tool call with arguments that are not an object does not count`() = runTest {
        val host = host()
        engines.reply = { _, body ->
            if ("\"tools\"" in body) EngineReply(status = 200, toolCalls = listOf("clock_now" to "not json")) else EngineReply(status = 200, text = "ok")
        }
        assertFalse(host.probe(phone.model("worker")).usedTool)
    }

    @Test
    fun `an engine's refusal of the question is reported with its status and nothing is thrown`() = runTest {
        val host = host()
        engines.reply = { _, _ -> EngineReply(status = 400, error = "the request exceeds the available context size") }
        val result = host.probe(phone.model("worker"))
        assertTrue(result.loaded)
        assertFalse(result.answered)
        assertEquals(com.aicontrolcenter.core.localbrain.BrainProbeStep.QUESTION, result.failure?.step)
        assertEquals("HTTP 400: the request exceeds the available context size", result.failure?.detail)
        assertEquals(1, engines.chats.size, "no tool is asked for after a question that failed")
        assertTrue(result.verdict.startsWith("Does not work: The model loaded, but it could not answer"))
    }

    @Test
    fun `an engine the phone ends during the test is reported with the reason`() = runTest {
        val host = host()
        engines.reply = { process, _ ->
            phone.exits[process.pid] = ExitRecord(ExitKind.LOW_MEMORY)
            process.die()
            throw java.io.IOException("unexpected end of stream")
        }
        val result = host.probe(phone.model("worker"))
        assertTrue(result.loaded)
        assertFalse(result.answered)
        assertEquals(BrainStop.LOW_MEMORY, result.failure?.stopped?.why)
        assertTrue(result.failure?.sentence.orEmpty().endsWith(BrainStop.LOW_MEMORY.sentence))
        assertEquals(BrainPhase.STOPPED, host.slots.value.single().phase)
    }

    @Test
    fun `a model that does not start is a result too, with what is known about the phone`() = runTest {
        val host = host()
        engines.onStart = { it.exit(1, "E srv  load_model: failed to load model") }
        phone.logs[0] = listOf("E srv  load_model: failed to load model")
        val result = host.probe(phone.model("worker"))
        assertFalse(result.loaded)
        assertEquals(BrainStartFailure.START_REFUSED, result.failure?.start)
        assertEquals(BrainStop.START_REFUSED, result.failure?.stopped?.why)
        assertEquals(12L shl 30, result.freeMemoryBytes)
        assertEquals("E srv  load_model: failed to load model", result.engineLog.first())
        assertTrue("Start failure: START_REFUSED" in result.report())

        phone.ready = BrainReadiness.Unavailable(AndroidPhoneState.NO_ENGINE)
        val unavailable = host.probe(phone.model("worker"))
        assertEquals(BrainStartFailure.UNAVAILABLE, unavailable.failure?.start)
        assertEquals(AndroidPhoneState.NO_ENGINE, unavailable.failure?.sentence)
    }

    @Test
    fun `the test waits its turn behind an open lease`() = runTest {
        val host = host()
        val worker = phone.model("worker")
        val lease = host.acquire(worker)
        val testing = async { host.probe(worker) }
        advanceTimeBy(30_000)
        assertFalse(testing.isCompleted)
        assertEquals(0, engines.chats.size)
        lease.close()
        assertTrue(testing.await().works)
    }

    @Test
    fun `a fault nobody foresaw inside the test becomes its result`() = runTest {
        val host = host()
        engines.reply = { _, _ -> throw IllegalStateException("surprise") }
        val result = host.probe(phone.model("worker"))
        assertFalse(result.works)
        assertEquals("IllegalStateException: surprise", result.failure?.detail)
        // The turn was given back.
        engines.reply = { _, _ -> EngineReply(status = 200, text = "ok") }
        assertTrue(host.probe(phone.model("worker")).answered)
    }
}
