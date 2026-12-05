package com.aicontrolcenter.brain.host

import com.aicontrolcenter.core.localbrain.BrainSpec
import com.aicontrolcenter.core.localbrain.BrainStop
import com.aicontrolcenter.core.localbrain.BrainStopped
import com.aicontrolcenter.core.localbrain.LocalModelId
import java.io.File
import java.io.IOException

/*
 * The host's rules that are plain arithmetic: how many threads, how much memory a model needs and
 * what to do when it is short, what Android's word about a dead process means, and safe mode.
 */

/** How many threads an engine computes with. */
internal object ThreadChoice {
    /** More threads than this did not help the models this was built with, and heat the phone. */
    const val MOST: Int = 6

    /** A core counts as fast when its top speed is at least this share of the fastest core's. */
    private const val FAST_SHARE = 0.75

    /**
     * The phone's fast cores, at most [MOST], and never more than its cores less two (the app and the system need
     * room: an engine that fights for cores is many times slower than one with a thread less). At least one.
     *
     * @param requested what the spec asks for, kept when it fits the phone.
     * @param frequencies each core's top speed (kHz); empty or without numbers: every core counts as fast.
     */
    fun choose(requested: Int?, cores: Int, frequencies: List<Long?>): Int {
        val all = cores.coerceAtLeast(1)
        if (requested != null) return requested.coerceIn(1, all)
        val known = frequencies.filterNotNull().filter { it > 0 }
        val fast = if (known.isEmpty()) all else known.count { it >= known.max() * FAST_SHARE }
        return minOf(fast, MOST, all - 2).coerceAtLeast(1)
    }
}

/** What to do before a model is loaded. */
internal enum class LoadDecision {
    /** Load it. */
    LOAD,

    /** Stop the engine that is loaded and idle first, then look again. */
    STOP_OTHER_FIRST,

    /** Not enough memory even with nothing else loaded. */
    REFUSE,
}

/**
 * D9: before a model is loaded beside another, two things are checked. First, whether the two fit side by side at
 * all: together they may take at most [PAIR_SHARE] of the phone's memory, by each model's stated estimate
 * ([BrainSpec.residentBytes]) or, without one, by its file and window ([needed]). A model that needs most of the phone's
 * memory (Qwen4 35B-A3B, about 9.5 GB) therefore never shares it with the checker (about 5.5 GB): the idle one is
 * stopped first, and the two take turns. Second, the phone's free memory now; when it is short, the idle engine is
 * stopped first as well.
 *
 * The numbers are ESTIMATES made on a build machine, not on a phone: how much of a model file a phone keeps in memory of
 * its own is not known yet ("Test this model" reports it). So the rule for a model alone leans towards trying: a load
 * that does not fit ends only the engine's own process, which the host reports in plain words.
 */
internal object MemoryPolicy {
    /** What an engine needs beyond its model file and its window. */
    const val OVERHEAD_BYTES: Long = 512L * 1024 * 1024

    /** Memory of the window per token: the larger of the two measured models (512 MiB at 16,384 tokens). */
    const val BYTES_PER_WINDOW_TOKEN: Long = 32L * 1024

    /**
     * With nothing else loaded, a model is tried when at least this share of what it needs is available: the
     * phone makes room by closing apps in the background, and the model file's pages need not all stay in memory.
     */
    const val TRY_SHARE: Double = 0.5

    /**
     * Two loaded models may together take at most this share of the phone's memory: 10 GB of the owner's 16 GB, the
     * rest is Android's, the app's and other apps'. Qwen3.5 4B (about 3.3 GB) and Gemma 4 E4B (about 5.5 GB) fit side
     * by side; Qwen4 35B-A3B (about 9.5 GB) and either of them do not.
     */
    const val PAIR_SHARE: Double = 0.625

    /** The phone's memory when it cannot be read: the owner's phone has 16 GB. */
    const val ASSUMED_TOTAL_BYTES: Long = 16_000_000_000L

