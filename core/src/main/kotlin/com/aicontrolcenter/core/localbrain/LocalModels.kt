package com.aicontrolcenter.core.localbrain

import com.aicontrolcenter.core.registry.Locality
import com.aicontrolcenter.core.registry.ProviderKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.Serializable

/*
 * The model files of "On this phone": the catalogue the app offers, what is on the phone, and
 * getting a file onto it (download, or a file the owner picks) and off it again. Implemented for
 * Android in `:device`; the fake is in `:testkit`. The files live in the app's own internal
 * storage that no backup takes; they are never part of the app's backup file.
 *
 * The store knows files, nothing else: not engines ([LocalBrainHost]), not the registry and not
 * agents ([OnPhoneTeam] ties those together).
 */

/**
 * An on-phone model's own id: a catalogue entry's id, or the one the store gave a file the owner
 * added. Lower-case letters, digits, dots, dashes and underscores only: it is also the name the
 * model has on the wire ([OnPhoneModels.descriptor]) and part of its registry id.
 */
@Serializable
@JvmInline
value class LocalModelId(val value: String) {
    override fun toString(): String = value

    /** True for a value every side can use as it is. */
    val isWellFormed: Boolean get() = value.isNotEmpty() && value.length <= MAX_LENGTH && value.all { it in ALLOWED }

    companion object {
        const val MAX_LENGTH: Int = 64
        private const val ALLOWED = "abcdefghijklmnopqrstuvwxyz0123456789._-"

        /**
         * The id of a file the owner added, from its name: "My Model.Q4.gguf" gives "file-my-model.q4". The store adds a
         * number when the id is taken by another file.
         */
        fun forFile(fileName: String): LocalModelId {
            val base = fileName.substringAfterLast('/').substringBeforeLast('.').lowercase()
                .map { if (it in ALLOWED) it else '-' }.joinToString("")
                .trim('-', '.', '_').replace(Regex("-{2,}"), "-")
            return LocalModelId("file-" + base.take(MAX_LENGTH - 8).ifEmpty { "model" })
        }
    }
}

/** What a model on this phone is used for in the on-phone team. */
enum class OnPhoneRole(val title: String, val description: String) {
    /** Does the work: every agent except the Reviewer. */
    WORKER("Worker", "Does the work: every agent except the Reviewer uses it."),

    /** Checks the worker's results: the Reviewer. A different model than the worker sees different mistakes. */
    CHECKER("Checker", "Checks the work: the Reviewer uses it."),
}

/**
 * How a model file is run and what the app is told about it. Stated for every on-phone model,
 * never guessed from its name.
 */
@Serializable
data class LocalModelSettings(
    /** How much the engine keeps in mind at once, in tokens ([BrainSpec.contextWindow]). */
    val contextWindow: Int = DEFAULT_CONTEXT_WINDOW,
    /** The most tokens in one answer ([BrainSpec.answerCap]); also what the registry states as the model's output limit. */
    val answerCap: Int = DEFAULT_ANSWER_CAP,
    /**
     * By how many percent the app is told less than [contextWindow]: the app's own count of a request comes out lower
     * than the engine's, by a margin that differs from model to model, so the app must believe the window smaller than it is.
     */
    val windowMarginPercent: Int = DEFAULT_WINDOW_MARGIN_PERCENT,
    /** The engine-wide thinking budget ([BrainSpec.thinkingBudget]); null: the engine's default. */
    val thinkingBudget: Int? = null,
    /** The model makes tool calls in its own format, which the engine turns into structured calls. */
    val toolCalling: Boolean = true,
    /**
     * About how much of the phone's memory the model takes while it is loaded, in bytes (an estimate, stated per model:
     * a model file can be much larger or smaller than what stays in memory). The host uses it to decide whether two
     * models fit side by side or must take turns ([BrainSpec.residentBytes]). Null: worked out from the file's size.
     */
    val residentBytes: Long? = null,
) {
    init {
        require(contextWindow > 0 && answerCap > 0) { "Window and answer cap must be positive." }
        require(windowMarginPercent in 0..90) { "The margin is a percentage between 0 and 90." }
        require(residentBytes == null || residentBytes > 0) { "A memory estimate is positive." }
    }

    /** The window the registry states for the model: [contextWindow] less the margin. */
    val toldWindow: Int get() = (contextWindow.toLong() * (100 - windowMarginPercent) / 100).toInt()

    companion object {
        const val DEFAULT_CONTEXT_WINDOW: Int = 8_192
        const val DEFAULT_ANSWER_CAP: Int = 2_048

        /** The larger of the measured margins, for a file nothing is known about. */
        const val DEFAULT_WINDOW_MARGIN_PERCENT: Int = 20
    }
}

