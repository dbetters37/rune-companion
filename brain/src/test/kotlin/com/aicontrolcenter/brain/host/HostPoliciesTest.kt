package com.aicontrolcenter.brain.host

import com.aicontrolcenter.core.localbrain.BrainSpec
import com.aicontrolcenter.core.localbrain.BrainStop
import com.aicontrolcenter.core.localbrain.LocalModelId
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The host's arithmetic: threads, memory, what a dead process means, safe mode. */
class HostPoliciesTest {
    @get:Rule val folder = TemporaryFolder()

    private val gib = 1L shl 30

    // --- threads ---

    @Test
    fun `threads are the fast cores, at most six, and never all of the phone's cores`() {
        // Two prime and six performance cores: all fast, six used.
        assertEquals(6, ThreadChoice.choose(null, 8, listOf(4_320_000, 4_320_000, 3_530_000, 3_530_000, 3_530_000, 3_530_000, 3_530_000, 3_530_000)))
        // One prime, three big, four little: the four fast ones.
        assertEquals(4, ThreadChoice.choose(null, 8, listOf(3_000_000, 2_800_000, 2_800_000, 2_800_000, 1_800_000, 1_800_000, 1_800_000, 1_800_000)))
        // An emulator says nothing about its four cores: two are left to the app and the system.
        assertEquals(2, ThreadChoice.choose(null, 4, emptyList()))
        assertEquals(2, ThreadChoice.choose(null, 4, listOf(null, null, null, null)))
        assertEquals(1, ThreadChoice.choose(null, 2, emptyList()))
        assertEquals(1, ThreadChoice.choose(null, 1, emptyList()))
    }

    @Test
    fun `a spec's own thread count is kept when the phone has that many cores`() {
        assertEquals(3, ThreadChoice.choose(3, 8, emptyList()))
        assertEquals(8, ThreadChoice.choose(12, 8, emptyList()))
        assertEquals(1, ThreadChoice.choose(1, 8, emptyList()))
    }

    // --- memory ---

    @Test
    fun `what a model needs is its file, its window and a fixed part`() {
        // The worker: 2.74 GB file, 16,384 tokens.
        assertEquals(2_740_937_888 + 16_384L * 32 * 1024 + 512L * 1024 * 1024, MemoryPolicy.needed(2_740_937_888, 16_384))
    }

    @Test
    fun `a model's stated memory estimate is used before its file size`() {
        val spec = BrainSpec(LocalModelId("qwen4"), "/m/a-00001-of-00002.gguf", contextWindow = 16_384, answerCap = 2_048, residentBytes = 9_500_000_000)
        assertEquals(9_500_000_000, MemoryPolicy.needed(spec, fileBytes = 9_752_076_384))
        assertEquals(MemoryPolicy.needed(2_740_937_888, 16_384), MemoryPolicy.needed(spec.copy(residentBytes = null), 2_740_937_888))
    }

    @Test
    fun `two models that together need more than ten of sixteen GB never stay loaded side by side`() {
        val plenty = MemoryReading(availableBytes = 15 * gib, totalBytes = 16_000_000_000, thresholdBytes = gib / 2)
        val qwen4 = 9_500_000_000L
        val gemma = 5_500_000_000L
        val small = 3_300_000_000L
        // Qwen4 beside the checker, either way round: the other gives way even with memory free.
        assertEquals(LoadDecision.STOP_OTHER_FIRST, MemoryPolicy.decide(gemma, plenty, otherLoaded = true, oneAtATime = false, othersBytes = qwen4))
        assertEquals(LoadDecision.STOP_OTHER_FIRST, MemoryPolicy.decide(qwen4, plenty, otherLoaded = true, oneAtATime = false, othersBytes = gemma))
        assertEquals(LoadDecision.STOP_OTHER_FIRST, MemoryPolicy.decide(qwen4, plenty, otherLoaded = true, oneAtATime = false, othersBytes = small))
        // The same when the phone's memory cannot be read: it is taken to be 16 GB.
        assertEquals(LoadDecision.STOP_OTHER_FIRST, MemoryPolicy.decide(gemma, null, otherLoaded = true, oneAtATime = false, othersBytes = qwen4))
        // The smaller worker and the checker fit side by side; Qwen4 alone is loaded.
        assertEquals(LoadDecision.LOAD, MemoryPolicy.decide(gemma, plenty, otherLoaded = true, oneAtATime = false, othersBytes = small))
        assertEquals(LoadDecision.LOAD, MemoryPolicy.decide(qwen4, plenty, otherLoaded = false, oneAtATime = false))
        assertTrue(MemoryPolicy.fitsBeside(small, gemma, 16_000_000_000))
        assertFalse(MemoryPolicy.fitsBeside(qwen4, gemma, 16_000_000_000))
        // A phone with 24 GB would hold the two side by side.
        assertTrue(MemoryPolicy.fitsBeside(qwen4, gemma, 24_000_000_000))
    }

