package com.aicontrolcenter.core.operator

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Long command output keeps its start and its end: a traceback's real error is on its last line. */
class HeadTailTest {
    private val traceback = buildString {
        appendLine("Exit code 1 after 41 ms.")
        appendLine("--- output ---")
        repeat(400) { appendLine("processing row $it of the input file") }
        appendLine("--- errors ---")
        appendLine("Traceback (most recent call last):")
        appendLine("  File \"main.py\", line 12, in <module>")
        appendLine("    total += int(row[2])")
        append("ValueError: invalid literal for int() with base 10: '1O50'")
    }

    @Test
    fun `text that fits is returned as it is`() {
        assertEquals("short", HeadTail.cut("short", 100))
        assertEquals("", HeadTail.cut("", 0))
    }

    @Test
    fun `a long traceback keeps its first line and its last line, the real error, within the size`() {
        val cut = HeadTail.cut(traceback, 1_000)
        assertTrue(cut.length <= 1_000, "${cut.length}")
        assertTrue(cut.startsWith("Exit code 1 after 41 ms."), cut)
        assertTrue(cut.endsWith("ValueError: invalid literal for int() with base 10: '1O50'"), cut)
        assertTrue("characters cut from the middle" in cut, cut)
        // About a third from the start, the rest from the end.
        val head = cut.substringBefore("\n[...")
        assertTrue(head.length in 150..330, "head ${head.length}")
    }

    @Test
    fun `cuts fall on line breaks when one is close, so both pieces are whole lines`() {
        val cut = HeadTail.cut(traceback, 800)
        val after = cut.substringAfter("...]\n")
        assertTrue(after.startsWith("processing row") || after.startsWith("--- errors") || after.startsWith("Traceback") || after.startsWith("  File"), after.take(40))
        assertTrue(cut.substringBefore("\n[...").lines().last().let { it.startsWith("processing row") || it.startsWith("--- output") }, cut.take(300))
    }

    @Test
    fun `with less room than the marker needs only the end is kept`() {
        val cut = HeadTail.cut(traceback, 30)
        assertEquals(30, cut.length)
        assertTrue(traceback.endsWith(cut))
    }

    @Test
    fun `a surrogate pair is never split`() {
        val text = "😀".repeat(500)
        val cut = HeadTail.cut(text, 300)
        val pieces = cut.split(Regex("\n\\[\\.\\.\\. .*? \\.\\.\\.]\n"))
        for (piece in pieces) {
            assertTrue(piece.isEmpty() || (!piece.first().isLowSurrogate() && !piece.last().isHighSurrogate()), "split pair")
        }
    }
}
