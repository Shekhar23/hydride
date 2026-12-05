package dev.hydride.structured

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class StructuredTest {

    @Serializable
    enum class Priority { LOW, HIGH }

    @Serializable
    data class Task(
        @LlmDescription("Short imperative title")
        val title: String,
        val priority: Priority,
        val estimateHours: Double?,
        val tags: List<String>,
    )

    @Serializable
    data class Node(val name: String, val children: List<Node>)

    @Serializable
    data class WithMap(val values: Map<String, Int>)

    @Test
    fun generatesStrictSchema() {
        val schema = JsonSchemaGenerator.generate(serializer<Task>().descriptor)
        val expected = Json.parseToJsonElement(
            """
            {
              "type": "object",
              "properties": {
                "title": {"type": "string", "description": "Short imperative title"},
                "priority": {"type": "string", "enum": ["LOW", "HIGH"]},
                "estimateHours": {"anyOf": [{"type": "number"}, {"type": "null"}]},
                "tags": {"type": "array", "items": {"type": "string"}}
              },
              "required": ["title", "priority", "estimateHours", "tags"],
              "additionalProperties": false
            }
            """,
        ) as JsonObject
        assertEquals(expected, schema)
    }

    @Test
    fun rejectsSchemasStrictModeCannotExpress() {
        assertFailsWith<IllegalArgumentException> { JsonSchemaGenerator.generate(serializer<Node>().descriptor) }
        assertFailsWith<IllegalArgumentException> { JsonSchemaGenerator.generate(serializer<WithMap>().descriptor) }
    }

    @Test
    fun extractsJsonFromChattyOutput() {
        val reply = "Sure! Here you go:\n```json\n{\"a\": \"brace } in string\", \"b\": [1, {\"c\": 2}]}\n```\nAnything else?"
        assertEquals("{\"a\": \"brace } in string\", \"b\": [1, {\"c\": 2}]}", JsonExtractor.extract(reply))
    }

    @Test
    fun extractReturnsNullWhenNoCompleteJson() {
        assertNull(JsonExtractor.extract("no json here"))
        assertNull(JsonExtractor.extract("{\"truncated\": "))
    }
}
