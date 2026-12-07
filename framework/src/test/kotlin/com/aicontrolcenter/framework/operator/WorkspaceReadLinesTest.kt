package com.aicontrolcenter.framework.operator

import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `workspace.read` with `from_line`/`to_line` (WP-C): numbered lines for code, and similar names for a file that is not there. */
class WorkspaceReadLinesTest {
    private val f = OperatorFixture()

    @Test
    fun `a range of lines comes back numbered, with the file's length`() = runBlocking {
        f.put("app.py", (1..30).joinToString("\n") { "line $it" } + "\n")
        val some = f.ok("workspace.read", "path" to "app.py", "from_line" to 3, "to_line" to 5)
        assertEquals("\"app.py\" (30 lines), lines 3-5:\n3| line 3\n4| line 4\n5| line 5", some.content)
        val tail = f.ok("workspace.read", "path" to "app.py", "from_line" to 29)
        assertTrue(tail.content.endsWith("29| line 29\n30| line 30"), tail.content)
        val past = f.fails("workspace.read", "path" to "app.py", "from_line" to 31)
        assertTrue("has only 30 lines" in past.content, past.content)
        assertTrue("before" in f.rejected("workspace.read", "path" to "app.py", "from_line" to 5, "to_line" to 4))
    }

    @Test
    fun `Windows line ends are numbered like any other, and a plain read is unchanged`() = runBlocking {
        f.put("a.txt", "x\r\ny\r\n")
        assertEquals("\"a.txt\" (2 lines), lines 1-2:\n1| x\n2| y", f.ok("workspace.read", "path" to "a.txt", "from_line" to 1).content)
        val plain = f.ok("workspace.read", "path" to "a.txt")
        assertTrue("1|" !in plain.content, plain.content)
    }

    @Test
    fun `a long range is cut at the read size and says where to go on`() = runBlocking {
        val small = OperatorFixture(limits = OperatorLimits(readBytes = 200))
        small.put("big.txt", (1..100).joinToString("\n") { "some longer line number $it" })
        val cut = small.ok("workspace.read", "path" to "big.txt", "from_line" to 1)
        assertTrue(cut.content.contains("[More: read again with from_line "), cut.content)
        val next = Regex("from_line (\\d+)").find(cut.content)!!.groupValues[1].toInt()
        assertTrue(next in 2..99, cut.content)
        assertTrue(small.ok("workspace.read", "path" to "big.txt", "from_line" to next).content.contains("$next| some longer line number $next"))
    }

    @Test
    fun `a file that is not there is answered with similar names`() = runBlocking {
        f.put("src/primes.py", "print(2)\n")
        val wrong = f.fails("workspace.read", "path" to "src/prime.py")
        assertTrue("Similar names in \"src\": \"primes.py\"" in wrong.content, wrong.content)
        val wrongLines = f.fails("workspace.read", "path" to "src/prime.py", "from_line" to 1)
        assertTrue("\"primes.py\"" in wrongLines.content, wrongLines.content)
    }
}