/**
 * One file of a model that is made of several. The engine is given the first file and finds the others beside it by
 * their names (`<name>-00001-of-00002.gguf`, `<name>-00002-of-00002.gguf`), so every file keeps its own name and all
 * of them are in the same folder.
 */
data class LocalModelFile(
    /** The file's name in the app's storage, the same as on the download server. */
    val fileName: String,
    val sizeBytes: Long,
    /** Lower-case hex of the file's SHA-256; null for a file nothing was checked of. */
    val sha256: String? = null,
    /** Where it is fetched from (a catalogue file), or null. */
    val url: String? = null,
) {
    init {
        require(fileName.isNotEmpty() && '/' !in fileName && !fileName.startsWith(".")) { "A plain file name." }
        require(sizeBytes > 0) { "A model file has a size." }
        require(sha256 == null || (sha256.length == 64 && sha256.all { it in "0123456789abcdef" })) { "sha256 is 64 lower-case hex digits." }
    }
}

/**
 * A model the app offers to download: a pinned file with its size and checksum, and for a model made of several files
 * the others in [moreFiles]. Each file is checked against its own checksum.
 */
data class LocalModelCatalogEntry(
    val id: LocalModelId,
    /** Its name on screen. */
    val title: String,
    /** What it is good for, in plain words. */
    val description: String,
    /** The role the app suggests for it, or null for a file that fits neither default. */
    val suggestedRole: OnPhoneRole? = null,
    /** The file's name in the app's storage. */
    val fileName: String,
    val sizeBytes: Long,
    /** Lower-case hex of the file's SHA-256. A download is offered only after it matched. */
    val sha256: String,
    /**
     * Where the file is fetched from: an https address pinned to one revision. Plain http is accepted only for an
     * address on this phone or the owner's own network (the rule providers follow, [Locality.infer]): a test's server.
     */
    val url: String,
    /** The name of the licence the file is offered under, shown before the download. */
    val licenceName: String,
    /** False for a file the app's makers did not test with the agents' tools: the screen says so. */
    val scoredByUs: Boolean = true,
    val settings: LocalModelSettings = LocalModelSettings(),
    /** One more plain sentence where the owner should know something before choosing ("Runs one at a time."), or null. */
    val note: String? = null,
    /**
     * The model's other files, in order, for a model made of several (the first is [fileName]); each with its size,
     * checksum and pinned address. Empty for a model of one file.
     */
    val moreFiles: List<LocalModelFile> = emptyList(),
) {
    init {
        require(sizeBytes > 0) { "A catalogue file has a size." }
        require(sha256.length == 64 && sha256.all { it in "0123456789abcdef" }) { "sha256 is 64 lower-case hex digits." }
        require(fetchable(url)) { "A catalogue file is fetched over https." }
        require(moreFiles.all { it.sha256 != null && it.url != null && fetchable(it.url) }) { "Every file of a catalogue model has a checksum and an https address." }
        require(files.map { it.fileName }.toSet().size == files.size) { "Each file of a model has its own name." }
    }

    /** Every file of the model, the one the engine is given first. */
    val files: List<LocalModelFile> get() = listOf(LocalModelFile(fileName, sizeBytes, sha256, url)) + moreFiles

    /** What the whole download is: every file together. */
    val totalBytes: Long get() = sizeBytes + moreFiles.sumOf { it.sizeBytes }

    private companion object {
        fun fetchable(url: String): Boolean =
            url.startsWith("https://") || (url.startsWith("http://") && Locality.infer(ProviderKind.OPENAI_COMPATIBLE, url) != Locality.CLOUD)
    }
}

/** Where an installed file came from. */
enum class LocalModelOrigin {
    /** Downloaded from the catalogue and checked against its checksum. */
    CATALOGUE,

