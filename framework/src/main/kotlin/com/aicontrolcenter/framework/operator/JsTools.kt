package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.operator.DocResult
import com.aicontrolcenter.core.operator.PreviewText
import com.aicontrolcenter.core.operator.RelativePath
import com.aicontrolcenter.core.operator.Workspace
import com.aicontrolcenter.core.tools.ActionAssessment
import com.aicontrolcenter.core.tools.ToolContext
import com.aicontrolcenter.core.tools.ToolOutcome
import com.aicontrolcenter.framework.operator.OperatorText.q
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** scripts.run_js, run by [engine]: the Rhino sandbox in this process unless the app hands another engine in. */
internal class ScriptsRunJs(private val d: OperatorToolDependencies, private val engine: JsEngine) : OperatorTool(
    "scripts.run_js", "Run JavaScript",
    "Runs JavaScript in a sealed sandbox: no phone, network or Java, and not Node.js (no require, import, fs or process). " +
        "Pass \"code\", or \"file\" to run a workspace .js file. Returns the last expression's value as JSON and console.log " +
        "output; \"input\" (or \"args\") is the global `input`. \"workspace\": \"read\" allows workspace.read(path) and " +
        "workspace.list(path); \"write\" also workspace.write(path, text) (at most 20 files; it replaces only files this objective " +
        "wrote). Built in: test(name, fn), assert(ok, message), assertEqual(actual, expected); the answer counts passed and failed. " +
        "Time is limited. A result is cut after ${grouped(d.limits.js.maxResultChars)} characters: write more with workspace.write " +
        "(up to ${grouped(d.limits.js.maxStringChars)} characters). Array methods refuse over ${grouped(d.limits.js.maxArrayLength)} elements.",
    objectSchema {
        stringProp("code", "The JavaScript source (ES2015+).")
        stringProp("file", "Instead of code: a workspace .js file to run, e.g. \"primes.js\".")
        putJsonObject("input") { put("description", "Any JSON value, read as `input`.") }
        putJsonObject("args") {
            put("type", "array")
            put("description", "Instead of input: a list, read as `input`.")
        }
        stringProp("workspace", "Workspace access for the script. Default \"none\".", listOf("none", "read", "write"))
        intProp("timeout_ms", "Time limit. Default 5000.", 100, 10_000)
    },
) {
    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val args = Args(arguments)
        val inline = args.text("code", d.limits.js.maxCodeChars, required = false)
        val file = if (args.has("file")) args.entryPath("file") else null
        // Both (bench p11, run 7: the model re-typed a saved script as "code" next to its "file"): an existing file runs as
        // saved, and the answer says when "code" differed; with no such file the call is refused as before.
        val both = inline != null && file != null
        if (both && load(file!!) !is Loaded.Code) throw ToolCallRejected("Pass \"code\" or \"file\", not both.")
        if (inline == null && file == null) throw ToolCallRejected("\"code\" is required (or \"file\", a workspace .js file).")
        if (!both && inline != null && inline.isBlank()) throw ToolCallRejected("\"code\" is empty.")
        if (args.has("input") && args.has("args")) throw ToolCallRejected("Pass \"input\" or \"args\", not both.")
        val argsList = args.element("args")
        if (argsList != null && argsList !is JsonArray) throw ToolCallRejected("\"args\" must be an array.")
        val input = (args.element("input") ?: argsList)?.toString()
        if (input != null && input.length > d.limits.js.maxInputChars) throw ToolCallRejected("\"input\" is longer than ${d.limits.js.maxInputChars} characters.")
        val access = (args.string("workspace") ?: "none").trim().lowercase()
        if (access !in setOf("none", "read", "write")) throw ToolCallRejected("\"workspace\" must be none, read or write.")
        val timeout = args.long("timeout_ms", d.limits.js.timeoutMs, 100L..10_000L)
        val accessText = when (access) {
            "read" -> "it may read workspace files"
            "write" -> "it may read workspace files, create up to 20 new ones, and replace files this objective wrote (kept in the trash)"
            else -> "no access to files"
        }
        val code = if (file == null) inline!! else when (val loaded = load(file)) {
            is Loaded.Code -> loaded.text
            is Loaded.Problem -> return assessment("Run the JavaScript file ${q(file.value)} in the sealed sandbox", failing(loaded.message))
        }
        val ignored = both && inline!!.trim() != code.trim()
        val lines = code.count { it == '\n' } + 1
        val scope = TaskFiles.scopeOf(context)
        return assessment(
            (if (file != null) "Run the JavaScript file ${q(file.value)} (${OperatorText.count(lines, "line")})" else "Run a JavaScript program (${OperatorText.count(lines, "line")})") +
                " in the sealed sandbox; $accessText",
            prepared(check = { file?.let { f -> (load(f) as? Loaded.Code)?.text.let { if (it == code) null else "the file ${q(f.value)} changed" } } }) {
                // The files this run wrote, for the task's record (bench p12, run 2: celsius.txt, written by the saved script,
                // was missing from the Done line and from the final answer's files).
                val written = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
                val host = if (access == "none") null else WorkspaceJsHost(
                    d.workspace, canWrite = access == "write", d.limits.js.maxStringChars,
                    mayReplace = { p -> d.taskFiles.owns(scope, p) },
                    wrote = { p -> d.taskFiles.wrote(scope, p); written += p.value },
                )
                val tests = JsTestHelpers.wanted(code)
                val outcome = engine.run(if (tests) JsTestHelpers.PRELUDE + code else code, input, host, timeout)
                val answer = answer(outcome, code, tests).let { if (ignored) it.copy(content = it.content + "\n" + CODE_NOT_RUN) else it }
                ScriptTools.withWritten(answer, synchronized(written) { written.toList() })
            },
            // JSON delimits itself, so the input is shown as it is rather than in quotes.
            listOfNotNull(
                file?.let { "File: ${q(it.value)} in the workspace" },
                "Code: ${q(code)}",
                input?.let { "Input (JSON): ${PreviewText.exact(it)}" },
                "Workspace access: $accessText",
                "Time limit: $timeout ms",
            ),
        )
    }

    private sealed interface Loaded {
        data class Code(val text: String) : Loaded

        data class Problem(val message: String) : Loaded
    }

    /** The text of the workspace file [file], within the code limit. */
    private suspend fun load(file: RelativePath): Loaded {
        val r = d.workspace.read(file, 0, d.limits.js.maxCodeChars.toLong() * 4)
        val content = when (r) {
            is DocResult.Ok -> r.value
            else -> return Loaded.Problem(OperatorText.problem(r, "Reading ${q(file.value)}") + WorkspaceHints.similarNames(d.workspace, file, r))
        }
        if (content.truncated) return Loaded.Problem("${q(file.value)} is too large to run (the limit is ${d.limits.js.maxCodeChars} characters).")
        val text = OperatorText.decodeText(content.bytes, cutAtEnd = false) ?: return Loaded.Problem("${q(file.value)} is not a text file.")
        if (text.length > d.limits.js.maxCodeChars) return Loaded.Problem("${q(file.value)} is longer than ${d.limits.js.maxCodeChars} characters.")
        if (text.isBlank()) return Loaded.Problem("${q(file.value)} is empty.")
        return Loaded.Code(text)
    }

    internal companion object {
        /** Said after a run given both "file" and a different "code": about 25 tokens, only then. */
        const val CODE_NOT_RUN = "(\"code\" was not run: the saved file ran. To run changed code, save it to the file first, or pass only \"code\".)"

        /** At most this much of the failing line is shown. */
        const val SOURCE_CHARS = 100

        /** 100000 as "100,000". */
        fun grouped(n: Int): String = String.format(java.util.Locale.ROOT, "%,d", n)
    }

    private fun answer(outcome: JsOutcome, code: String, tests: Boolean): ToolOutcome {
        val report = if (tests) JsTestHelpers.report(outcome.log) else null
        val shownLog = if (report != null) outcome.log.filterNot { JsTestHelpers.isResult(it) } else outcome.log
        val console = if (shownLog.isEmpty()) "" else "\n--- console ---\n" + shownLog.joinToString("\n") + if (outcome.logTruncated) "\n[console output cut]" else ""
        // Phase 6: where the script ran, when the engine has something to say about it (the in-process fallback).
        val log = console + (outcome.note?.let { "\n($it)" } ?: "")
        val testLine = report?.let { "\n" + it.line } ?: ""
        val failedTests = report != null && report.failed > 0
        return when (outcome) {
            is JsOutcome.Finished -> {
                val text = when {
                    outcome.resultTruncated && outcome.resultJson == null -> "The result was too long to return; return less, or write it to the workspace."
                    outcome.resultTruncated -> "Result (cut at ${outcome.resultJson!!.length} characters): ${outcome.resultJson}"
                    else -> "Result: ${outcome.resultJson ?: "undefined"}"
                } + testLine + log
                // Failed tests are a failed run: the app's checks and the loop guard read it as one.
                ToolOutcome(!failedTests, text, buildJsonObject { put("exitCode", if (failedTests) 1 else 0); report?.let { put("testsPassed", it.passed); put("testsFailed", it.failed) } })
            }
            is JsOutcome.ScriptError -> {
                // The failing line's own text: the model sees where, and the no-progress guard tells one assert from another.
                val source = outcome.line?.let { code.lines().getOrNull(it - 1)?.trim()?.take(SOURCE_CHARS) }?.takeIf { it.isNotEmpty() }
                ToolOutcome.failure(
                    "The script failed${outcome.line?.let { " at line $it" } ?: ""}${source?.let { " (`$it`)" } ?: ""}: ${outcome.message}" +
                        JsHints.forError(outcome.message, code) + testLine + log,
                )
            }
            is JsOutcome.Stopped -> ToolOutcome.failure("The script was stopped: ${outcome.reason}$testLine$log")
        }
    }
}

