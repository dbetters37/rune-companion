package com.aicontrolcenter.app.ui.brain

import androidx.compose.runtime.Immutable
import com.aicontrolcenter.app.brain.ModelTestRun
import com.aicontrolcenter.app.ui.components.UserMessage
import com.aicontrolcenter.app.ui.components.formatBytes
import com.aicontrolcenter.app.ui.theme.StatusTone
import com.aicontrolcenter.core.localbrain.BrainNotice
import com.aicontrolcenter.core.localbrain.BrainPhase
import com.aicontrolcenter.core.localbrain.BrainProbeResult
import com.aicontrolcenter.core.localbrain.BrainReadiness
import com.aicontrolcenter.core.localbrain.BrainSlotState
import com.aicontrolcenter.core.localbrain.BrainSpeed
import com.aicontrolcenter.core.localbrain.BrainStop
import com.aicontrolcenter.core.localbrain.InstalledLocalModel
import com.aicontrolcenter.core.localbrain.LocalModelCatalogEntry
import com.aicontrolcenter.core.localbrain.LocalModelDownload
import com.aicontrolcenter.core.localbrain.LocalModelFailure
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.LocalModelOrigin
import com.aicontrolcenter.core.localbrain.LocalModelStorage
import com.aicontrolcenter.core.localbrain.LocalModelWait
import com.aicontrolcenter.core.localbrain.OnPhoneRole
import com.aicontrolcenter.core.localbrain.OnPhoneTeamState
import com.aicontrolcenter.core.localbrain.PhoneHeat
import java.util.Locale

/*
 * What "On this phone" shows, worked out from the ports' values by one pure function ([onThisPhoneStateOf]), so every
 * sentence and every button is tested without a screen. Words are for an owner who is not technical: sizes in GB,
 * time in words, no jargon; nothing promises a speed, because nothing has run on the owner's phone yet.
 */

/** The three lines on top of the screen: what this is. */
val ON_THIS_PHONE_INTRO: List<String> = listOf(
    "These models run on this phone itself: free to use, and what you ask them never leaves the phone.",
    "They are much slower than online models. One task can take many minutes.",
    "Nobody has run them on your phone yet, so how fast they are here is not known. \"Test this model\" finds out.",
)

/** The title of the set-up card. */
const val PHONE_SETUP_TITLE: String = "Set up your on-phone team"

const val PHONE_SETUP_ALL_DONE: String = "All 5 done: your on-phone team is in use."

/** The five set-up steps, in order. */
enum class PhoneStep(val number: Int, val title: String, val destination: String) {
    DOWNLOAD_WORKER(1, "Download the worker", "Show the worker"),
    DOWNLOAD_CHECKER(2, "Download the checker", "Show the checker"),
    TEST_WORKER(3, "Test the worker", "Show the worker"),
    TEST_CHECKER(4, "Test the checker", "Show the checker"),
    USE_TEAM(5, "Use my on-phone team", "Show your on-phone team"),
}

@Immutable
data class PhoneStepUi(
    val step: PhoneStep,
    val done: Boolean,
    /** What to do, or what happened, while it is not done; null when done. */
    val hint: String?,
    /** The model card the step leads to; null for the team card. */
    val target: LocalModelId?,
) {
    val statusLabel: String get() = if (done) "Done" else "Not done"

    /** What TalkBack reads for the row. */
    val spoken: String get() = "Step ${step.number}, ${step.title}, $statusLabel" + (hint?.let { ". $it" } ?: "")
}

@Immutable
data class PhoneChecklistUi(val steps: List<PhoneStepUi> = emptyList()) {
    val doneCount: Int get() = steps.count { it.done }
    val allDone: Boolean get() = steps.isNotEmpty() && steps.all { it.done }
    val summary: String get() = if (allDone) PHONE_SETUP_ALL_DONE else "$doneCount of ${steps.size} done"
}

/** The buttons a model card can show; each card shows the ones its state allows, the first one as the main button. */
enum class ModelAction(val label: String) {
    DOWNLOAD("Download"),
    DOWNLOAD_AGAIN("Download again"),
    PAUSE("Pause"),
    CONTINUE("Continue"),
    TRY_AGAIN("Try again"),
    USE_MOBILE_DATA("Use mobile data"),
    CANCEL_DOWNLOAD("Cancel download"),
    TEST("Test this model"),
    CANCEL_TEST("Cancel the test"),
    USE_AS_WORKER("Use as worker"),
    USE_AS_CHECKER("Use as checker"),
    DELETE("Delete"),
}

