package com.aicontrolcenter.device.brain

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * Reads the header of a GGUF model file far enough to learn whether the file is one part of a model split in several
 * (`split.count` above 1). Such a part keeps its count whatever the file is called, so a renamed first part is still
 * found. The header's key-value section is read and skipped key by key (a tokenizer list can take tens of megabytes);
 * nothing of the model's weights is read.
 */
internal object GgufHeader {
    const val SPLIT_COUNT_KEY: String = "split.count"

    /** More header than this is not read: the answer is then "not known". */
    const val LIMIT_BYTES: Long = 512L * 1024 * 1024

    /**
     * The value of `split.count` in the header of the GGUF file in [input], or null when the file is not GGUF (version 2
     * or later), the key is not there, or the header cannot be read within [limitBytes]. Does not close [input].
     */
    fun splitCount(input: InputStream, limitBytes: Long = LIMIT_BYTES): Long? = try {
        Reader(BufferedInputStream(input, 64 * 1024), limitBytes).splitCount()
    } catch (_: IOException) {
        null
    }

    private class Reader(private val input: InputStream, private val limit: Long) {
        private var position = 0L
        private val scratch = ByteArray(64 * 1024)

        fun splitCount(): Long? {
            val magic = bytes(4)
            if (String(magic, Charsets.US_ASCII) != "GGUF") return null
            val version = u32()
            if (version < 2 || version > 1000) return null
            u64() // the number of tensors
            val keys = u64()
            if (keys < 0 || keys > 1_000_000) return null
            repeat(keys.toInt()) {
                val keyLength = u64()
                val key = if (keyLength in 0..256) String(bytes(keyLength.toInt()), Charsets.UTF_8) else { skip(keyLength); null }
                val type = u32().toInt()
                if (key == SPLIT_COUNT_KEY) return integer(type)
                skipValue(type)
            }
            return null
        }

        /** An integer value of [type], or null for another type. */
        private fun integer(type: Int): Long? = when (type) {
            TYPE_U8 -> byte().toLong() and 0xff
            TYPE_I8 -> byte().toLong()
            TYPE_U16 -> little(2)
            TYPE_I16 -> little(2).toShort().toLong()
            TYPE_U32 -> little(4)
            TYPE_I32 -> little(4).toInt().toLong()
            TYPE_U64, TYPE_I64 -> little(8)
            else -> null
        }

        private fun skipValue(type: Int) {
            when (type) {
                TYPE_STRING -> skip(u64())
                TYPE_ARRAY -> {
                    val itemType = u32().toInt()
                    val count = u64()
                    if (count < 0) throw IOException("bad array")
                    if (itemType == TYPE_STRING || itemType == TYPE_ARRAY) {
                        var left = count
                        while (left > 0) {
                            skipValue(itemType)
                            left--
                        }
                    } else {
                        val size = fixedSize(itemType)
                        if (count > limit / size) throw IOException("too large")
                        skip(count * size)
                    }
                }
                else -> skip(fixedSize(type).toLong())
            }
        }

        private fun fixedSize(type: Int): Int = when (type) {
            TYPE_U8, TYPE_I8, TYPE_BOOL -> 1
            TYPE_U16, TYPE_I16 -> 2
            TYPE_U32, TYPE_I32, TYPE_F32 -> 4
            TYPE_U64, TYPE_I64, TYPE_F64 -> 8
            else -> throw IOException("unknown type $type")
        }

        private fun u32(): Long = little(4)

        private fun u64(): Long = little(8)

        private fun little(size: Int): Long {
            var value = 0L
            for (i in 0 until size) value = value or ((byte().toLong() and 0xff) shl (8 * i))
            return value
        }

        private fun byte(): Byte {
            room(1)
            val b = input.read()
            if (b < 0) throw EOFException()
            position++
            return b.toByte()
        }

        private fun bytes(count: Int): ByteArray {
            room(count.toLong())
            val out = ByteArray(count)
            var at = 0
            while (at < count) {
                val read = input.read(out, at, count - at)
                if (read < 0) throw EOFException()
                at += read
            }
            position += count
            return out
        }

        private fun skip(count: Long) {
            if (count < 0) throw IOException("bad length")
            room(count)
            var left = count
            while (left > 0) {
                val read = input.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
                if (read < 0) throw EOFException()
                left -= read
            }
            position += count
        }

        private fun room(count: Long) {
            if (count > limit - position) throw IOException("header larger than the limit")
        }
    }

    private const val TYPE_U8 = 0
    private const val TYPE_I8 = 1
    private const val TYPE_U16 = 2
    private const val TYPE_I16 = 3
    private const val TYPE_U32 = 4
    private const val TYPE_I32 = 5
    private const val TYPE_F32 = 6
    private const val TYPE_BOOL = 7
    private const val TYPE_STRING = 8
    private const val TYPE_ARRAY = 9
    private const val TYPE_U64 = 10
    private const val TYPE_I64 = 11
    private const val TYPE_F64 = 12
}