/**
 * The small test helpers of `scripts.run_js`: `test(name, fn)`, `assert(ok, message)` and `assertEqual(actual, expected)`.
 * They are plain script code put in front of a script that calls them (and does not define them itself), on the same
 * line as the script's first line so that error line numbers stay the script's own. A test reports through console.log
 * with a marker, which works whichever engine runs the script; the tool then counts the lines.
 */
internal object JsTestHelpers {
    private const val PASS = "[test] PASS "
    private const val FAIL = "[test] FAIL "

    const val PRELUDE: String =
        "function test(name, fn) { try { fn(); console.log('$PASS' + name); } catch (e) { console.log('$FAIL' + name + ': ' + " +
            "((e && e.message) || e)); } } " +
            "function assert(ok, message) { if (!ok) throw new Error(message || 'assertion failed'); } " +
            "function assertEqual(actual, expected, message) { var a = JSON.stringify(actual), b = JSON.stringify(expected); " +
            "if (a !== b) throw new Error((message ? message + ': ' : '') + 'expected ' + b + ', got ' + a); } "

    private val CALLS = Regex("""\b(test|assert|assertEqual)\s*\(""")
    private val OWN = Regex("""\b(function|let|const|var|class)\s+(test|assert|assertEqual)\b""")

    /** True when [code] calls a helper and defines none of them itself. */
    fun wanted(code: String): Boolean = CALLS.containsMatchIn(code) && !OWN.containsMatchIn(code)