/** The outcome of "Test this model", for the card. */
@Immutable
data class ModelTestUi(
    val running: Boolean,
    /** "Works." or "Does not work: …"; null while running. */
    val verdict: String? = null,
    val works: Boolean = false,
    /** What was measured, one plain line each. */
    val lines: List<String> = emptyList(),
    /** The engine's own line about the processor, for whoever helps; null when not measured. */
    val processorLine: String? = null,
    /** True when the full report can be copied (a test of this start of the app). */
    val canCopy: Boolean = false,
    /** "Tested 3 minutes ago" style, or null. */
    val whenText: String? = null,
)

@Immutable
data class ModelCardUi(
    val id: LocalModelId,
    val title: String,
    val description: String,
    /** "2.6 GB". */
    val size: String,
    /** "Free licence: Apache 2.0", or null. */
    val licence: String?,
    /** The roles it has in the team ("Worker", "Checker"). */
    val roles: List<String>,
    /** One line: where it is. */
    val status: String,
    val tone: StatusTone,
    /** 0..1 while bytes arrive; -1 while the file is checked (no amount to show); null otherwise. */
    val progress: Float?,
    /** The main button first, then the others. */
    val actions: List<ModelAction>,
    /** A plain sentence the owner should know before choosing it, or null. */
    val note: String?,
    val test: ModelTestUi?,
    /** The "Download" button's text: "Download 2.6 GB". */
    val downloadLabel: String,
) {
    val installed: Boolean get() = ModelAction.TEST in actions || ModelAction.CANCEL_TEST in actions
}

@Immutable
data class TeamUi(
    val worker: String,
    val checker: String,
    val inUse: Boolean,
    /** What the team does now, in one or two sentences. */
    val sentence: String,
    /** "Use my on-phone team" can be tapped (a worker is chosen and on the phone). */
    val canUse: Boolean,
)

@Immutable
data class LoadedModelUi(val id: LocalModelId, val title: String, val state: String, val tone: StatusTone, val canStop: Boolean)

@Immutable
data class WarningUi(val text: String, val tone: StatusTone = StatusTone.ATTENTION)

@Immutable
data class OnThisPhoneUiState(
    val isLoading: Boolean = true,
    /** False in a build without the model store: the screen says so and offers nothing. */
    val available: Boolean = true,
    val checklist: PhoneChecklistUi = PhoneChecklistUi(),
    val team: TeamUi? = null,
    val warnings: List<WarningUi> = emptyList(),
    val models: List<ModelCardUi> = emptyList(),
    val loaded: List<LoadedModelUi> = emptyList(),
    /** "Model files use 2.6 GB. Free room on this phone: 40 GB." or null before it is read. */
    val storage: String? = null,
    val dialog: OnThisPhoneDialog? = null,
    val isBusy: Boolean = false,
    val message: UserMessage? = null,
)

/** Everything the screen is worked out from. */
data class OnThisPhoneFacts(
    val available: Boolean,
    val catalogue: List<LocalModelCatalogEntry>,
    val installed: List<InstalledLocalModel>,
    val downloads: Map<LocalModelId, LocalModelDownload>,
    val team: OnPhoneTeamState,
    val registered: Set<LocalModelId> = emptySet(),
    val slots: List<BrainSlotState> = emptyList(),
    val notices: Set<BrainNotice> = emptySet(),
    val readiness: BrainReadiness = BrainReadiness.Ready,
    val tests: Map<LocalModelId, ModelTestRun> = emptyMap(),
    val storage: LocalModelStorage? = null,
    val now: Long = 0,
)

/**
 * "2.7 GB": the size of a model file, a download or free room, in the phone's own storage units (1 GB = 1,000,000,000
 * bytes, as the phone's storage settings count), so the numbers here match the ones the owner sees there.
 */
fun sizeText(bytes: Long): String {
    val (value, unit) = when {
        bytes >= 1_000_000_000L -> bytes / 1_000_000_000.0 to "GB"
        bytes >= 1_000_000L -> bytes / 1_000_000.0 to "MB"
        else -> return formatBytes(bytes)
    }
    return String.format(Locale.ROOT, if (value >= 100) "%.0f\u00A0%s" else "%.1f\u00A0%s", value, unit)
}