    @Test
    fun `with room for it a model is loaded beside the other`() {
        val reading = MemoryReading(availableBytes = 9 * gib, totalBytes = 16 * gib, thresholdBytes = gib / 2)
        assertEquals(LoadDecision.LOAD, MemoryPolicy.decide(6 * gib, reading, otherLoaded = true, oneAtATime = false))
    }

    @Test
    fun `when room is short the other engine is stopped first`() {
        val reading = MemoryReading(availableBytes = 6 * gib, totalBytes = 16 * gib, thresholdBytes = gib / 2)
        assertEquals(LoadDecision.STOP_OTHER_FIRST, MemoryPolicy.decide(6 * gib, reading, otherLoaded = true, oneAtATime = false))
        // The phone itself says it is short: the same, whatever the numbers.
        val low = MemoryReading(availableBytes = 12 * gib, totalBytes = 16 * gib, low = true)
        assertEquals(LoadDecision.STOP_OTHER_FIRST, MemoryPolicy.decide(6 * gib, low, otherLoaded = true, oneAtATime = false))
    }

    @Test
    fun `once only one model is kept, the other always gives way`() {
        val plenty = MemoryReading(availableBytes = 14 * gib, totalBytes = 16 * gib)
        assertEquals(LoadDecision.STOP_OTHER_FIRST, MemoryPolicy.decide(gib, plenty, otherLoaded = true, oneAtATime = true))
        assertEquals(LoadDecision.LOAD, MemoryPolicy.decide(gib, plenty, otherLoaded = false, oneAtATime = true))
    }

    @Test
    fun `alone a model is tried with half of what it needs and refused below that`() {
        val half = MemoryReading(availableBytes = 3 * gib, totalBytes = 16 * gib, thresholdBytes = gib / 2)
        assertEquals(LoadDecision.LOAD, MemoryPolicy.decide(6 * gib, half, otherLoaded = false, oneAtATime = false))
        val less = MemoryReading(availableBytes = 3 * gib - 1, totalBytes = 16 * gib, thresholdBytes = gib / 2)
        assertEquals(LoadDecision.REFUSE, MemoryPolicy.decide(6 * gib, less, otherLoaded = false, oneAtATime = false))
    }

    @Test
    fun `a model bigger than the phone's whole memory is refused`() {
        val small = MemoryReading(availableBytes = 3 * gib, totalBytes = 4 * gib)
        assertEquals(LoadDecision.REFUSE, MemoryPolicy.decide(6 * gib, small, otherLoaded = false, oneAtATime = false))
        assertEquals(LoadDecision.STOP_OTHER_FIRST, MemoryPolicy.decide(6 * gib, small, otherLoaded = true, oneAtATime = false))
    }

    @Test
    fun `a phone whose memory cannot be read loads the model`() {
        assertEquals(LoadDecision.LOAD, MemoryPolicy.decide(6 * gib, null, otherLoaded = true, oneAtATime = false))
        assertEquals(LoadDecision.STOP_OTHER_FIRST, MemoryPolicy.decide(6 * gib, null, otherLoaded = true, oneAtATime = true))
    }

    // --- what Android's record means ---

    @Test
    fun `a low-memory record is the phone taking the memory back`() {
        val stopped = ExitMeaning.stopFor(ExitRecord(ExitKind.LOW_MEMORY), wasLoading = false, at = 7)
        assertEquals(BrainStop.LOW_MEMORY, stopped.why)
        assertEquals(7, stopped.at)
        // While loading too: the reason is the memory, not the file.
        assertEquals(BrainStop.LOW_MEMORY, ExitMeaning.stopFor(ExitRecord(ExitKind.LOW_MEMORY), wasLoading = true, at = 0).why)
    }

    @Test
    fun `a plain kill is low memory only on a phone that does not report low-memory kills`() {
        val silentPhone = ExitMeaning.stopFor(ExitRecord(ExitKind.SIGNALED, status = 9, lowMemoryReported = false), wasLoading = false, at = 0)
        assertEquals(BrainStop.LOW_MEMORY, silentPhone.why)
        assertTrue(silentPhone.detail.orEmpty().contains("likely"))
        assertEquals(BrainStop.CRASHED, ExitMeaning.stopFor(ExitRecord(ExitKind.SIGNALED, status = 9), wasLoading = false, at = 0).why)
        assertEquals(BrainStop.CRASHED, ExitMeaning.stopFor(ExitRecord(ExitKind.SIGNALED, status = 11, lowMemoryReported = false), wasLoading = false, at = 0).why)
    }

