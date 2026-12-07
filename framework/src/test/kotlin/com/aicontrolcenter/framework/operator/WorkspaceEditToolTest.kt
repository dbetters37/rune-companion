package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.tools.RiskLevel
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `workspace.edit` (WP-C): several exact find/replace edits, applied together or not at all. */
class WorkspaceEditToolTest {
    private val f = OperatorFixture()

    private fun edit(find: String, replace: String) = mapOf("find" to find, "replace" to replace)

    @Test
    fun `several edits apply together and the answer says where`() = runBlocking {
        f.put("primes.py", "def is_prime(n):\n    for d in range(2, n):\n        if n % d == 0:\n            return False\n    return True\n\nprint(is_prime(7))\n")
        val (assessment, outcome) = f.run(
            "workspace.edit", "path" to "primes.py",
            "edits" to listOf(edit("range(2, n)", "range(2, int(n ** 0.5) + 1)"), edit("print(is_prime(7))", "print([n for n in range(2, 20) if is_prime(n)])")),
        )
        assertRisk(RiskLevel.MODIFYING, assessment)
        assertTrue("Edit 1: find" in assessment.preview && "Edit 2: find" in assessment.preview, assessment.preview)
        assertTrue(outcome.ok, outcome.content)
        assertTrue("2 changes (at lines 2, 7)" in outcome.content, outcome.content)
        assertTrue("it now has 7 lines" in outcome.content, outcome.content)
        val text = f.file("primes.py").readText()
        assertTrue("range(2, int(n ** 0.5) + 1)" in text && "if is_prime(n)])" in text, text)
    }

    @Test
    fun `a find that is missing changes nothing and names the edit and the nearest line`() = runBlocking {
        val original = "a = 1\n\ttotal = a + 2\nprint(total)\n"
        f.put("calc.py", original)
        val spaces = f.fails(
            "workspace.edit", "path" to "calc.py",
            "edits" to listOf(edit("a = 1", "a = 5"), edit("    total = a + 2", "    total = a + 3"), edit("print(total)", "print(total * 2)")),
        )
        assertEquals(original, f.file("calc.py").readText(), "all or nothing")
        assertTrue(spaces.content.startsWith("Edit 2 of 3: its \"find\" text is not in"), spaces.content)
        assertTrue("Line 2 matches if spaces are ignored" in spaces.content, spaces.content)

        val typo = f.fails("workspace.edit", "path" to "calc.py", "edits" to listOf(edit("prnt(total)", "print(total)")))
        assertTrue(typo.content.startsWith("The edit: its \"find\" text is not in"), typo.content)
        assertTrue("The closest line is 3: \"print(total)\"" in typo.content, typo.content)
        assertEquals(original, f.file("calc.py").readText())
    }

    @Test
    fun `a find that occurs more than once is refused with its lines`() = runBlocking {
        f.put("loop.js", "let x = 0;\nx += 1;\nx += 1;\nconsole.log(x);\n")
        val twice = f.fails("workspace.edit", "path" to "loop.js", "edits" to listOf(edit("x += 1;", "x += 2;")))
        assertTrue("occurs 2 times" in twice.content && "(lines 2, 3)" in twice.content, twice.content)
        assertTrue("include a nearby line" in twice.content, twice.content)
        // Each find is matched against the text as the edits before it left it.
        f.ok("workspace.edit", "path" to "loop.js", "edits" to listOf(edit("x += 1;\nx += 1;", "x += 1;\nx += 3;"), edit("x += 3;", "x += 4;")))
        assertEquals("let x = 0;\nx += 1;\nx += 4;\nconsole.log(x);\n", f.file("loop.js").readText())
    }

    @Test
    fun `a missing file, a file changed after the check and bad arguments are refused`() = runBlocking {
        f.put("src/main.py", "print(1)\n")
        val missing = f.fails("workspace.edit", "path" to "src/mian.py", "edits" to listOf(edit("1", "2")))
        assertTrue("There is no file" in missing.content && "\"main.py\"" in missing.content, missing.content)
        assertTrue("\"edits\"" in f.rejected("workspace.edit", "path" to "src/main.py", "edits" to emptyList<Any>()))
        assertTrue("empty" in f.rejected("workspace.edit", "path" to "src/main.py", "edits" to listOf(edit("", "x"))))
        assertTrue("at most" in f.rejected("workspace.edit", "path" to "src/main.py", "edits" to List(21) { edit("p", "q") }))

        val arguments = OperatorFixture.json("path" to "src/main.py", "edits" to listOf(edit("print(1)", "print(2)")))
        val assessment = f.tool("workspace.edit").assess(arguments, f.context)
        f.put("src/main.py", "print(1)\nprint(3)\n")
        val outcome = f.tool("workspace.edit").execute(arguments, f.context, assessment)
        assertTrue(!outcome.ok, outcome.content)
        assertEquals("print(1)\nprint(3)\n", f.file("src/main.py").readText(), "a file that changed after the check is left alone")
    }

    @Test
    fun `the apply step keeps every edit's line and leaves no partial result`() {
        val r = WorkspaceEdit.apply("one\ntwo\nthree\n", listOf(WorkspaceEdit.Edit("two", "2"), WorkspaceEdit.Edit("four", "4")), "f.txt")
        assertTrue(r is WorkspaceEdit.Applied.Problem && r.message.startsWith("Edit 2 of 2"), r.toString())
        val done = WorkspaceEdit.apply("one\ntwo\nthree\n", listOf(WorkspaceEdit.Edit("three", "3"), WorkspaceEdit.Edit("one", "1")), "f.txt")
        assertEquals(WorkspaceEdit.Applied.Done("1\ntwo\n3\n", listOf(3, 1)), done)
    }
}
