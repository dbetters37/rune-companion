package com.aicontrolcenter.app.ui.brain

import com.aicontrolcenter.app.brain.ModelTestRun
import com.aicontrolcenter.app.ui.theme.StatusTone
import com.aicontrolcenter.core.localbrain.BrainNotice
import com.aicontrolcenter.core.localbrain.BrainPhase
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainSlotState
import com.aicontrolcenter.core.localbrain.BrainStop
import com.aicontrolcenter.core.localbrain.BrainStopped
import com.aicontrolcenter.core.localbrain.LocalModelDownload
import com.aicontrolcenter.core.localbrain.LocalModelFailure
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.LocalModelOrigin
import com.aicontrolcenter.core.localbrain.LocalModelStorage
import com.aicontrolcenter.core.localbrain.LocalModelWait
import com.aicontrolcenter.core.localbrain.OnPhoneTeamState
import com.aicontrolcenter.core.localbrain.PhoneHeat
import com.aicontrolcenter.testkit.LocalBrainSamples
import com.aicontrolcenter.testkit.LocalBrainSamples.checker
import com.aicontrolcenter.testkit.LocalBrainSamples.checkerEntry
import com.aicontrolcenter.testkit.LocalBrainSamples.worker
import com.aicontrolcenter.testkit.LocalBrainSamples.workerEntry
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Every sentence and button of "On this phone", worked out from the ports' values without a screen. */
class OnThisPhoneStateTest {
    private val catalogue = listOf(workerEntry, checkerEntry)

    private fun facts(
        installed: List<com.aicontrolcenter.core.localbrain.InstalledLocalModel> = emptyList(),
        downloads: Map<LocalModelId, LocalModelDownload> = emptyMap(),
        team: OnPhoneTeamState = OnPhoneTeamState(),
        tests: Map<LocalModelId, ModelTestRun> = emptyMap(),
        slots: List<BrainSlotState> = emptyList(),
        registered: Set<LocalModelId> = emptySet(),
        readiness: BrainReadiness = BrainReadiness.Ready,
        notices: Set<BrainNotice> = emptySet(),
    ) = OnThisPhoneFacts(
        available = true, catalogue = catalogue, installed = installed, downloads = downloads, team = team, registered = registered,
        slots = slots, notices = notices, readiness = readiness, tests = tests, storage = LocalModelStorage(usedBytes = 0, freeBytes = 40_000_000_000),
        now = 10_000_000,
    )

    private fun works(id: LocalModelId, at: Long = 9_000_000) =
        ModelTestRun.Finished(id, works = true, at = at, result = LocalBrainSamples.workingProbe(worker.toSpec(), at), verdict = "Works.")

    private fun OnThisPhoneUiState.card(id: LocalModelId) = models.first { it.id == id }

    @Test
    fun `a fresh phone - nothing done, both models offered with their size, Use my on-phone team cannot be tapped yet`() {
        val state = onThisPhoneStateOf(facts())
        assertEquals("0 of 5 done", state.checklist.summary)
        assertEquals(PhoneStep.entries, state.checklist.steps.map { it.step })
        assertTrue(state.checklist.steps.none { it.done })
        assertEquals(workerEntry.id, state.checklist.steps[0].target)
        assertEquals(checkerEntry.id, state.checklist.steps[1].target)
        assertNull(state.checklist.steps[4].target, "step 5 leads to the team card")
        assertEquals("Download it first.", state.checklist.steps[2].hint)

        val card = state.card(workerEntry.id)
        assertEquals(listOf(ModelAction.DOWNLOAD), card.actions)
        assertEquals("Download 2.7\u00A0GB", card.downloadLabel)
        assertEquals("Not on this phone yet.", card.status)
        assertFalse(state.team!!.canUse)
        assertEquals("Not chosen yet", state.team!!.worker)
        assertTrue(state.loaded.isEmpty())
        assertEquals("No model files on this phone yet. Free room on this phone: 40.0\u00A0GB.", state.storage)
    }