    @Test
    fun `any other end is a crash, named for when it happened, with Android's words for the report`() {
        val loading = ExitMeaning.stopFor(ExitRecord(ExitKind.CRASH_NATIVE, status = 4, description = "crash in libggml-cpu"), wasLoading = true, at = 0)
        assertEquals(BrainStop.CRASHED_WHILE_LOADING, loading.why)
        assertEquals("native crash (signal 4) (crash in libggml-cpu)", loading.detail)
        assertEquals(BrainStop.CRASHED, ExitMeaning.stopFor(ExitRecord(ExitKind.EXIT_SELF, status = 1), wasLoading = false, at = 0).why)
        for (kind in ExitKind.entries - ExitKind.LOW_MEMORY) {
            assertEquals(BrainStop.CRASHED, ExitMeaning.stopFor(ExitRecord(kind, status = 1), wasLoading = false, at = 0).why, kind.name)
        }
    }

    @Test
    fun `only a crash or a fault signal counts toward safe mode, an end Android chose does not`() {
        assertTrue(ExitMeaning.isCrash(ExitRecord(ExitKind.CRASH_NATIVE, status = 4)))
        assertTrue(ExitMeaning.isCrash(ExitRecord(ExitKind.CRASH)))
        for (signal in listOf(4, 6, 7, 11)) assertTrue(ExitMeaning.isCrash(ExitRecord(ExitKind.SIGNALED, status = signal)), "signal $signal")
        assertTrue(ExitMeaning.isCrash(null), "no record: nothing else is known")
        val chosenByAndroid = listOf(
            ExitRecord(ExitKind.FREEZER), ExitRecord(ExitKind.EXCESSIVE_RESOURCE_USAGE), ExitRecord(ExitKind.USER_REQUESTED),
            ExitRecord(ExitKind.USER_STOPPED), ExitRecord(ExitKind.PERMISSION_CHANGE), ExitRecord(ExitKind.PACKAGE_UPDATED),
            ExitRecord(ExitKind.SIGNALED, status = 9), ExitRecord(ExitKind.LOW_MEMORY),
        )
        for (record in chosenByAndroid) assertFalse(ExitMeaning.isCrash(record), record.toString())
    }

    @Test
    fun `without a record the end is a crash and the report says that Android gave no reason`() {
        val stopped = ExitMeaning.stopFor(null, wasLoading = true, at = 3)
        assertEquals(BrainStop.CRASHED_WHILE_LOADING, stopped.why)
        assertTrue(stopped.detail.orEmpty().contains("no reason"))
        assertEquals(BrainStop.CRASHED, ExitMeaning.stopFor(null, wasLoading = false, at = 3).why)
    }

    // --- safe mode ---

    @Test
    fun `two ends while loading in a row put a model in safe mode, and a good load in between does not`() {
        val modes = SafeModes(file = { null }, buildStamp = { "1" })
        val worker = LocalModelId("worker")
        assertFalse(modes.isSafe(worker))
        assertFalse(modes.endedWhileLoading(worker))
        modes.loaded(worker)
        assertFalse(modes.endedWhileLoading(worker))
        assertTrue(modes.endedWhileLoading(worker))
        assertTrue(modes.isSafe(worker))
        assertFalse(modes.isSafe(LocalModelId("checker")))
        // Loading in safe mode does not end it.
        modes.loaded(worker)
        assertTrue(modes.isSafe(worker))
    }

    @Test
    fun `safe mode is remembered until the app is updated`() {
        val file = File(folder.root, "state/safe-mode")
        val worker = LocalModelId("worker")
        SafeModes(file = { file }, buildStamp = { "build 1" }).apply {
            endedWhileLoading(worker)
            endedWhileLoading(worker)
        }
        assertEquals("build 1\nworker", file.readText())

        assertTrue(SafeModes(file = { file }, buildStamp = { "build 1" }).isSafe(worker))
        assertFalse(SafeModes(file = { file }, buildStamp = { "build 2" }).isSafe(worker), "a new build may have fixed what failed")
    }

    @Test
    fun `a damaged safe mode file is read as empty`() {
        val file = folder.newFile("safe-mode").apply { writeText("build 1\n../../etc\n\nWORKER\nchecker") }
        val modes = SafeModes(file = { file }, buildStamp = { "build 1" })
        assertTrue(modes.isSafe(LocalModelId("checker")))
        assertFalse(modes.isSafe(LocalModelId("WORKER")))
        assertFalse(modes.isSafe(LocalModelId("../../etc")))
    }
}
