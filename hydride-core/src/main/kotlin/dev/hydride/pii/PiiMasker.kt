package dev.hydride.pii

/** A detected span of personal data in a piece of text. */
public data class PiiMatch(val type: String, val range: IntRange)

public fun interface PiiDetector {
    public fun detect(text: String): List<PiiMatch>
}

/** Regex-backed detector with an optional validator to reject false positives (e.g. Luhn for cards). */
public class RegexPiiDetector(
    private val type: String,
    private val regex: Regex,
    private val validator: (String) -> Boolean = { true },
) : PiiDetector {
    override fun detect(text: String): List<PiiMatch> =
        regex.findAll(text)
            .filter { validator(it.value) }
            .map { PiiMatch(type, it.range) }
            .toList()
}

/**
 * Replaces personal data with stable placeholders such as `<EMAIL_1>` before text leaves the
 * device, and records the originals in a [PiiVault] so the cloud reply can be restored.
 *
 * The same value always maps to the same placeholder within one vault, so a model that is asked
 * to "email <EMAIL_1>" twice sees one consistent entity.
 */
public class PiiMasker(public val detectors: List<PiiDetector> = PiiDetectors.DEFAULT) {

    public fun mask(text: String, vault: PiiVault): String {
        val matches = detectors.flatMap { it.detect(text) }
            // Earliest first; on ties prefer the longest span so "card inside a URL" style overlaps
            // resolve to the more specific match.
            .sortedWith(compareBy<PiiMatch> { it.range.first }.thenByDescending { it.range.last })
        if (matches.isEmpty()) return text

        val out = StringBuilder(text.length)
        var cursor = 0
        for (match in matches) {
            if (match.range.first < cursor) continue // overlaps a span we already replaced
            out.append(text, cursor, match.range.first)
            out.append(vault.placeholderFor(match.type, text.substring(match.range)))
            cursor = match.range.last + 1
        }
        out.append(text, cursor, text.length)
        return out.toString()
    }
}

/** Placeholder ↔ original value mapping for one request. Not thread-safe; create one per request. */
public class PiiVault {
    private val byOriginal = LinkedHashMap<String, String>()
    private val byPlaceholder = LinkedHashMap<String, String>()
    private val counters = HashMap<String, Int>()

    public val size: Int get() = byPlaceholder.size
    public val placeholders: Set<String> get() = byPlaceholder.keys

    internal fun placeholderFor(type: String, original: String): String =
        byOriginal.getOrPut(original) {
            val n = (counters[type] ?: 0) + 1
            counters[type] = n
            "<${type}_$n>".also { byPlaceholder[it] = original }
        }

    /**
     * Puts the original values back. [escape] is applied to each original first, which lets
     * callers restore safely inside a JSON document (see [jsonStringEscape]).
     */
    public fun restore(text: String, escape: (String) -> String = { it }): String {
        if (byPlaceholder.isEmpty()) return text
        var result = text
        // Longest first so <EMAIL_10> isn't clobbered by <EMAIL_1>.
        for ((placeholder, original) in byPlaceholder.entries.sortedByDescending { it.key.length }) {
            result = result.replace(placeholder, escape(original))
        }
        return result
    }

    public companion object {
        /** Escapes a value for insertion between the quotes of a JSON string literal. */
        public fun jsonStringEscape(value: String): String = buildString {
            for (c in value) when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }
}