    /** A file the owner picked on this phone; copied into the app's storage. Nothing about it was checked but that it copied whole. */
    ADDED_BY_OWNER,
}

/** A model file that is on this phone, whole and ready to load. */
data class InstalledLocalModel(
    val id: LocalModelId,
    val title: String,
    val fileName: String,
    /** Absolute path of the file in the app's private storage. */
    val path: String,
    val sizeBytes: Long,
    /** The file's SHA-256 as checked (catalogue) or computed while it was copied (added by the owner); null if never computed. */
    val sha256: String? = null,
    val origin: LocalModelOrigin = LocalModelOrigin.CATALOGUE,
    val settings: LocalModelSettings = LocalModelSettings(),
    val scoredByUs: Boolean = true,
    val licenceName: String? = null,
    /** Epoch milliseconds. */
    val installedAt: Long = 0,
    /** The model's other files, for a model made of several; they are in the same folder as [path]. */
    val moreFiles: List<LocalModelFile> = emptyList(),
) {
    /** Room every file of the model takes. */
    val totalBytes: Long get() = sizeBytes + moreFiles.sumOf { it.sizeBytes }

    /** Every file of the model, [path] first. */
    val paths: List<String> get() = listOf(path) + moreFiles.map { path.substringBeforeLast('/', "") + "/" + it.fileName }

    /**
     * What its engine is started with. The provider and "Test this model" both use this, so they share one engine
     * instead of loading the file twice.
     */
    fun toSpec(threads: Int? = null): BrainSpec = BrainSpec(
        modelId = id,
        modelPath = path,
        contextWindow = settings.contextWindow,
        answerCap = settings.answerCap,
        threads = threads,
        thinkingBudget = settings.thinkingBudget,
        residentBytes = settings.residentBytes,
    )
}

/** Why a download or the copy of an added file did not finish. */
enum class LocalModelFailure(
    /** For the owner. */
    val sentence: String,
) {
    NO_SPACE("There is not enough free room on this phone."),
    NO_NETWORK("The internet connection was lost."),

    /** The server answered with an error, or sent something else than the file. */
    SERVER("The download server did not send the file."),

    /** The file arrived but its checksum is not the expected one. It was deleted. */
    WRONG_FILE("The downloaded file is not the expected one, so it was deleted."),

    /** The picked file could not be read (the other app withdrew it, or it is not a model file). */
    UNREADABLE("The file could not be read."),

    /** Writing to the app's storage failed. */
    STORAGE("The file could not be saved on this phone."),
}

/** Why a download waits without having failed. */
enum class LocalModelWait(val sentence: String) {
    /** Another download runs first. */
    QUEUED("Waiting for another download to finish."),
    NETWORK("Waiting for an internet connection."),

    /** The owner did not allow mobile data for it and the phone left Wi-Fi. */
    WIFI("Waiting for Wi-Fi."),
}

/**
 * Where one file is on its way onto the phone: a catalogue download, or the copy of a file the
 * owner added ([fromThisPhone]). Byte counts are of the file; `bytesTotal` is 0 when not known.
 */
sealed interface LocalModelDownload {
    val id: LocalModelId

    /** True for the copy of a file the owner picked on this phone, false for a download. */
    val fromThisPhone: Boolean

    /** Started, not moving yet, for the reason given. */
    data class Waiting(
        override val id: LocalModelId,
        val why: LocalModelWait = LocalModelWait.QUEUED,
        val bytesDone: Long = 0,
        val bytesTotal: Long = 0,
        override val fromThisPhone: Boolean = false,
    ) : LocalModelDownload

    data class Running(
        override val id: LocalModelId,
        val bytesDone: Long,
        val bytesTotal: Long,
        /** Recent speed, or null before it can be told. */
        val bytesPerSecond: Long? = null,
        override val fromThisPhone: Boolean = false,
    ) : LocalModelDownload

    /** Every byte is here; the checksum is being worked out. The file is not offered yet. */
    data class Verifying(override val id: LocalModelId, val bytesTotal: Long = 0, override val fromThisPhone: Boolean = false) : LocalModelDownload

    /** On the phone and listed as installed. */
    data class Done(override val id: LocalModelId, val model: InstalledLocalModel, override val fromThisPhone: Boolean = false) : LocalModelDownload

