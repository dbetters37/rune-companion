package com.aicontrolcenter.framework.operator

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `scripts.run_js` for the Coder (WP-C): running a workspace file with arguments, the built-in test helpers, replacing
 * the files the objective wrote, and the hint for Node-only code. Real threads: the sandbox measures wall-clock time.
 */
class JsFileAndTestsTest {
    private val f = OperatorFixture()

    @Test
    fun `a workspace file runs with its arguments as input`() = runBlocking {
        f.put("tools/sum.js", "var total = 0;\nfor (var i = 0; i < input.length; i++) total += input[i];\nconsole.log('sum', total);\ntotal")
        val (assessment, outcome) = f.run("scripts.run_js", "file" to "tools/sum.js", "args" to listOf(1, 2, 3))
        assertTrue("Run the JavaScript file \"tools/sum.js\" (4 lines)" in assessment.summary, assessment.summary)
        assertTrue("File: \"tools/sum.js\"" in assessment.preview, assessment.preview)
        assertEquals("Result: 6\n--- console ---\nsum 6", outcome.content)
        assertEquals(0, outcome.data!!.jsonObject["exitCode"]!!.jsonPrimitive.int)

        val missing = f.fails("scripts.run_js", "file" to "tools/summ.js")
        assertTrue("Similar names in \"tools\": \"sum.js\"" in missing.content, "similar names are offered: ${missing.content}")
        // Both, with a file that exists: the file runs (bench p11, BenchP11FixesTest); with none, refused as before.
        assertTrue("not both" in f.rejected("scripts.run_js", "code" to "1", "file" to "tools/none.js"))
        assertTrue("\"code\" is required" in f.rejected("scripts.run_js"))
        assertTrue("array" in f.rejected("scripts.run_js", "file" to "tools/sum.js", "args" to "1 2"))
    }

    @Test
    fun `a file that changed after the check is not run`() = runBlocking {
        f.put("a.js", "1 + 1")
        val arguments = OperatorFixture.json("file" to "a.js")
        val assessment = f.tool("scripts.run_js").assess(arguments, f.context)
        f.put("a.js", "2 + 2")
        val outcome = f.tool("scripts.run_js").execute(arguments, f.context, assessment)
        assertFalse(outcome.ok, outcome.content)
    }

    @Test
    fun `test helpers are counted, failures fail the run, and line numbers stay the script's own`() = runBlocking {
        val code = "function square(x) { return x * x; }\n" +
            "test('squares', function () { assertEqual(square(3), 9); });\n" +
            "test('negative', function () { assertEqual(square(-2), 4); });\n" +
            "console.log('done');\n" +
            "square(5)"
        val passed = f.ok("scripts.run_js", "code" to code)
        assertEquals("Result: 25\nTests: 2 passed, 0 failed.\n--- console ---\ndone", passed.content)
        assertEquals(2, passed.data!!.jsonObject["testsPassed"]!!.jsonPrimitive.int)

        val failing = f.fails("scripts.run_js", "code" to code.replace("assertEqual(square(-2), 4)", "assertEqual(square(-2), -4)"))
        assertTrue("Tests: 1 passed, 1 failed: negative: expected -4, got 4." in failing.content, failing.content)
        assertEquals(1, failing.data!!.jsonObject["exitCode"]!!.jsonPrimitive.int)
        assertTrue(f.fails("scripts.run_js", "code" to "test('x', function () { assert(false, 'nope'); })").content.contains("x: nope"))

        val error = f.fails("scripts.run_js", "code" to "test('a', function () {});\n\nnull.x")
        assertTrue("at line 3" in error.content, "the helpers do not shift line numbers: ${error.content}")
        // A script with helpers of its own keeps them.
        val own = f.ok("scripts.run_js", "code" to "function test(n, fn) { return 'mine'; }\ntest('a', null)")
        assertEquals("Result: \"mine\"", own.content)
    }

    @Test
    fun `node-only code gets a hint`() = runBlocking {
        val require = f.fails("scripts.run_js", "code" to "const fs = require('fs');\nfs.readFileSync('a.txt')")
        assertTrue("This is not Node.js" in require.content && "workspace.read(path)" in require.content, require.content)
        // Bench p9, run 2: the workspace used without asking for it.
        val noAccess = f.fails("scripts.run_js", "code" to "workspace.read('a.txt')")
        assertTrue("Pass \"workspace\": \"read\"" in noAccess.content, noAccess.content)
        val plain = f.fails("scripts.run_js", "code" to "undefinedThing()")
        assertFalse("Node.js" in plain.content, plain.content)
    }

    @Test
    fun `a script replaces what this objective wrote, by any tool, and never the owner's files`() = runBlocking {
        f.put("owner.txt", "the owner's")
        f.ok("workspace.write", "path" to "report.txt", "content" to "draft")
        f.ok("scripts.run_js", "code" to "workspace.write('report.txt', 'final')", "workspace" to "write")
        assertEquals("final", f.file("report.txt").readText())
        val refused = f.fails("scripts.run_js", "code" to "workspace.write('owner.txt', 'x')", "workspace" to "write")
        assertTrue("only files this objective wrote" in refused.content, refused.content)
        assertEquals("the owner's", f.file("owner.txt").readText())
        // Another objective's files are not this one's.
        val other = f.context.copy(taskId = com.aicontrolcenter.core.TaskId("tsk_other"))
        val outcome = f.tool("scripts.run_js").let { tool ->
            val arguments = OperatorFixture.json("code" to "workspace.write('report.txt', 'other')", "workspace" to "write")
            tool.execute(arguments, other, tool.assess(arguments, other))
        }
        assertFalse(outcome.ok, outcome.content)
        assertEquals("final", f.file("report.txt").readText())
    }
}
