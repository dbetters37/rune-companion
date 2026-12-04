package com.aicontrolcenter.brain.engine

import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The committed native libraries, checked without running them: the phone's arm64 libraries can run
 * nowhere here (the emulator is x86_64), so what can be proved from the files is proved here.
 *
 *  - every library is a 64-bit ELF file for its folder's processor;
 *  - both processors carry the same libraries apart from the processor-code variants, and each has
 *    the baseline variant safe mode loads;
 *  - every library a library needs is beside it or one of Android's own;
 *  - every loadable segment is aligned to 16 KB (phones with 16 KB memory pages refuse less);
 *  - the engine's own library offers every method [NativeEngine] calls;
 *  - the files are exactly the ones tools/brain/native-manifest.txt lists, byte for byte, built from
 *    the commit tools/brain/build-native.sh pins.
 */
class NativeLibrariesTest {
    private val brainDir = File(System.getProperty("aicc.brainDir") ?: "brain")
    private val manifestFile = File(System.getProperty("aicc.nativeManifest") ?: "tools/brain/native-manifest.txt")
    private val buildScript = File(manifestFile.parentFile, "build-native.sh")

    private val folders: Map<String, File> = mapOf(
        "arm64-v8a" to File(brainDir, "src/main/jniLibs/arm64-v8a"),
        "x86_64" to File(brainDir, "src/debug/jniLibs/x86_64"),
    )

    private fun libraries(abi: String): List<File> =
        folders.getValue(abi).listFiles { file -> file.name.endsWith(".so") }.orEmpty().sortedBy { it.name }

    @Test
    fun everyLibraryIsA64BitElfFileForItsProcessorWithSegmentsAlignedTo16Kb() {
        for ((abi, machine) in mapOf("arm64-v8a" to EM_AARCH64, "x86_64" to EM_X86_64)) {
            val files = libraries(abi)
            assertTrue(files.size >= 10, "$abi: the libraries are committed (${files.size} found in ${folders[abi]})")
            for (file in files) {
                val elf = Elf.read(file)
                assertEquals(machine, elf.machine, "${file.name} ($abi) is for another processor")
                assertTrue(elf.loadAlignments.isNotEmpty(), "${file.name} has no loadable segment")
                elf.loadAlignments.forEach { align ->
                    assertTrue(align >= PAGE_16K && align % PAGE_16K == 0L, "${file.name} ($abi): a segment is aligned to $align bytes")
                }
                // The processor-code variants are loaded by their path and carry no name; every other library is found
                // by the name inside it, which must be its file's.
                val expected = if (file.name.startsWith(EngineRuntime.PROCESSOR_CODE_PREFIX)) null else file.name
                assertEquals(expected, elf.soname, "${file.name}: its own name inside differs")
            }
        }
    }

    @Test
    fun bothProcessorsCarryTheSameLibrariesApartFromTheProcessorCode() {
        fun common(abi: String) = libraries(abi).map { it.name }.filterNot { it.startsWith(EngineRuntime.PROCESSOR_CODE_PREFIX) }.toSet()
        assertEquals(common("arm64-v8a"), common("x86_64"))
        for (abi in folders.keys) {
            val variants = libraries(abi).map { it.name }.filter { it.startsWith(EngineRuntime.PROCESSOR_CODE_PREFIX) }
            assertTrue(variants.isNotEmpty(), "$abi: no processor code")
            assertTrue(
                variants.any { name -> EngineRuntime.BASELINE_NAMES.any { name == "${EngineRuntime.PROCESSOR_CODE_PREFIX}$it.so" } },
                "$abi: safe mode needs the baseline processor code, found $variants",
            )
        }
        assertTrue("lib${NativeEngine.NAME}.so" in common("arm64-v8a"))
    }

    @Test
    fun everyNeededLibraryIsBesideItOrOneOfAndroidsOwn() {
        for (abi in folders.keys) {
            val here = libraries(abi).map { it.name }.toSet()
            for (file in libraries(abi)) {
                val missing = Elf.read(file).needed.filterNot { it in here || it in ANDROID_LIBRARIES }
                assertEquals(emptyList(), missing, "${file.name} ($abi) needs libraries that are not there")
            }
        }
    }

    @Test
    fun theEnginesLibraryOffersEveryMethodTheEngineProcessCalls() {
        val methods = NativeEngine::class.java.declaredMethods.filter { Modifier.isNative(it.modifiers) }.map { it.name }.toSet()
        assertEquals(setOf("redirectOutput", "loadBackends", "systemInfo", "run", "stop"), methods)
        for (abi in folders.keys) {
            val symbols = Elf.read(File(folders.getValue(abi), "lib${NativeEngine.NAME}.so")).dynamicSymbols
            methods.forEach { name ->
                val symbol = "Java_com_aicontrolcenter_brain_engine_NativeEngine_$name"
                assertTrue(symbol in symbols, "$abi: $symbol is not exported")
            }
        }
    }