    /** Stopped by a failure. What arrived is kept where [resumable], so "Try again" goes on from there. */
    data class Failed(
        override val id: LocalModelId,
        val why: LocalModelFailure,
        val bytesDone: Long = 0,
        val bytesTotal: Long = 0,
        val resumable: Boolean = true,
        /** For a report only: an HTTP status, an error name. */
        val detail: String? = null,
        override val fromThisPhone: Boolean = false,
    ) : LocalModelDownload

    /** Stopped by the owner; what arrived is kept and [LocalModelStore.resumeDownload] goes on from there. */
    data class Paused(
        override val id: LocalModelId,
        val bytesDone: Long,
        val bytesTotal: Long,
        override val fromThisPhone: Boolean = false,
    ) : LocalModelDownload

    /** Given up by the owner; what had arrived was deleted. */
    data class Cancelled(override val id: LocalModelId, override val fromThisPhone: Boolean = false) : LocalModelDownload

    /** True while the store is still working on it or will by itself. */
    val isActive: Boolean get() = this is Waiting || this is Running || this is Verifying
}

/** The answer to starting a download, a resume or the copy of an added file. */
sealed interface LocalModelStart {
    /** Under way; follow [id] in [LocalModelStore.downloads]. For an added file, [id] is the id the store gave it. */
    data class Started(val id: LocalModelId) : LocalModelStart

    /** It is on the phone already. */
    data class AlreadyInstalled(val model: InstalledLocalModel) : LocalModelStart

    /**
     * The phone lacks the room: what is still to be fetched of the model (every file of it) and one more gigabyte
     * ([LocalModelStore.SPARE_BYTES]) must be free.
     */
    data class NotEnoughSpace(val neededBytes: Long, val freeBytes: Long) : LocalModelStart

    /** The phone is on mobile data. Ask the owner, then start again with `allowMobileData = true`. */
    data class OnMobileData(val sizeBytes: Long) : LocalModelStart

    data object NoNetwork : LocalModelStart

    /** Not started for another reason; [sentence] is for the owner. */
    data class Refused(val sentence: String) : LocalModelStart
}

/** Room the model files take and room that is left, in bytes. */
data class LocalModelStorage(val usedBytes: Long = 0, val freeBytes: Long = 0)

/** What checking an installed file again found. */
enum class LocalModelFileCheck { INTACT, DAMAGED, MISSING, NOT_CHECKABLE }

/**
 * The installed model files, read only: what the provider of kind ON_DEVICE holds to find a model's
 * file and settings. It offers no way to fetch, add or delete a file ([ReadOnlyLocalModels]).
 */
interface InstalledLocalModels {
    /** The installed models, oldest first: emitted once they are read from storage, and again after every change. */
    fun observeInstalled(): Flow<List<InstalledLocalModel>>

    /** The installed models as storage has them now. Waits for the first read, so it never answers "none" too early. */
    suspend fun installed(): List<InstalledLocalModel>

    /** The installed model with this id, or null when its file is not on the phone (any more): [LocalBrainTexts.downloadAgain]. */
    suspend fun find(id: LocalModelId): InstalledLocalModel? = installed().firstOrNull { it.id == id }
}

/**
 * The owner's store of model files. Owner-only in the app's architecture test: it spends the
 * owner's data plan and storage and deletes files, so nothing an agent reaches may hold it. What
 * agent-facing code needs is [InstalledLocalModels] through [ReadOnlyLocalModels].
 *
 * A download goes on while the screen is off and the app is in the background, picks up where it
 * stopped after a break, and is offered only after its checksum matched. Every call returns
 * quickly: the transfer itself runs in the store and shows in [downloads].
 */
interface LocalModelStore : InstalledLocalModels {
    /** The files the app offers, in the order the screen lists them. */
    val catalogue: List<LocalModelCatalogEntry>

    /**
     * Every file on its way, and the last outcome of each since the app started, by model id. An entry that reached
     * [LocalModelDownload.Done], [LocalModelDownload.Failed] or [LocalModelDownload.Cancelled] stays until
     * [dismiss] or a new start.
     */
    val downloads: StateFlow<Map<LocalModelId, LocalModelDownload>>