    @Test
    fun `a running download shows how far it is and offers Pause, then Cancel`() {
        val down = LocalModelDownload.Running(workerEntry.id, bytesDone = 1_000_000_000, bytesTotal = 2_000_000_000, bytesPerSecond = 4_000_000)
        val state = onThisPhoneStateOf(facts(downloads = mapOf(workerEntry.id to down)))
        val card = state.card(workerEntry.id)
        assertEquals(listOf(ModelAction.PAUSE, ModelAction.CANCEL_DOWNLOAD), card.actions)
        assertEquals(0.5f, card.progress)
        assertEquals("Downloading: 1.0\u00A0GB of 2.0\u00A0GB, about 4 minutes left. It goes on when you leave this screen.", card.status)
        assertEquals(StatusTone.WORKING, card.tone)
        assertEquals("Downloading now. It goes on when you leave this screen.", state.checklist.steps[0].hint)
    }

    @Test
    fun `waiting for Wi-Fi offers Use mobile data, paused offers Continue, a stop offers Try again and keeps what arrived`() {
        val waiting = onThisPhoneStateOf(facts(downloads = mapOf(workerEntry.id to LocalModelDownload.Waiting(workerEntry.id, LocalModelWait.WIFI, 10, 100))))
        assertEquals(listOf(ModelAction.PAUSE, ModelAction.USE_MOBILE_DATA, ModelAction.CANCEL_DOWNLOAD), waiting.card(workerEntry.id).actions)
        assertEquals("Waiting for Wi-Fi. It goes on by itself when the connection is back, while the app is open or the next time you open it.", waiting.card(workerEntry.id).status)

        val paused = onThisPhoneStateOf(facts(downloads = mapOf(workerEntry.id to LocalModelDownload.Paused(workerEntry.id, 1_000_000_000, 2_000_000_000))))
        assertEquals(listOf(ModelAction.CONTINUE, ModelAction.CANCEL_DOWNLOAD), paused.card(workerEntry.id).actions)
        assertTrue(paused.card(workerEntry.id).status.startsWith("Paused: 1.0\u00A0GB of 2.0\u00A0GB is here."))

        val failed = onThisPhoneStateOf(
            facts(downloads = mapOf(workerEntry.id to LocalModelDownload.Failed(workerEntry.id, LocalModelFailure.NO_NETWORK, 5, 100, resumable = true))),
        )
        val card = failed.card(workerEntry.id)
        assertEquals(listOf(ModelAction.TRY_AGAIN, ModelAction.CANCEL_DOWNLOAD), card.actions)
        assertEquals(StatusTone.ATTENTION, card.tone)
        assertTrue(card.status.contains("The internet connection was lost.") && card.status.contains("Try again goes on from there"))

        val wrong = onThisPhoneStateOf(
            facts(downloads = mapOf(workerEntry.id to LocalModelDownload.Failed(workerEntry.id, LocalModelFailure.WRONG_FILE, resumable = false))),
        )
        assertEquals(listOf(ModelAction.DOWNLOAD_AGAIN), wrong.card(workerEntry.id).actions)

        // A model made of several files: the first file matched, the second failed its check. The first is kept and
        // Cancel stays offered, so the owner can get the room back.
        val wrongSecond = onThisPhoneStateOf(
            facts(
                downloads = mapOf(
                    workerEntry.id to LocalModelDownload.Failed(workerEntry.id, LocalModelFailure.WRONG_FILE, 9_752_076_384, 21_272_334_624, resumable = false),
                ),
            ),
        )
        val second = wrongSecond.card(workerEntry.id)
        assertEquals(listOf(ModelAction.DOWNLOAD_AGAIN, ModelAction.CANCEL_DOWNLOAD), second.actions)
        assertTrue(second.status.contains("passed its check (9.8 GB) is kept") && second.status.contains("Cancel deletes it."), second.status)

        val full = onThisPhoneStateOf(
            facts(downloads = mapOf(workerEntry.id to LocalModelDownload.Failed(workerEntry.id, LocalModelFailure.NO_SPACE, 5, 100))),
        )
        assertTrue(full.warnings.any { it.text.startsWith("There is not enough free room for Sample worker.") })
    }

    @Test
    fun `the check after a download has no amount, and the card says what it does`() {
        val state = onThisPhoneStateOf(facts(downloads = mapOf(workerEntry.id to LocalModelDownload.Verifying(workerEntry.id, 100))))
        val card = state.card(workerEntry.id)
        assertEquals(-1f, card.progress)
        assertTrue(card.actions.isEmpty())
        assertTrue(card.status.startsWith("Checking that the file is the right one."))
    }