    /** A line a test helper printed: the count says it instead. */
    fun isResult(line: String): Boolean = line.startsWith(PASS) || line.startsWith(FAIL)

    data class Report(val passed: Int, val failed: Int, val line: String)

    /** The tests' count from the console [log], or null when no test ran. */
    fun report(log: List<String>): Report? {
        val passed = log.count { it.startsWith(PASS) }
        val failures = log.filter { it.startsWith(FAIL) }.map { it.removePrefix(FAIL) }
        if (passed == 0 && failures.isEmpty()) return null
        val line = if (failures.isEmpty()) "Tests: $passed passed, 0 failed."
        else "Tests: $passed passed, ${failures.size} failed: " + failures.take(5).joinToString("; ") + if (failures.size > 5) "; ..." else "."
        return Report(passed, failures.size, line)
    }
}

/** Hints for the mistakes small models make in `scripts.run_js` (task bench 6 December 2026: Node's require('fs')). */
internal object JsHints {
    private val NODE_NAMES = Regex("""\b(require|process|module|exports|__dirname|Buffer|fs)\b""")

    /** Node's own names in code: a syntax error elsewhere would hide that they fail next (bench p11, run 7). */
    private val NODE_CODE = Regex("""(?m)\brequire\s*\(|\bprocess\.|\bfs\.|^\s*(import|export)\s""")

