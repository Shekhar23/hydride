package dev.hydride.structured

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialInfo
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Describes a property to the model. Becomes the JSON Schema `description`. */
@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY)
public annotation class LlmDescription(val value: String)

/**
 * Derives a JSON Schema from a kotlinx.serialization descriptor.
 *
 * The output is in the strict subset both Claude structured outputs and OpenAI `strict: true`
 * accept: every property is listed in `required`, objects set `additionalProperties: false`,
 * and nullable types become `anyOf [T, null]`. Maps, polymorphic and recursive types are
 * rejected up front because the strict subset can't express them.
 */
@OptIn(ExperimentalSerializationApi::class)
public object JsonSchemaGenerator {

    public fun generate(descriptor: SerialDescriptor): JsonObject = schemaFor(descriptor, emptySet())

    private fun schemaFor(descriptor: SerialDescriptor, visiting: Set<String>): JsonObject {
        val base = nonNullSchema(descriptor, visiting)
        return if (descriptor.isNullable) {
            buildJsonObject {
                putJsonArray("anyOf") {
                    add(base)
                    add(buildJsonObject { put("type", "null") })
                }
            }
        } else {
            base
        }
    }

    private fun nonNullSchema(descriptor: SerialDescriptor, visiting: Set<String>): JsonObject =
        when (val kind = descriptor.kind) {
            PrimitiveKind.STRING, PrimitiveKind.CHAR -> type("string")
            PrimitiveKind.BOOLEAN -> type("boolean")
            PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG -> type("integer")
            PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> type("number")
            SerialKind.ENUM -> buildJsonObject {
                put("type", "string")
                put("enum", JsonArray((0 until descriptor.elementsCount).map { JsonPrimitive(descriptor.getElementName(it)) }))
            }
            StructureKind.LIST -> buildJsonObject {
                put("type", "array")
                put("items", schemaFor(descriptor.getElementDescriptor(0), visiting))
            }
            StructureKind.CLASS, StructureKind.OBJECT -> objectSchema(descriptor, visiting)
            StructureKind.MAP, is PolymorphicKind, SerialKind.CONTEXTUAL ->
                throw IllegalArgumentException(
                    "${descriptor.serialName}: $kind can't be expressed as a strict JSON Schema; use a class or list instead",
                )
        }

    private fun objectSchema(descriptor: SerialDescriptor, visiting: Set<String>): JsonObject {
        val name = descriptor.serialName.removeSuffix("?")
        require(name !in visiting) { "$name is recursive; strict structured output requires a finite schema" }
        val nextVisiting = visiting + name
        return buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                for (i in 0 until descriptor.elementsCount) {
                    val element = schemaFor(descriptor.getElementDescriptor(i), nextVisiting)
                    val description = descriptor.getElementAnnotations(i).filterIsInstance<LlmDescription>().firstOrNull()
                    put(
                        descriptor.getElementName(i),
                        if (description == null) element else JsonObject(element + ("description" to JsonPrimitive(description.value))),
                    )
                }
            }
            put("required", buildJsonArray { for (i in 0 until descriptor.elementsCount) add(JsonPrimitive(descriptor.getElementName(i))) })
            put("additionalProperties", false)
        }
    }

    private fun type(name: String) = buildJsonObject { put("type", name) }
}