    /** What loading a model file of [fileBytes] with a window of [contextWindow] tokens is taken to need. */
    fun needed(fileBytes: Long, contextWindow: Int): Long = fileBytes + contextWindow.toLong() * BYTES_PER_WINDOW_TOKEN + OVERHEAD_BYTES

    /** What [spec] is taken to need: its stated estimate, or [needed] from its first file's size. */
    fun needed(spec: BrainSpec, fileBytes: Long): Long = spec.residentBytes ?: needed(fileBytes, spec.contextWindow)

    /** True when models that need [neededBytes] and [othersBytes] may be loaded side by side on a phone of [totalBytes]. */
    fun fitsBeside(neededBytes: Long, othersBytes: Long, totalBytes: Long?): Boolean {
        val total = totalBytes?.takeIf { it > 0 } ?: ASSUMED_TOTAL_BYTES
        return neededBytes + othersBytes <= (total * PAIR_SHARE).toLong()
    }

    /**
     * @param reading the phone's memory now; null when it cannot be read (then the model is loaded, alone when
     *   [oneAtATime] or when it does not fit beside the other by the estimates).
     * @param otherLoaded another engine is loaded (it is idle: only one answers at a time).
     * @param oneAtATime the phone stopped an engine twice in a row: only one model is kept loaded.
     * @param othersBytes what the loaded engines are taken to need ([needed]); 0 when none is loaded.
     */
    fun decide(neededBytes: Long, reading: MemoryReading?, otherLoaded: Boolean, oneAtATime: Boolean, othersBytes: Long = 0): LoadDecision {
        if (otherLoaded && oneAtATime) return LoadDecision.STOP_OTHER_FIRST
        if (otherLoaded && !fitsBeside(neededBytes, othersBytes, reading?.totalBytes)) return LoadDecision.STOP_OTHER_FIRST
        if (reading == null) return LoadDecision.LOAD
        if (reading.totalBytes in 1 until neededBytes) return if (otherLoaded) LoadDecision.STOP_OTHER_FIRST else LoadDecision.REFUSE
        val room = reading.availableBytes - reading.thresholdBytes
        if (!reading.low && room >= neededBytes) return LoadDecision.LOAD
        if (otherLoaded) return LoadDecision.STOP_OTHER_FIRST
        return if (reading.availableBytes >= neededBytes * TRY_SHARE) LoadDecision.LOAD else LoadDecision.REFUSE
    }
}

/** What Android's record of an engine process's end means for the owner. */
internal object ExitMeaning {
    private const val SIGKILL = 9

    /**
     * @param record Android's record, or null when it has none (before Android 11, or not written in time).
     * @param wasLoading the engine had not finished loading its model.
     */
    fun stopFor(record: ExitRecord?, wasLoading: Boolean, at: Long): BrainStopped {
        val crashed = if (wasLoading) BrainStop.CRASHED_WHILE_LOADING else BrainStop.CRASHED
        if (record == null) return BrainStopped(crashed, at, "Android gave no reason for the end of the engine's process.")
        val words = describe(record)
        return when {
            record.kind == ExitKind.LOW_MEMORY -> BrainStopped(BrainStop.LOW_MEMORY, at, words)
            // A phone that does not report low-memory kills shows them as a plain kill.
            record.kind == ExitKind.SIGNALED && record.status == SIGKILL && !record.lowMemoryReported ->
                BrainStopped(BrainStop.LOW_MEMORY, at, "$words; this phone does not report low-memory kills, so that is the likely reason")
            else -> BrainStopped(crashed, at, words)
        }
    }

    /** SIGILL, SIGTRAP, SIGABRT, SIGBUS, SIGFPE, SIGSEGV: the engine's own code failed. */
    private val FAULT_SIGNALS = setOf(4, 5, 6, 7, 8, 11)

    /**
     * True when [record] says the engine's own code failed: a crash, or a fault signal. Only such ends count toward safe
     * mode (the baseline processor code). An end Android chose (frozen, too much use, the user, a permission, an update,
     * a plain kill) says nothing about the processor code and does not. No record at all is counted, as nothing else is
     * known.
     */
    fun isCrash(record: ExitRecord?): Boolean = when (record?.kind) {
        null, ExitKind.CRASH, ExitKind.CRASH_NATIVE -> true
        ExitKind.SIGNALED -> record.status in FAULT_SIGNALS
        else -> false
    }