/** "3.2 GB": an amount of memory, in the units the phone states its memory in (16 GB of memory is 16 x 1024 x 1024 x 1024 bytes). */
fun memoryText(bytes: Long): String = formatBytes(bytes)

/** "about 4 minutes", "about 2 hours", "less than a minute". */
fun timeInWords(millis: Long): String {
    val minutes = Math.round(millis / 60_000.0)
    return when {
        millis < 60_000 -> "less than a minute"
        minutes < 60 -> if (minutes == 1L) "about 1 minute" else "about $minutes minutes"
        else -> {
            val hours = Math.round(millis / 3_600_000.0)
            if (hours == 1L) "about 1 hour" else "about $hours hours"
        }
    }
}

/** "4 seconds", "1 minute 10 seconds". */
fun secondsInWords(millis: Long): String {
    val seconds = Math.round(millis / 1000.0)
    return when {
        seconds < 1 -> "less than a second"
        seconds == 1L -> "1 second"
        seconds < 60 -> "$seconds seconds"
        else -> {
            val m = seconds / 60
            val s = seconds % 60
            (if (m == 1L) "1 minute" else "$m minutes") + if (s == 0L) "" else " $s seconds"
        }
    }
}

fun onThisPhoneStateOf(facts: OnThisPhoneFacts): OnThisPhoneUiState {
    if (!facts.available) return OnThisPhoneUiState(isLoading = false, available = false)
    val installedById = facts.installed.associateBy { it.id }
    val catalogueIds = facts.catalogue.map { it.id }.toSet()
    val titles = facts.catalogue.associate { it.id to it.title } + facts.installed.associate { it.id to it.title }
    fun title(id: LocalModelId?): String? = id?.let { titles[it] ?: it.value }

    val cards = facts.catalogue.map { entry -> cardOf(entry.id, entry, installedById[entry.id], facts) } +
        facts.installed.filter { it.id !in catalogueIds }.map { cardOf(it.id, null, it, facts) }

    val workerEntry = facts.catalogue.firstOrNull { it.suggestedRole == OnPhoneRole.WORKER }
    val checkerEntry = facts.catalogue.firstOrNull { it.suggestedRole == OnPhoneRole.CHECKER }
    val workerId = facts.team.worker?.takeIf { it in installedById } ?: workerEntry?.id
    val checkerId = facts.team.checker?.takeIf { it in installedById } ?: checkerEntry?.id

    fun downloadStep(step: PhoneStep, id: LocalModelId?, role: OnPhoneRole): PhoneStepUi {
        val done = facts.team.modelFor(role)?.let { it in installedById } == true || (id != null && id in installedById)
        val download = id?.let { facts.downloads[it] }
        val hint = when {
            done -> null
            download != null && download.isActive -> "Downloading now. It goes on when you leave this screen."
            download is LocalModelDownload.Paused -> "Paused. Tap Continue on the model below."
            download is LocalModelDownload.Failed -> "The download stopped: ${download.why.sentence}"
            else -> "Tap to see the model, then Download."
        }
        return PhoneStepUi(step, done, hint, id)
    }

    fun testStep(step: PhoneStep, id: LocalModelId?): PhoneStepUi {
        val run = id?.let { facts.tests[it] }
        val done = run is ModelTestRun.Finished && run.works && id in installedById
        val hint = when {
            done -> null
            id == null || id !in installedById -> "Download it first."
            run is ModelTestRun.Running -> "Testing now. It can take a few minutes."
            run is ModelTestRun.Finished -> "The last test did not work. Open the model below to copy its report."
            else -> "Tap to see the model, then \"Test this model\"."
        }
        return PhoneStepUi(step, done, hint, id)
    }

    val useStep = PhoneStepUi(
        PhoneStep.USE_TEAM,
        done = facts.team.inUse,
        hint = when {
            facts.team.inUse -> null
            facts.team.worker == null || facts.team.worker !in installedById -> "Download the worker first."
            else -> "Tap to see your on-phone team, then \"Use my on-phone team\"."
        },
        target = null,
    )

    val checklist = PhoneChecklistUi(
        listOf(
            downloadStep(PhoneStep.DOWNLOAD_WORKER, workerId, OnPhoneRole.WORKER),
            downloadStep(PhoneStep.DOWNLOAD_CHECKER, checkerId, OnPhoneRole.CHECKER),
            testStep(PhoneStep.TEST_WORKER, workerId),
            testStep(PhoneStep.TEST_CHECKER, checkerId),
            useStep,
        ),
    )

    val workerTitle = title(facts.team.worker?.takeIf { it in installedById })
    val checkerTitle = title(facts.team.checker?.takeIf { it in installedById })
    val team = TeamUi(
        worker = workerTitle ?: "Not chosen yet",
        checker = checkerTitle ?: "Not chosen yet",
        inUse = facts.team.inUse,
        sentence = when {
            facts.team.inUse -> "Every agent except the Reviewer uses ${workerTitle ?: "the worker"}; the Reviewer uses " +
                "${checkerTitle ?: "the worker too"}. Nothing goes to an online AI service. Your other models come back when you go back."
            workerTitle == null -> "Download the worker first. Then every agent except the Reviewer can use it, and the Reviewer uses the checker."
            else -> "Every agent except the Reviewer will use the worker, and the Reviewer the checker. Your other models are set " +
                "aside until you go back to them."
        },
        canUse = workerTitle != null,
    )

    return OnThisPhoneUiState(
        isLoading = false,
        available = true,
        checklist = checklist,
        team = team,
        warnings = warningsOf(facts, ::title),
        models = cards,
        loaded = facts.slots.map { slot -> loadedOf(slot, title(slot.modelId) ?: slot.modelId.value) },
        storage = facts.storage?.let {
            val used = if (it.usedBytes > 0) "Model files use ${sizeText(it.usedBytes)}." else "No model files on this phone yet."
            "$used Free room on this phone: ${sizeText(it.freeBytes)}."
        },
    )
}

