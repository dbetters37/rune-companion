package com.aicontrolcenter.core.operator

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What may leave the phone as search words (5 December 2026). */
class SearchWordsTest {
    @Test
    fun `email addresses, web addresses and long numbers are taken out`() {
        assertEquals("Eiffel Tower height", SearchWords.clean("Eiffel Tower height ann.lee@example.com"))
        assertEquals("opening hours Louvre", SearchWords.clean("opening hours https://www.louvre.fr/visit?id=7 Louvre"))
        assertEquals("call about invoice", SearchWords.clean("call +33 6 12 34 56 78 about invoice 4111-1111-1111-1111"))
        assertEquals("population of Paris 2024", SearchWords.clean("population of Paris 2024"), "a year is kept")
        assertEquals("Napoléon's birth year", SearchWords.clean("Napoléon's birth year {} <>"))
        assertEquals("", SearchWords.clean("ann@example.com 0612345678"))
        assertEquals("", SearchWords.clean("  ...  "))
    }

    @Test
    fun `long words are cut at a word boundary`() {
        val cleaned = SearchWords.clean("word ".repeat(60))
        assertTrue(cleaned.length <= SearchWords.MAX_CHARS && cleaned.endsWith("word"), cleaned)
    }
}