    private fun describe(record: ExitRecord): String {
        val kind = when (record.kind) {
            ExitKind.LOW_MEMORY -> "ended by Android for memory"
            ExitKind.SIGNALED -> "killed by signal ${record.status}"
            ExitKind.CRASH_NATIVE -> "native crash (signal ${record.status})"
            ExitKind.CRASH -> "crash"
            ExitKind.EXIT_SELF -> "ended itself with code ${record.status}"
            ExitKind.ANR -> "not responding"
            ExitKind.INITIALIZATION_FAILURE -> "could not start"
            ExitKind.USER_REQUESTED -> "ended at the user's request"
            ExitKind.USER_STOPPED -> "ended because the user stopped"
            ExitKind.EXCESSIVE_RESOURCE_USAGE -> "ended by Android for using too much"
            ExitKind.DEPENDENCY_DIED -> "ended because something it needed ended"
            ExitKind.PERMISSION_CHANGE -> "ended because a permission changed"
            ExitKind.PACKAGE_UPDATED -> "ended because the app was updated"
            ExitKind.FREEZER -> "ended while frozen"
            ExitKind.OTHER -> "ended by Android"
            ExitKind.UNKNOWN -> "ended for a reason Android does not give"
        }
        // Android's own words name processes and numbers, never anything an engine was asked.
        val more = record.description?.trim()?.take(MAX_DESCRIPTION)?.takeIf { it.isNotEmpty() }
        return if (more == null) kind else "$kind ($more)"
    }

    private const val MAX_DESCRIPTION = 160
}

/**
 * Safe mode: a model whose engine ended while it was loading twice in a row is started with the
 * baseline processor code only from then on (slower, but it runs on every processor of its kind),
 * until the app is updated. Which models are in safe mode is remembered in a small file, so the two
 * failed starts are not repeated every time the app starts.
 */
internal class SafeModes(
    /** Where the list is kept, or null to keep it in memory only. Asked on first use. */
    private val file: () -> File?,
    /** Changes when the app is installed anew or updated: a new build may have fixed what failed. Asked on first use. */
    private val buildStamp: () -> String,
) {
    private val crashesInARow = HashMap<LocalModelId, Int>()
    private val stamp: String by lazy(buildStamp)
    private val target: File? by lazy(file)
    private val safe: MutableSet<LocalModelId> by lazy { read() }

    @Synchronized
    fun isSafe(id: LocalModelId): Boolean = id in safe

    /** The engine of [id] ended while loading (not for memory). Returns true when [id] is in safe mode from now on. */
    @Synchronized
    fun endedWhileLoading(id: LocalModelId): Boolean {
        val count = (crashesInARow[id] ?: 0) + 1
        crashesInARow[id] = count
        if (count >= CRASHES_FOR_SAFE_MODE && safe.add(id)) write()
        return id in safe
    }

    /** The engine of [id] loaded its model. */
    @Synchronized
    fun loaded(id: LocalModelId) {
        crashesInARow.remove(id)
    }

    private fun read(): MutableSet<LocalModelId> {
        val lines = try {
            target?.takeIf { it.isFile }?.readLines(Charsets.UTF_8).orEmpty()
        } catch (e: IOException) {
            emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
        if (lines.firstOrNull() != stamp) return HashSet()
        return lines.drop(1).map { LocalModelId(it.trim()) }.filter { it.isWellFormed }.toHashSet()
    }

    private fun write() {
        val target = target ?: return
        try {
            target.parentFile?.mkdirs()
            target.writeText((listOf(stamp) + safe.map { it.value }.sorted()).joinToString("\n"), Charsets.UTF_8)
        } catch (e: IOException) {
            // Safe mode then lasts until the app closes; the next start finds it again after two failed loads.
        } catch (e: SecurityException) {
            // The same.
        }
    }

    companion object {
        const val CRASHES_FOR_SAFE_MODE: Int = 2
    }
}
