package com.aicontrolcenter.brain.host

import com.aicontrolcenter.core.localbrain.BrainEndpoint
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How the host reads what an engine answers to "Test this model". */
class EngineRepliesTest {
    @Test
    fun anAnswerWithToolCallsAndTheEnginesOwnTimingsIsRead() {
        val body = """
            {"choices":[{"finish_reason":"tool_calls","index":0,"message":{"role":"assistant","content":null,
              "tool_calls":[{"type":"function","id":"a","function":{"name":"clock_now","arguments":"{}"}},
                            {"type":"function","function":{"name":"odd","arguments":{"x":1}}},
                            {"type":"function","function":{"arguments":"{}"}}]}}],
             "timings":{"prompt_n":61,"prompt_ms":149.15,"predicted_n":30,"predicted_ms":16.35,"cache_n":0}}
        """.trimIndent()
        val reply = EngineHttpClient.parseReply(200, body)
        assertEquals(200, reply.status)
        assertEquals("", reply.text)
        assertEquals(listOf("clock_now" to "{}", "odd" to """{"x":1}"""), reply.toolCalls)
        assertEquals(61, reply.promptTokens)
        assertEquals(149.15, reply.promptMillis)
        assertEquals(30, reply.writtenTokens)
        assertEquals(16.35, reply.writtenMillis)
        assertEquals("tool_calls", reply.finishReason)
        assertNull(reply.error)
    }

    @Test
    fun aTextAnswerWithoutTimingsLeavesTheNumbersOut() {
        val reply = EngineHttpClient.parseReply(200, """{"choices":[{"finish_reason":"stop","message":{"content":"A lighthouse."}}]}""")
        assertEquals("A lighthouse.", reply.text)
        assertEquals(emptyList(), reply.toolCalls)
        assertNull(reply.promptTokens)
        assertNull(reply.writtenMillis)
    }

    @Test
    fun anEnginesRefusalKeepsItsStatusAndShortMessage() {
        val refusal = EngineHttpClient.parseReply(400, """{"error":{"code":400,"message":"Cannot use tools with this template","type":"invalid_request_error"}}""")
        assertEquals(400, refusal.status)
        assertEquals("Cannot use tools with this template", refusal.error)
        assertEquals("", refusal.text)
        assertEquals("Unauthorized", EngineHttpClient.parseReply(401, """{"error":"Unauthorized"}""").error)
        val notJson = EngineHttpClient.parseReply(502, "x".repeat(1_000))
        assertEquals(300, notJson.error?.length)
        assertNull(EngineHttpClient.parseReply(500, "").error)
        // A broken success is a reply without an answer, not an exception.
        assertEquals("", EngineHttpClient.parseReply(200, "{\"choices\":5}").text)
    }

    @Test
    fun aFailedHealthCheckSaysWhetherTheEngineWasReachedOrTheAppRefusedTheRequest() {
        // OkHttp's words when the app's network rules forbid plain http (measured on the emulator before the device
        // tests' APK allowed it): final, no other channel helps.
        assertEquals(EngineHealth.REFUSED_HERE, EngineHttpClient.healthOf(java.net.UnknownServiceException("CLEARTEXT communication to 127.0.0.1 not permitted by network security policy")))
        assertEquals(EngineHealth.NO_REPLY, EngineHttpClient.healthOf(java.net.SocketTimeoutException("timeout")))
        assertEquals(EngineHealth.NO_REPLY, EngineHttpClient.healthOf(java.io.InterruptedIOException("timeout")))
        assertEquals(EngineHealth.UNREACHABLE, EngineHttpClient.healthOf(java.io.IOException("No such file or directory")))
        assertEquals(EngineHealth.UNREACHABLE, EngineHttpClient.healthOf(java.net.ConnectException("Connection refused")))
    }

    @Test
    fun theHealthPageIsBesideTheApiRoot() {
        assertEquals("http://127.0.0.1", EngineHttpClient.root(BrainEndpoint.UnixSocket("/x/brain0.sock")))
        assertEquals("http://127.0.0.1:4321", EngineHttpClient.root(BrainEndpoint.Loopback(4321, "k".repeat(43))))
    }

    @Test
    fun theTestsTwoRequestsAskNoThinkingAndCarryTheirFixedTextsOnly() {
        val spec = com.aicontrolcenter.testkit.LocalBrainSamples.worker.toSpec()
        val question = BrainProbeRunner.questionBody(spec)
        val tool = BrainProbeRunner.toolBody(spec)
        listOf(question, tool).forEach { body ->
            assertTrue("\"enable_thinking\":false" in body, body)
            assertTrue("\"stream\":false" in body, body)
            assertTrue("\"cache_prompt\":false" in body, body)
        }
        assertTrue("lighthouse" in question)
        assertTrue("\"tools\"" in tool && BrainProbeRunner.TOOL_NAME in tool)
        assertTrue(BrainProbeRunner.passage(16_384).length > BrainProbeRunner.passage(2_048).length, "a bigger window reads more")
    }
}