private fun cardOf(id: LocalModelId, entry: LocalModelCatalogEntry?, installed: InstalledLocalModel?, facts: OnThisPhoneFacts): ModelCardUi {
    val title = installed?.title ?: entry?.title ?: id.value
    val sizeBytes = installed?.totalBytes ?: entry?.totalBytes ?: 0
    val download = facts.downloads[id]?.takeIf { it !is LocalModelDownload.Cancelled && !(installed != null && it is LocalModelDownload.Done) }
    val roles = facts.team.rolesOf(id).filter { installed != null }.map { it.title }
    val run = facts.tests[id]
    val slot = facts.slots.firstOrNull { it.modelId == id && it.phase != BrainPhase.STOPPED }

    var progress: Float? = null
    val actions = ArrayList<ModelAction>()
    val (status, tone) = when {
        installed != null -> {
            if (run is ModelTestRun.Running) actions += ModelAction.CANCEL_TEST else actions += ModelAction.TEST
            if (OnPhoneRole.WORKER !in facts.team.rolesOf(id)) actions += ModelAction.USE_AS_WORKER
            if (OnPhoneRole.CHECKER !in facts.team.rolesOf(id)) actions += ModelAction.USE_AS_CHECKER
            actions += ModelAction.DELETE
            when (slot?.phase) {
                BrainPhase.LOADING -> "On this phone. Loading now." to StatusTone.WORKING
                BrainPhase.BUSY -> "On this phone. Working now." to StatusTone.WORKING
                BrainPhase.READY -> "On this phone. Loaded and ready." to StatusTone.READY
                else -> "On this phone." to StatusTone.READY
            }
        }
        download is LocalModelDownload.Waiting -> {
            progress = fraction(download.bytesDone, download.bytesTotal)
            actions += ModelAction.PAUSE
            if (download.why == LocalModelWait.WIFI) actions += ModelAction.USE_MOBILE_DATA
            actions += ModelAction.CANCEL_DOWNLOAD
            // A wait for a connection can be long: the app does not stay running for it, so say when it goes on.
            val later = if (download.why == LocalModelWait.QUEUED) "" else " It goes on by itself when the connection is back, while the app is open or the next time you open it."
            download.why.sentence + later to StatusTone.WAITING
        }
        download is LocalModelDownload.Running -> {
            progress = fraction(download.bytesDone, download.bytesTotal)
            actions += ModelAction.PAUSE
            actions += ModelAction.CANCEL_DOWNLOAD
            val left = download.bytesPerSecond?.takeIf { it > 0 && download.bytesTotal > 0 }
                ?.let { ", ${timeInWords((download.bytesTotal - download.bytesDone) * 1000 / it)} left" } ?: ""
            val verb = if (download.fromThisPhone) "Copying" else "Downloading"
            val total = if (download.bytesTotal > 0) " of ${sizeText(download.bytesTotal)}" else ""
            "$verb: ${sizeText(download.bytesDone)}$total$left. It goes on when you leave this screen." to StatusTone.WORKING
        }
        download is LocalModelDownload.Verifying -> {
            progress = -1f
            "Checking that the file is the right one. This takes a minute or two." to StatusTone.WORKING
        }
        download is LocalModelDownload.Paused -> {
            progress = fraction(download.bytesDone, download.bytesTotal)
            actions += ModelAction.CONTINUE
            actions += ModelAction.CANCEL_DOWNLOAD
            "Paused: ${sizeText(download.bytesDone)} of ${sizeText(download.bytesTotal)} is here. Continue goes on from there." to StatusTone.WAITING
        }
        download is LocalModelDownload.Failed -> {
            if (download.resumable) {
                actions += ModelAction.TRY_AGAIN
                actions += ModelAction.CANCEL_DOWNLOAD
            } else if (entry != null) {
                actions += ModelAction.DOWNLOAD_AGAIN
                // A model made of several files: a file that arrived whole before the one that failed is kept.
                if (download.bytesDone > 0) actions += ModelAction.CANCEL_DOWNLOAD
            }
            val keep = when {
                download.bytesDone <= 0 -> ""
                download.resumable -> " What arrived is kept: Try again goes on from there."
                else -> " What arrived before it and passed its check (${sizeText(download.bytesDone)}) is kept: Download again " +
                    "fetches only the rest. Cancel deletes it."
            }
            "The download stopped. ${download.why.sentence}$keep" to StatusTone.ATTENTION
        }
        entry != null && id in facts.registered -> {
            actions += ModelAction.DOWNLOAD_AGAIN
            "Its file is not on this phone any more. Agents that use it cannot work until you download it again." to StatusTone.ATTENTION
        }
        else -> {
            actions += ModelAction.DOWNLOAD
            "Not on this phone yet." to StatusTone.INFO
        }
    }

    val note = when {
        installed?.origin == LocalModelOrigin.ADDED_BY_OWNER ->
            "You added this file. We have not tested it with the app's tools, so we cannot say how well agents work with it."
        (entry?.scoredByUs ?: installed?.scoredByUs) == false -> "We have not tested this model with the app's tools ourselves."
        else -> entry?.note
    }

    return ModelCardUi(
        id = id,
        title = title,
        description = entry?.description ?: "A model file you added from this phone.",
        size = sizeText(sizeBytes),
        licence = (installed?.licenceName ?: entry?.licenceName)?.let { "Free licence: $it" },
        roles = roles,
        status = status,
        tone = tone,
        progress = progress,
        actions = actions,
        note = note,
        test = testOf(run, facts.now),
        downloadLabel = "Download ${sizeText(sizeBytes)}",
    )
}