    @Test
    fun `an installed worker - step 1 done, Test this model first, then roles and Delete, and the team can be used`() {
        val team = OnPhoneTeamState(worker = worker.id)
        val state = onThisPhoneStateOf(facts(installed = listOf(worker), team = team))
        assertEquals("1 of 5 done", state.checklist.summary)
        assertTrue(state.checklist.steps[0].done)
        assertNull(state.checklist.steps[0].hint)
        val card = state.card(worker.id)
        assertEquals(listOf(ModelAction.TEST, ModelAction.USE_AS_CHECKER, ModelAction.DELETE), card.actions)
        assertEquals(listOf("Worker"), card.roles)
        assertEquals("Free licence: Apache-2.0", card.licence)
        assertTrue(state.team!!.canUse)
        assertEquals("Sample worker", state.team!!.worker)
        assertEquals("Tap to see the model, then \"Test this model\".", state.checklist.steps[2].hint)
    }

    @Test
    fun `everything done reads All 5 done, and the team card offers Go back`() {
        val team = OnPhoneTeamState(worker = worker.id, checker = checker.id, inUse = true)
        val state = onThisPhoneStateOf(
            facts(installed = listOf(worker, checker), team = team, tests = mapOf(worker.id to works(worker.id), checker.id to works(checker.id))),
        )
        assertTrue(state.checklist.allDone)
        assertEquals(PHONE_SETUP_ALL_DONE, state.checklist.summary)
        assertTrue(state.team!!.inUse)
        assertTrue(state.team!!.sentence.startsWith("Every agent except the Reviewer uses Sample worker; the Reviewer uses Sample checker."))
    }

    @Test
    fun `a test that ran shows the verdict, what was measured in plain words, and Copy report`() {
        val state = onThisPhoneStateOf(facts(installed = listOf(worker), tests = mapOf(worker.id to works(worker.id))))
        val test = assertNotNull(state.card(worker.id).test)
        assertEquals("Works.", test.verdict)
        assertTrue(test.canCopy)
        assertEquals("Tested 17 minutes ago.", test.whenText)
        assertEquals(
            listOf(
                "Loading took 4 seconds.",
                "Reading: about 52.5 words a second (420 text pieces in 6 seconds).",
                "Writing: about 6.0 words a second (96 text pieces in 12 seconds).",
                "Memory the model used: 3.2\u00A0GB.",
                "Free memory on the phone after the test: 5.7\u00A0GB of 14.7\u00A0GB.",
                "Phone heat: Normal.",
            ),
            test.lines,
        )
        assertTrue(state.checklist.steps[2].done)
    }

    @Test
    fun `a failed test is not done, points at the report, and a test read back after a restart has no report to copy`() {
        val failed = ModelTestRun.Finished(worker.id, works = false, at = 1, result = LocalBrainSamples.workingProbe(worker.toSpec()).copy(usedTool = false), verdict = "Answers, but cannot use tools: agents could only talk with it.")
        val state = onThisPhoneStateOf(facts(installed = listOf(worker), tests = mapOf(worker.id to failed)))
        assertFalse(state.checklist.steps[2].done)
        assertEquals("The last test did not work. Open the model below to copy its report.", state.checklist.steps[2].hint)
        assertTrue(state.card(worker.id).test!!.canCopy)

        val restored = ModelTestRun.Finished(worker.id, works = true, at = 1, result = null, verdict = "Works.")
        val after = onThisPhoneStateOf(facts(installed = listOf(worker), tests = mapOf(worker.id to restored)))
        val test = after.card(worker.id).test!!
        assertFalse(test.canCopy)
        assertTrue(after.checklist.steps[2].done)
    }

    @Test
    fun `while a test runs, its card offers Cancel the test`() {
        val state = onThisPhoneStateOf(facts(installed = listOf(worker), tests = mapOf(worker.id to ModelTestRun.Running(worker.id, 1))))
        assertEquals(ModelAction.CANCEL_TEST, state.card(worker.id).actions.first())
        assertTrue(state.card(worker.id).test!!.running)
        assertEquals("Testing now. It can take a few minutes.", state.checklist.steps[2].hint)
    }

    @Test
    fun `a deleted file whose record is still there offers Download again`() {
        val state = onThisPhoneStateOf(facts(registered = setOf(worker.id)))
        val card = state.card(worker.id)
        assertEquals(listOf(ModelAction.DOWNLOAD_AGAIN), card.actions)
        assertEquals(StatusTone.ATTENTION, card.tone)
    }

