package dev.hydride.anthropic

import dev.hydride.GenerationRequest
import dev.hydride.ProviderAvailability
import dev.hydride.ProviderException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ClaudeProviderTest {

    private lateinit var server: MockWebServer

    @BeforeTest
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    private fun provider(effort: ClaudeEffort? = null) =
        ClaudeProvider(apiKey = "test-key", effort = effort, baseUrl = server.url("/").toString().trimEnd('/'))

    private fun message(text: String, stopReason: String = "end_turn") = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody(
            """
            {"id":"msg_1","type":"message","role":"assistant","model":"claude-opus-5-5",
             "content":[{"type":"text","text":${JsonPrimitive(text)}}],
             "stop_reason":"$stopReason","stop_sequence":null,
             "usage":{"input_tokens":10,"output_tokens":5}}
            """.trimIndent(),
        )

    @Test
    fun sendsSchemaEffortAndRefusalFallback() = runTest {
        server.enqueue(message("""{"ok":true}"""))
        val schema = Json.parseToJsonElement(
            """{"type":"object","properties":{"ok":{"type":"boolean"}},"required":["ok"],"additionalProperties":false}""",
        ).jsonObject

        val response = provider(effort = ClaudeEffort.LOW).generate(
            GenerationRequest(prompt = "Is it ok?", systemInstruction = "Be terse.", responseSchema = schema),
        )

        assertEquals("""{"ok":true}""", response.text)
        assertEquals("claude-opus-5-5", response.model)

        val recorded = server.takeRequest()
        assertEquals("/v1/messages", recorded.requestUrl!!.encodedPath)
        // anthropic-java 3.x sends the configured key as a bearer credential.
        assertEquals("Bearer test-key", recorded.getHeader("Authorization"))
        assertTrue(recorded.getHeader("anthropic-beta")!!.contains("server-side-fallback-2026-07-01"))

        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals("claude-opus-5-5", body["model"]!!.jsonPrimitive.content)
        assertEquals("Be terse.", body["system"]!!.jsonPrimitive.content)
        assertEquals("default", body["fallbacks"]!!.jsonPrimitive.content)
        val outputConfig = body["output_config"]!!.jsonObject
        assertEquals("low", outputConfig["effort"]!!.jsonPrimitive.content)
        assertEquals(schema, outputConfig["format"]!!.jsonObject["schema"])
        assertEquals("json_schema", outputConfig["format"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun refusalBecomesProviderException() = runTest {
        server.enqueue(message("I can't help with that.", stopReason = "refusal"))

        assertFailsWith<ProviderException> { provider().generate(GenerationRequest("…")) }
    }

    @Test
    fun blankKeyIsUnavailable() = runTest {
        assertIs<ProviderAvailability.Unavailable>(ClaudeProvider(apiKey = "").availability())
    }
}