    /**
     * Starts fetching the catalogue file [id]. Checks first that the room is there (the file's size and
     * [SPARE_BYTES]) and that the phone is not on mobile data unless [allowMobileData].
     */
    suspend fun startDownload(id: LocalModelId, allowMobileData: Boolean = false): LocalModelStart

    /** Stops a running download and keeps what arrived ([LocalModelDownload.Paused]). No-op when none runs. */
    suspend fun pauseDownload(id: LocalModelId)

    /** Goes on with a paused or failed download from where it stopped, with the same checks as [startDownload]. */
    suspend fun resumeDownload(id: LocalModelId, allowMobileData: Boolean = false): LocalModelStart

    /** Gives a download up and deletes what arrived ([LocalModelDownload.Cancelled]). No-op when there is none. */
    suspend fun cancelDownload(id: LocalModelId)

    /** Forgets the finished, failed or cancelled entry of [id] in [downloads]. */
    suspend fun dismiss(id: LocalModelId)

    /**
     * Copies a model file the owner picked into the app's storage. [contentUri] is the `content://` address the
     * system's file picker returned, as text. The copy shows in [downloads] under the id in the answer, with
     * [LocalModelDownload.fromThisPhone] set, and the file is installed with default [LocalModelSettings].
     */
    suspend fun importFile(contentUri: String): LocalModelStart

    /**
     * Deletes the installed file [id] and anything half-fetched of it. Returns false when there was nothing. Stop the
     * model's engine first ([LocalBrainHost.stop]): the store does not know engines.
     */
    suspend fun delete(id: LocalModelId): Boolean

    /** Works the installed file's checksum out again and compares it. Slow for a large file. */
    suspend fun verify(id: LocalModelId): LocalModelFileCheck

    /** Room taken by installed and half-fetched files, and free room. */
    suspend fun storage(): LocalModelStorage

    companion object {
        /** Free room a download needs beyond the file's own size: one gigabyte. */
        const val SPARE_BYTES: Long = 1024L * 1024L * 1024L
    }

    /** No model store in this build: nothing is offered, nothing is installed, every start is refused. */
    object Unavailable : LocalModelStore {
        override val catalogue: List<LocalModelCatalogEntry> = emptyList()
        override val downloads: StateFlow<Map<LocalModelId, LocalModelDownload>> =
            MutableStateFlow(emptyMap<LocalModelId, LocalModelDownload>()).asStateFlow()

        override fun observeInstalled(): Flow<List<InstalledLocalModel>> = flowOf(emptyList())

        override suspend fun installed(): List<InstalledLocalModel> = emptyList()

        override suspend fun startDownload(id: LocalModelId, allowMobileData: Boolean): LocalModelStart = LocalModelStart.Refused(LocalBrainTexts.UNAVAILABLE)

        override suspend fun pauseDownload(id: LocalModelId) {}

        override suspend fun resumeDownload(id: LocalModelId, allowMobileData: Boolean): LocalModelStart = LocalModelStart.Refused(LocalBrainTexts.UNAVAILABLE)

        override suspend fun cancelDownload(id: LocalModelId) {}

        override suspend fun dismiss(id: LocalModelId) {}

        override suspend fun importFile(contentUri: String): LocalModelStart = LocalModelStart.Refused(LocalBrainTexts.UNAVAILABLE)

        override suspend fun delete(id: LocalModelId): Boolean = false

        override suspend fun verify(id: LocalModelId): LocalModelFileCheck = LocalModelFileCheck.MISSING

        override suspend fun storage(): LocalModelStorage = LocalModelStorage()
    }
}

/**
 * The installed models read only, as a separate object: nothing holding it can be cast to the
 * [LocalModelStore] behind it. The app's architecture walk allows the store only inside this view.
 */
class ReadOnlyLocalModels(private val source: InstalledLocalModels) : InstalledLocalModels {
    override fun observeInstalled(): Flow<List<InstalledLocalModel>> = source.observeInstalled()

    override suspend fun installed(): List<InstalledLocalModel> = source.installed()

    override suspend fun find(id: LocalModelId): InstalledLocalModel? = source.find(id)

    override fun toString(): String = "ReadOnlyLocalModels"
}
