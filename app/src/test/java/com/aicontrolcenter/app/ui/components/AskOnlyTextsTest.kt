package com.aicontrolcenter.app.ui.components

import com.aicontrolcenter.app.ui.routines.SCREENS_CONFIRM
import com.aicontrolcenter.app.ui.routines.SCREENS_WARNING
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The owner's rule of 27 November 2026, applied on 5 December: agents ask only before a message to someone, buying or
 * paying, and dangerous settings. No text may still say that agents ask for permissions, that a tool needs the owner's
 * permission, or that every action hard to undo asks.
 */
class AskOnlyTextsTest {
    @Test
    fun `turning Phone operator on and the routine screen warnings name only the three cases`() {
        for (text in listOf(OperatorOffTexts.TURNED_ON, SCREENS_WARNING, SCREENS_CONFIRM)) {
            assertTrue("message" in text && "buy" in text && "dangerous setting" in text, text)
            assertTrue("permission" !in text && "hard to undo" !in text, text)
        }
        assertTrue("without asking" in OperatorOffTexts.TURNED_ON, OperatorOffTexts.TURNED_ON)
    }

    @Test
    fun `no screen or agent text says that agents still ask for permissions`() {
        val stale = listOf(
            "still ask your permission", "still needs its permission", "asks you and waits", "is still asked for", "still needs your permission",
            "Each app still needs", "can only ask you to do that", "cannot operate the Settings app", "changing it needs your permission",
            "needs their workspace permission", "hard to undo still asks", "When an agent needs a permission", "asking you for a permission",
            "Its actions still ask you as set",
        )
        val roots = listOf(File("src/main/java"), File("../framework/src/main/kotlin"), File("../core/src/main/kotlin"))
        assertTrue(roots.all { it.isDirectory }, roots.joinToString { it.absolutePath })
        val found = roots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { file ->
                file.readLines().mapIndexedNotNull { index, line ->
                    stale.firstOrNull { line.contains(it, ignoreCase = true) }?.let { "${file.name}:${index + 1}: ${line.trim()}" }
                }
            }.toList()
        }
        assertEquals(emptyList(), found)
    }
}