    /** `for (const x of ...)` / `for (const k in ...)`: this engine's parser says only "syntax error" (bench p11, run 7). */
    private val CONST_FOR_HEAD = Regex("""\bfor\s*\(\s*const\b[^;)]*?\s(of|in)\s""")

    /** Said once for every `for (const ...)` head: the run-7 Coder fixed one, then hit the next. */
    const val CONST_FOR = " This engine does not allow const in a for (... of/in ...) head: use let in every such loop."

    const val NODE = " This is not Node.js: there is no require, import, fs or process. Read and write files with " +
        "workspace.read(path) and workspace.write(path, text) (pass \"workspace\": \"write\"), and print with console.log."

    /** Added to a failed run's message only: nothing on a run that worked. */
    fun forError(message: String, code: String): String {
        val notDefined = Regex("\"?(\\w+)\"? is not defined").find(message)?.groupValues?.get(1)
        // The script used the workspace without asking for it (bench p9, run 2).
        if (notDefined == "workspace") return " Pass \"workspace\": \"read\" (or \"write\" to save files) to use workspace.read and workspace.write."
        val syntax = message.contains("syntax", ignoreCase = true)
        val loop = if (syntax && CONST_FOR_HEAD.containsMatchIn(code)) CONST_FOR else ""
        val node = (notDefined != null && NODE_NAMES.matches(notDefined)) || (syntax && NODE_CODE.containsMatchIn(code))
        return loop + if (node) NODE else ""
    }
}

/**
 * The workspace for scripts: reads, lists, creates new files, and replaces a file only when [mayReplace] says this
 * objective wrote it ([TaskFiles]); [wrote] hears of every file written. Runs on the script thread, which may block.
 */
internal class WorkspaceJsHost(
    private val workspace: Workspace,
    override val canWrite: Boolean,
    private val maxChars: Int,
    private val mayReplace: (RelativePath) -> Boolean = { false },
    private val wrote: (RelativePath) -> Unit = {},
) : JsHost {
    private fun path(raw: String): RelativePath = when (val check = RelativePath.parse(raw)) {
        is RelativePath.Check.Valid -> check.path
        is RelativePath.Check.Invalid -> throw JsHostError(check.reason)
    }

    override fun read(path: String): String = runBlocking {
        val p = path(path)
        when (val r = workspace.read(p, 0, maxChars.toLong() * 4)) {
            is DocResult.Ok -> {
                if (r.value.truncated) throw JsHostError("${q(path)} is too large for a script.")
                OperatorText.decodeText(r.value.bytes, cutAtEnd = false) ?: throw JsHostError("${q(path)} is not text.")
            }
            else -> throw JsHostError(OperatorText.problem(r, "Reading ${q(path)}"))
        }
    }

    override fun list(path: String): List<Triple<String, Boolean, Long?>> = runBlocking {
        when (val r = workspace.list(path(path))) {
            is DocResult.Ok -> r.value.map { Triple(it.path.value, it.isFolder, it.sizeBytes) }
            else -> throw JsHostError(OperatorText.problem(r, "Listing ${q(path)}"))
        }
    }

    override fun write(path: String, text: String): String = runBlocking {
        if (!canWrite) throw JsHostError("This script may only read the workspace.")
        val p = path(path)
        if (p.isRoot) throw JsHostError("A file needs a name.")
        val bytes = text.toByteArray(Charsets.UTF_8)
        when (val r = workspace.write(p, bytes, overwrite = false)) {
            is DocResult.Ok -> p.value.also { wrote(p) }
            is DocResult.AlreadyExists -> {
                if (!mayReplace(p)) throw JsHostError("${q(path)} already exists; a script replaces only files this objective wrote. Use another name.")
                // A file this objective's own work wrote (an earlier run of this script, say): replaced, the old one kept in the trash.
                when (val again = workspace.write(p, bytes, overwrite = true)) {
                    is DocResult.Ok -> p.value.also { wrote(p) }
                    else -> throw JsHostError(OperatorText.problem(again, "Writing ${q(path)}"))
                }
            }
            else -> throw JsHostError(OperatorText.problem(r, "Writing ${q(path)}"))
        }
    }
}
