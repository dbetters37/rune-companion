package com.aicontrolcenter.device.brain

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The `split.count` of a GGUF header, found after long tokenizer lists, whatever the file is called. */
class GgufHeaderTest {
    @Test
    fun `the split count is found after a long list of tokens and other values`() {
        val bytes = gguf(splitCount = 2, tokens = 50_000)
        assertEquals(2L, GgufHeader.splitCount(ByteArrayInputStream(bytes)))
    }

    @Test
    fun `a single file has no split count, or one of 1`() {
        assertNull(GgufHeader.splitCount(ByteArrayInputStream(gguf(splitCount = null, tokens = 100))))
        assertEquals(1L, GgufHeader.splitCount(ByteArrayInputStream(gguf(splitCount = 1, tokens = 100))))
    }

    @Test
    fun `anything else is not known`() {
        assertNull(GgufHeader.splitCount(ByteArrayInputStream("GGUF".toByteArray())), "cut short")
        assertNull(GgufHeader.splitCount(ByteArrayInputStream("hello world, not a model".toByteArray())), "not GGUF")
        assertNull(GgufHeader.splitCount(ByteArrayInputStream(gguf(splitCount = 2, tokens = 50_000)), limitBytes = 10_000), "header above the limit")
        val cut = gguf(splitCount = 2, tokens = 1_000).let { it.copyOf(it.size - 64 - 1) }
        assertNull(GgufHeader.splitCount(ByteArrayInputStream(cut)), "the key itself cut short")
    }

    companion object {
        /** A GGUF version 3 header like the first part of a split model: general keys, a tokenizer, then the split keys. */
        fun gguf(splitCount: Int?, tokens: Int): ByteArray {
            val out = ByteArrayOutputStream()
            fun u32(v: Long) = out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array())
            fun u64(v: Long) = out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array())
            fun str(s: String) { val b = s.toByteArray(); u64(b.size.toLong()); out.write(b) }
            val keys = 5 + (if (splitCount != null) 2 else 0)
            out.write("GGUF".toByteArray()); u32(3); u64(733); u64(keys.toLong())
            str("general.architecture"); u32(8); str("qwen4")
            str("general.file_type"); u32(4); u32(24)
            str("tokenizer.ggml.tokens"); u32(9); u32(8); u64(tokens.toLong()); repeat(tokens) { str("tok$it") }
            str("tokenizer.ggml.scores"); u32(9); u32(6); u64(tokens.toLong()); repeat(tokens) { u32(0) }
            str("general.flag"); u32(7); out.write(1)
            if (splitCount != null) {
                str("split.no"); u32(2); out.write(byteArrayOf(0, 0))
                str("split.count"); u32(2); out.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(splitCount.toShort()).array())
            }
            out.write(ByteArray(64)) // where the tensor list would start
            return out.toByteArray()
        }
    }
}