private fun fraction(done: Long, total: Long): Float? = if (total > 0) (done.toDouble() / total).toFloat().coerceIn(0f, 1f) else null

private fun testOf(run: ModelTestRun?, now: Long): ModelTestUi? = when (run) {
    null, is ModelTestRun.Cancelled -> null
    is ModelTestRun.Running -> ModelTestUi(
        running = true,
        lines = listOf("Loading the model, asking one short question and asking it to use a tool. This can take a few minutes; you can leave this screen."),
    )
    is ModelTestRun.Finished -> {
        val result = run.result
        ModelTestUi(
            running = false,
            verdict = run.verdict,
            works = run.works,
            lines = result?.let(::measuredLines) ?: listOf("The full report of this test was kept only until the app closed. Test again for a new one."),
            processorLine = result?.processorFeatures,
            canCopy = result != null,
            whenText = agoText(run.at, now),
        )
    }
}

/** What the test measured, in plain words, with the raw numbers. */
fun measuredLines(result: BrainProbeResult): List<String> = buildList {
    result.loadMillis?.let {
        add(if (result.alreadyLoaded) "It was already loaded, so no load time was measured." else "Loading took ${secondsInWords(it)}.")
    } ?: add("Load time: not measured.")
    add("Reading: ${speedWords(result.reading)}")
    add("Writing: ${speedWords(result.writing)}")
    add("Memory the model used: ${result.processMemoryBytes?.let(::memoryText) ?: "not measured"}.")
    val free = result.freeMemoryBytes?.let { free -> result.totalMemoryBytes?.let { "${memoryText(free)} of ${memoryText(it)}" } ?: memoryText(free) }
    add("Free memory on the phone after the test: ${free ?: "not measured"}.")
    add("Phone heat: ${result.heat.words}.")
    if (result.safeMode) add("It ran in safe mode, with the processor's basic code only, so it was slower than it could be.")
}