    @Test
    fun `a file the owner added is listed after the catalogue, with the warning that we have not tested it`() {
        val added = worker.copy(id = LocalModelId("my-model"), title = "my-model", origin = LocalModelOrigin.ADDED_BY_OWNER, scoredByUs = false, licenceName = null)
        val state = onThisPhoneStateOf(facts(installed = listOf(added)))
        assertEquals(listOf(workerEntry.id, checkerEntry.id, added.id), state.models.map { it.id })
        assertTrue(state.card(added.id).note!!.startsWith("You added this file."))
        assertNull(state.card(added.id).licence)
    }

    @Test
    fun `loaded models with Stop, and warnings from the engine host and the last test`() {
        val slots = listOf(
            BrainSlotState(0, worker.id, BrainPhase.READY, processMemoryBytes = 3L shl 30),
            BrainSlotState(1, checker.id, BrainPhase.STOPPED, stopped = BrainStopped(BrainStop.LOW_MEMORY, 1)),
        )
        val hot = works(worker.id).let { it.copy(result = it.result!!.copy(heat = PhoneHeat.HOT, freeMemoryBytes = 1L shl 30)) }
        val state = onThisPhoneStateOf(
            facts(
                installed = listOf(worker, checker), slots = slots, tests = mapOf(worker.id to hot),
                notices = setOf(BrainNotice.ONE_MODEL_AT_A_TIME), readiness = BrainReadiness.Unavailable("This phone cannot run models."),
            ),
        )
        assertEquals("Loaded and ready. It uses 3.0\u00A0GB of memory.", state.loaded[0].state)
        assertTrue(state.loaded[0].canStop)
        assertFalse(state.loaded[1].canStop)
        assertEquals("On this phone. Loaded and ready.", state.card(worker.id).status)
        val texts = state.warnings.map { it.text }
        assertEquals("This phone cannot run models.", texts[0])
        assertTrue(texts.contains(BrainNotice.ONE_MODEL_AT_A_TIME.sentence))
        assertTrue(texts.any { it.startsWith("Sample checker: ") })
        assertTrue(texts.any { it.startsWith("The phone was hot during the last test") })
        assertTrue(texts.any { it.startsWith("Memory was short during the last test: 1.0\u00A0GB free.") })
    }

    @Test
    fun `without the model store the screen is one sentence`() {
        val state = onThisPhoneStateOf(facts().copy(available = false))
        assertFalse(state.available)
        assertTrue(state.models.isEmpty())
    }

    @Test
    fun `no jargon and no promise of speed in anything the screen says`() {
        val states = listOf(
            onThisPhoneStateOf(facts()),
            onThisPhoneStateOf(facts(installed = listOf(worker, checker), team = OnPhoneTeamState(worker.id, checker.id, inUse = true), tests = mapOf(worker.id to works(worker.id)))),
            onThisPhoneStateOf(facts(downloads = mapOf(workerEntry.id to LocalModelDownload.Running(workerEntry.id, 1, 2, 3)))),
        )
        val texts = states.flatMap { s ->
            s.checklist.steps.flatMap { listOfNotNull(it.step.title, it.hint, it.spoken) } + listOf(s.checklist.summary) +
                listOfNotNull(s.team?.sentence, s.storage) + s.warnings.map { it.text } +
                s.models.flatMap { m -> listOfNotNull(m.status, m.note, m.description) + m.actions.map { it.label } + (m.test?.lines ?: emptyList()) }
        } + ON_THIS_PHONE_INTRO
        val banned = listOf("token", "gguf", "context window", "quantiz", "llama", "inference", "is fast", "runs fast", "quick", "instant")
        for (text in texts) for (word in banned) assertFalse(text.lowercase().contains(word), "\"$word\" in: $text")
    }

    @Test
    fun `time in words`() {
        assertEquals("less than a minute", timeInWords(59_000))
        assertEquals("about 1 minute", timeInWords(60_000))
        assertEquals("about 45 minutes", timeInWords(45 * 60_000L))
        assertEquals("about 2 hours", timeInWords(110 * 60_000L))
        assertEquals("1 minute 10 seconds", secondsInWords(70_000))
    }
}
