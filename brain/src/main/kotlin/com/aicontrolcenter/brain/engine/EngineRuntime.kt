package com.aicontrolcenter.brain.engine

import android.os.ParcelFileDescriptor
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One engine process's whole job: start the model server once with the settings it is given, keep
 * its log, say what it is doing, and end the process when asked or when the server has stopped.
 *
 * The server library keeps state for the whole process, so there is exactly one start per process;
 * the app gets a new model, or new settings, by starting a new process.
 *
 * @param nativeLibraryDir the folder the app's native libraries were unpacked to; the processor
 *   code is picked from the files in it.
 * @param endProcess ends this process now.
 */
internal class EngineRuntime(
    private val nativeLibraryDir: String,
    private val endProcess: () -> Unit,
    private val native: Native = Native.Real,
) {
    /** The native calls, so a test can stand in for the library. */
    interface Native {
        fun load()
        fun redirectOutput(fd: Int): Int
        fun loadBackends(directory: String, onlyFile: String?): Int
        fun systemInfo(): String?
        fun run(arguments: Array<String>): Int
        fun stop()

        object Real : Native {
            override fun load() = NativeEngine.load()
            override fun redirectOutput(fd: Int): Int = NativeEngine.redirectOutput(fd)
            override fun loadBackends(directory: String, onlyFile: String?): Int = NativeEngine.loadBackends(directory, onlyFile)
            override fun systemInfo(): String? = NativeEngine.systemInfo()
            override fun run(arguments: Array<String>): Int = NativeEngine.run(arguments)
            override fun stop() = NativeEngine.stop()
        }
    }

    private val started = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val serverReturned = CountDownLatch(1)
    private val watch = EngineLogWatch()

    @Volatile private var phase = EnginePhase.IDLE
    @Volatile private var exitCode: Int? = null
    @Volatile private var port: Int? = null
    @Volatile private var systemInfo: String? = null
    @Volatile private var processorCode: String? = null
    @Volatile private var threads: Int? = null
    @Volatile private var safeMode = false
    @Volatile private var failure: String? = null
    @Volatile private var log: RotatingLog? = null

    /** Starts the engine. False when this process already started one, or when [request] is not a whole one. */
    fun start(request: EngineRequest?): Boolean {
        if (request == null) return false
        if (!started.compareAndSet(false, true)) return false
        phase = EnginePhase.STARTING
        threads = request.threads
        safeMode = request.safeMode
        // The server reads requests, parses chat templates and runs the model on this thread and on threads it makes
        // itself; a program's first thread has 8 MB of stack, so this one gets as much and more.
        Thread(null, { serve(request) }, "brain-server", SERVER_STACK_BYTES).start()
        return true
    }

    private fun serve(request: EngineRequest) {
        val log = RotatingLog(File(request.logPath)).also { this.log = it }
        try {
            log.append("engine: starting slot ${request.slot}, model ${request.modelId}, safe mode ${request.safeMode}")
            val chosenPort = prepareChannel(request.channel)
            native.load()
            pumpOutput(log)
            val baseline = if (request.safeMode) baselineLibrary() else null
            if (request.safeMode && baseline == null) {
                fail(log, "safe mode was asked for but this build has no baseline processor code")
                return
            }
            val registered = native.loadBackends(nativeLibraryDir, baseline?.path)
            processorCode = loadedProcessorCode()
            systemInfo = native.systemInfo()?.trim()?.takeIf { it.isNotEmpty() }
            log.append("engine: processor code ${processorCode ?: "unknown"} of ${availableProcessorCode().joinToString(", ")}")
            log.append("engine: system_info: n_threads = ${request.threads} | ${systemInfo ?: "unknown"}")
            if (registered <= 0) {
                fail(log, "no processor code could be loaded from the app's libraries")
                return
            }
            val arguments = BrainArguments.build(request, chosenPort)
            log.append("engine: server arguments: ${BrainArguments.forLog(arguments)}")
            port = chosenPort
            phase = EnginePhase.RUNNING
            val code = native.run(arguments.toTypedArray())
            exitCode = code
            phase = EnginePhase.EXITED
            log.append("engine: server returned $code")
        } catch (e: Throwable) {
            // An UnsatisfiedLinkError (no library for this processor), a file that cannot be made, anything else.
            fail(log, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            serverReturned.countDown()
            lingerThenEnd()
        }
    }

    private fun fail(log: RotatingLog, why: String) {
        failure = why
        phase = EnginePhase.FAILED
        log.append("engine: could not start: $why")
    }

    /**
     * Makes the channel's place ready and returns the loopback port, or null for a socket file. A socket file left by
     * an engine that ended is deleted first: the server cannot listen on a name that exists.
     */
    private fun prepareChannel(channel: EngineChannel): Int? = when (channel) {
        is EngineChannel.SocketFile -> {
            val file = File(channel.path)
            file.parentFile?.let { folder ->
                folder.mkdirs()
                RotatingLog.ownerOnly(folder)
            }
            if (file.exists() && !file.delete()) throw IOException("the old socket file could not be removed")
            null
        }
        // A free port, found by asking the system for one and giving it back at once.
        is EngineChannel.Loopback -> ServerSocket(0, 1, InetAddress.getByName(BrainArguments.LOOPBACK_ADDRESS)).use { it.localPort }
    }

    /** Everything native code prints goes through a pipe into the filtered log file. */
    private fun pumpOutput(log: RotatingLog) {
        val pipe = ParcelFileDescriptor.createPipe()
        val redirected = native.redirectOutput(pipe[1].fd)
        // The streams hold their own copies now.
        pipe[1].close()
        if (redirected != 0) {
            pipe[0].close()
            log.append("engine: the server's log could not be captured ($redirected)")
            return
        }
        val reader = BufferedReader(InputStreamReader(ParcelFileDescriptor.AutoCloseInputStream(pipe[0]), Charsets.UTF_8))
        Thread({
            val filter = EngineLogFilter()
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val written = filter.filter(line)
                    watch.observe(line, written)
                    log.append(written)
                }
            } catch (e: IOException) {
                // The process is ending.
            }
        }, "brain-log").apply { isDaemon = true }.start()
    }

    /** The processor code every processor of this kind runs: the one named for the oldest. */
    private fun baselineLibrary(): File? = BASELINE_NAMES.map { File(nativeLibraryDir, "$PROCESSOR_CODE_PREFIX$it.so") }.firstOrNull { it.isFile }

    private fun availableProcessorCode(): List<String> = File(nativeLibraryDir).list().orEmpty()
        .filter { it.startsWith(PROCESSOR_CODE_PREFIX) && it.endsWith(".so") }
        .map { it.removePrefix(PROCESSOR_CODE_PREFIX).removeSuffix(".so") }.sorted()

    /** Which processor code is in this process's memory now: the others were tried and let go. */
    private fun loadedProcessorCode(): String? = try {
        File("/proc/self/maps").useLines { lines ->
            lines.mapNotNull { PROCESSOR_CODE_IN_MAPS.find(it)?.groupValues?.get(1) }.toSet().sorted().joinToString("+").takeIf { it.isNotEmpty() }
        }
    } catch (e: IOException) {
        null
    }

    /** Asks the server to stop and ends this process: at once when the server returns, after [STOP_GRACE_MS] otherwise. */
    fun stop() {
        if (!stopping.compareAndSet(false, true)) return
        Thread({
            if (phase == EnginePhase.RUNNING) {
                try {
                    native.stop()
                } catch (e: Throwable) {
                    // The process ends below whatever happened.
                }
                try {
                    serverReturned.await(STOP_GRACE_MS, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    // Ends below.
                }
            }
            endProcess()
        }, "brain-stop").start()
    }

    /** The app let go of this process: it ends, so the model's memory is given back at once. */
    fun released() = endProcess()

    /**
     * After the server returned by itself (it refused its settings or the model file), the app still has to read why:
     * the process stays a little, then ends.
     */
    private fun lingerThenEnd() {
        if (stopping.get()) return
        Thread({
            try {
                Thread.sleep(LINGER_MS)
            } catch (e: InterruptedException) {
                // Ends below.
            }
            endProcess()
        }, "brain-linger").apply { isDaemon = true }.start()
    }

    fun state(): EngineState {
        val memory = ProcessMemory.ofThisProcess()
        return EngineState(
            phase = phase,
            exitCode = exitCode,
            loaded = watch.loaded,
            port = port,
            bindFailed = watch.bindFailed,
            systemInfo = systemInfo,
            processorCode = processorCode,
            threads = threads,
            safeMode = safeMode,
            residentBytes = memory?.residentBytes,
            privateBytes = memory?.privateBytes,
            filePagesBytes = memory?.filePagesBytes,
            swappedBytes = memory?.swappedBytes,
            lastLine = failure ?: watch.lastTrouble,
        )
    }

    companion object {
        const val PROCESSOR_CODE_PREFIX: String = "libggml-cpu-"

        /** The baseline of each processor family this build has libraries for. */
        val BASELINE_NAMES: List<String> = listOf("android_armv8.0_1", "x64")

        private val PROCESSOR_CODE_IN_MAPS = Regex("""/libggml-cpu-([A-Za-z0-9_.]+)\.so""")
        private const val SERVER_STACK_BYTES = 32L * 1024 * 1024
        private const val STOP_GRACE_MS = 1_500L
        private const val LINGER_MS = 10_000L
    }
}

/** A process's memory as the system counts it (`/proc/<pid>/status`), in bytes. */
internal data class ProcessMemory(val residentBytes: Long, val privateBytes: Long?, val filePagesBytes: Long?, val swappedBytes: Long?) {
    companion object {
        fun ofThisProcess(): ProcessMemory? = try {
            parse(File("/proc/self/status").readLines())
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }

        /** [lines] of a `status` file: "VmRSS:   5931234 kB". */
        fun parse(lines: List<String>): ProcessMemory? {
            fun kilobytes(name: String): Long? = lines.firstOrNull { it.startsWith("$name:") }
                ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()?.times(1024)
            val resident = kilobytes("VmRSS") ?: return null
            return ProcessMemory(resident, kilobytes("RssAnon"), kilobytes("RssFile"), kilobytes("VmSwap"))
        }
    }
}
