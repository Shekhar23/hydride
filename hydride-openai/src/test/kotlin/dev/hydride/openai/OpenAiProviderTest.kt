package dev.hydride.openai

import dev.hydride.GenerationRequest
import dev.hydride.ProviderException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OpenAiProviderTest {

    private lateinit var server: MockWebServer

    @BeforeTest
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    private fun provider() = OpenAiProvider(apiKey = "test-key", model = "test-model", baseUrl = server.url("/v1").toString())

    @Test
    fun sendsStrictSchemaAndParsesReply() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"model":"test-model-2026","choices":[{"message":{"role":"assistant","content":"{\"ok\":true}","refusal":null}}]}""",
            ),
        )
        val schema = Json.parseToJsonElement("""{"type":"object","properties":{},"required":[],"additionalProperties":false}""").jsonObject

        val response = provider().generate(GenerationRequest("q", systemInstruction = "sys", responseSchema = schema))

        assertEquals("""{"ok":true}""", response.text)
        assertEquals("test-model-2026", response.model)

        val recorded = server.takeRequest()
        assertEquals("/v1/chat/completions", recorded.requestUrl!!.encodedPath)
        assertEquals("Bearer test-key", recorded.getHeader("Authorization"))
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        val messages = body["messages"]!!.jsonArray
        assertEquals(listOf("system", "user"), messages.map { it.jsonObject["role"]!!.jsonPrimitive.content })
        val format = body["response_format"]!!.jsonObject
        assertEquals("json_schema", format["type"]!!.jsonPrimitive.content)
        assertEquals("true", format["json_schema"]!!.jsonObject["strict"]!!.jsonPrimitive.content)
        assertEquals(schema, format["json_schema"]!!.jsonObject["schema"])
    }

    @Test
    fun httpErrorBecomesProviderException() = runTest {
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"slow down"}}"""))

        val error = assertFailsWith<ProviderException> { provider().generate(GenerationRequest("q")) }
        assertEquals(true, error.message!!.contains("429"))
    }

    @Test
    fun refusalBecomesProviderException() = runTest {
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":null,"refusal":"no"}}]}"""))

        assertFailsWith<ProviderException> { provider().generate(GenerationRequest("q")) }
    }
}
