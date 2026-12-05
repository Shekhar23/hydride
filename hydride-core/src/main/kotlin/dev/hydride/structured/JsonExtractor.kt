package dev.hydride.structured

/**
 * Pulls the first complete JSON object or array out of model output. Small on-device models
 * often wrap JSON in prose or ``` fences even when told not to; this tolerates both.
 */
public object JsonExtractor {

    public fun extract(text: String): String? {
        val start = text.indexOfFirst { it == '{' || it == '[' }
        if (start < 0) return null

        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{', '[' -> depth++
                '}', ']' -> if (--depth == 0) return text.substring(start, i + 1)
            }
        }
        return null
    }
}

/** Instruction appended to the prompt for providers without native schema enforcement. */
internal fun schemaInstruction(schema: String): String =
    "\n\nRespond with a single JSON value that conforms to this JSON Schema. " +
        "Output only the JSON: no prose, no markdown fences.\n" + schema