private fun speedWords(speed: BrainSpeed?): String {
    if (speed == null) return "not measured."
    val words = speed.wordsPerSecond ?: return "too little to measure (${speed.tokens} text pieces in ${secondsInWords(speed.millis)})."
    return String.format(Locale.US, "about %.1f words a second (%d text pieces in %s).", words, speed.tokens, secondsInWords(speed.millis))
}

private fun agoText(at: Long, now: Long): String? {
    if (at <= 0 || now <= 0) return null
    val ago = now - at
    return when {
        ago < 60_000 -> "Tested just now."
        ago < 24 * 3_600_000L -> "Tested ${timeInWords(ago).removePrefix("about ")} ago."
        else -> "Tested ${ago / (24 * 3_600_000L)} day(s) ago."
    }
}

private fun loadedOf(slot: BrainSlotState, title: String): LoadedModelUi {
    val memory = slot.processMemoryBytes?.let { " It uses ${memoryText(it)} of memory." } ?: ""
    val safe = if (slot.safeMode) " Safe mode: slower." else ""
    return when (slot.phase) {
        BrainPhase.LOADING -> LoadedModelUi(slot.modelId, title, "Loading.$safe", StatusTone.WORKING, canStop = true)
        BrainPhase.READY -> LoadedModelUi(slot.modelId, title, "Loaded and ready.$memory$safe", StatusTone.READY, canStop = true)
        BrainPhase.BUSY -> LoadedModelUi(slot.modelId, title, "Working.$memory$safe", StatusTone.WORKING, canStop = true)
        BrainPhase.STOPPED -> LoadedModelUi(slot.modelId, title, slot.stopped?.why?.sentence ?: "Stopped.", stoppedTone(slot.stopped?.why), canStop = false)
    }
}

private fun stoppedTone(why: BrainStop?): StatusTone = when (why) {
    null, BrainStop.ASKED -> StatusTone.DISABLED
    else -> StatusTone.ATTENTION
}

private fun warningsOf(facts: OnThisPhoneFacts, title: (LocalModelId?) -> String?): List<WarningUi> = buildList {
    (facts.readiness as? BrainReadiness.Unavailable)?.let { add(WarningUi(it.sentence)) }
    facts.notices.forEach { add(WarningUi(it.sentence, StatusTone.WAITING)) }
    facts.slots.filter { it.phase == BrainPhase.STOPPED && it.stopped?.why != null && it.stopped?.why != BrainStop.ASKED }.forEach {
        add(WarningUi("${title(it.modelId)}: ${it.stopped!!.why.sentence}"))
    }
    facts.slots.filter { it.safeMode && it.phase != BrainPhase.STOPPED }.forEach {
        add(WarningUi("${title(it.modelId)} runs in safe mode: it stopped twice while loading, so it now uses the processor's basic code only. It is slower.", StatusTone.WAITING))
    }
    // What the newest test saw: heat and memory.
    val latest = facts.tests.values.filterIsInstance<ModelTestRun.Finished>().mapNotNull { it.result }.maxByOrNull { it.at }
    if (latest != null) {
        if (latest.heat == PhoneHeat.HOT || latest.heat == PhoneHeat.VERY_HOT) {
            add(WarningUi("The phone was hot during the last test (${latest.heat.words.lowercase()}). Speeds measured then are lower than usual; let it cool before long work."))
        }
        val free = latest.freeMemoryBytes
        if (free != null && free < LOW_FREE_MEMORY) {
            add(WarningUi("Memory was short during the last test: ${memoryText(free)} free. Close other apps before you start long work."))
        }
    }
    facts.downloads.values.filterIsInstance<LocalModelDownload.Failed>().filter { it.why == LocalModelFailure.NO_SPACE }.forEach {
        add(WarningUi("There is not enough free room for ${title(it.id)}. Delete photos, videos or apps you do not need, then tap Try again."))
    }
}

private const val LOW_FREE_MEMORY: Long = 2L * 1024 * 1024 * 1024