    @Test
    fun theFilesAreExactlyTheOnesTheNativeManifestLists() {
        val lines = manifestFile.readLines()
        val pinned = Regex("""PINNED_COMMIT="([0-9a-f]{40})"""").find(buildScript.readText())?.groupValues?.get(1)
        assertEquals("llama.cpp commit: $pinned", lines.first { it.startsWith("llama.cpp commit:") })
        val listed = lines.filterNot { it.startsWith("#") || ':' in it || it.isBlank() }.map { line ->
            val (abi, name, bytes, sha) = line.trim().split(Regex("\\s+"))
            Listed(abi, name, bytes.toLong(), sha)
        }.sortedWith(compareBy({ it.abi }, { it.name }))
        val committed = folders.flatMap { (abi, _) ->
            libraries(abi).map { Listed(abi, it.name, it.length(), sha256(it)) }
        }.sortedWith(compareBy({ it.abi }, { it.name }))
        assertEquals(listed, committed, "the committed libraries differ from tools/brain/native-manifest.txt: run tools/brain/build-native.sh")
    }

    private data class Listed(val abi: String, val name: String, val bytes: Long, val sha256: String)

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    /** What this test reads of a 64-bit little-endian ELF file. */
    private class Elf(
        val machine: Int,
        val loadAlignments: List<Long>,
        val needed: List<String>,
        val soname: String?,
        val dynamicSymbols: Set<String>,
    ) {
        companion object {
            fun read(file: File): Elf {
                val bytes = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                require(bytes.getInt(0) == 0x464c457f) { "${file.name} is not an ELF file" }
                require(bytes.get(4).toInt() == 2 && bytes.get(5).toInt() == 1) { "${file.name} is not 64-bit little-endian" }
                val machine = bytes.getShort(0x12).toInt() and 0xffff
                val phoff = bytes.getLong(0x20).toInt()
                val phentsize = bytes.getShort(0x36).toInt() and 0xffff
                val phnum = bytes.getShort(0x38).toInt() and 0xffff

                class Segment(val type: Int, val offset: Long, val vaddr: Long, val filesz: Long, val align: Long)
                val segments = (0 until phnum).map { i ->
                    val at = phoff + i * phentsize
                    Segment(bytes.getInt(at), bytes.getLong(at + 8), bytes.getLong(at + 16), bytes.getLong(at + 32), bytes.getLong(at + 48))
                }
                fun fileOffset(vaddr: Long): Int {
                    val load = segments.first { it.type == PT_LOAD && vaddr >= it.vaddr && vaddr < it.vaddr + it.filesz }
                    return (vaddr - load.vaddr + load.offset).toInt()
                }
                fun string(at: Int): String {
                    var end = at
                    while (bytes.get(end).toInt() != 0) end++
                    return String(ByteArray(end - at) { bytes.get(at + it) }, Charsets.UTF_8)
                }

                val dynamic = segments.first { it.type == PT_DYNAMIC }
                val entries = generateSequence(dynamic.offset.toInt()) { it + 16 }
                    .map { bytes.getLong(it) to bytes.getLong(it + 8) }
                    .takeWhile { it.first != DT_NULL }
                    .toList()
                val strtab = fileOffset(entries.first { it.first == DT_STRTAB }.second)
                val strsz = entries.first { it.first == DT_STRSZ }.second.toInt()
                val needed = entries.filter { it.first == DT_NEEDED }.map { string(strtab + it.second.toInt()) }
                val soname = entries.firstOrNull { it.first == DT_SONAME }?.let { string(strtab + it.second.toInt()) }
                // Every name in the dynamic string table: the exported symbols are among them.
                val names = String(ByteArray(strsz) { bytes.get(strtab + it) }, Charsets.UTF_8).split('\u0000').toSet()
                return Elf(machine, segments.filter { it.type == PT_LOAD }.map { it.align }, needed, soname, names)
            }
        }
    }

    private companion object {
        const val EM_X86_64 = 62
        const val EM_AARCH64 = 183
        const val PT_LOAD = 1
        const val PT_DYNAMIC = 2
        const val DT_NULL = 0L
        const val DT_NEEDED = 1L
        const val DT_STRTAB = 5L
        const val DT_STRSZ = 10L
        const val DT_SONAME = 14L
        const val PAGE_16K = 16_384L

        /** Android's own libraries an app's library may need (the NDK's stable system libraries this build uses). */
        val ANDROID_LIBRARIES = setOf("libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so")
    }
}
