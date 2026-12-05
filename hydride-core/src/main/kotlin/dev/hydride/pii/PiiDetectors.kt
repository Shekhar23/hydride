package dev.hydride.pii

/**
 * Built-in detectors. When two detectors match the same span, the one earlier in the list wins,
 * so put country-specific detectors (Aadhaar, PAN) before the generic [PHONE] detector.
 */
public object PiiDetectors {

    public val EMAIL: PiiDetector = RegexPiiDetector(
        "EMAIL",
        Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}"""),
    )

    public val CREDIT_CARD: PiiDetector = RegexPiiDetector(
        "CARD",
        Regex("""\b(?:\d[ -]?){12,18}\d\b"""),
    ) { candidate -> candidate.digits().let { it.length in 13..19 && luhnValid(it) } }

    /** US Social Security number in its dashed form; undashed 9-digit runs are too ambiguous. */
    public val US_SSN: PiiDetector = RegexPiiDetector(
        "SSN",
        Regex("""\b(?!000|666|9\d\d)\d{3}-(?!00)\d{2}-(?!0000)\d{4}\b"""),
    )

    /** International or national phone numbers with 10–15 digits, e.g. `+91 98765 43210`, `(415) 555-0132`. */
    public val PHONE: PiiDetector = RegexPiiDetector(
        "PHONE",
        // The boundary lookarounds stop the match from starting or ending inside a longer digit run,
        // e.g. matching the first 12 digits of a card number that failed its Luhn check.
        Regex("""(?<![\w+]|\d[\s.-])(?:\+\d{1,3}[\s.-]?)?(?:\(\d{2,4}\)[\s.-]?)?\d[\d\s.-]{6,14}\d(?![\w]|[\s.-]\d)"""),
    ) { candidate -> candidate.digits().length in 10..15 }

    public val IPV4: PiiDetector = RegexPiiDetector(
        "IP",
        Regex("""\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)\b"""),
    )

    /** Common credential formats: Anthropic/OpenAI `sk-…`, Google `AIza…`, GitHub tokens. */
    public val SECRET: PiiDetector = RegexPiiDetector(
        "SECRET",
        Regex("""\b(?:sk-[A-Za-z0-9_-]{20,}|AIza[0-9A-Za-z_-]{35}|gh[pousr]_[A-Za-z0-9]{36,})"""),
    )

    /** Indian Aadhaar number, checked with the Verhoeff checksum it carries. */
    public val INDIA_AADHAAR: PiiDetector = RegexPiiDetector(
        "AADHAAR",
        Regex("""\b[2-9]\d{3}[ -]?\d{4}[ -]?\d{4}\b"""),
    ) { candidate -> verhoeffValid(candidate.digits()) }

    /** Indian Permanent Account Number, e.g. `ABCPE1234F`. */
    public val INDIA_PAN: PiiDetector = RegexPiiDetector(
        "PAN",
        Regex("""\b[A-Z]{3}[PCHFATBLJG][A-Z]\d{4}[A-Z]\b"""),
    )

    /** IBAN, validated with the ISO 13616 mod-97 check. */
    public val IBAN: PiiDetector = RegexPiiDetector(
        "IBAN",
        Regex("""\b[A-Z]{2}\d{2}(?: ?[A-Z0-9]{4}){2,7}(?: ?[A-Z0-9]{1,3})?\b"""),
    ) { candidate -> ibanValid(candidate.replace(" ", "")) }

    public val DEFAULT: List<PiiDetector> = listOf(EMAIL, SECRET, CREDIT_CARD, IBAN, US_SSN, PHONE, IPV4)

    public val DEFAULT_WITH_INDIA: List<PiiDetector> =
        listOf(EMAIL, SECRET, CREDIT_CARD, IBAN, INDIA_AADHAAR, INDIA_PAN, US_SSN, PHONE, IPV4)

    private fun String.digits(): String = filter(Char::isDigit)

    internal fun luhnValid(digits: String): Boolean {
        var sum = 0
        for ((i, c) in digits.reversed().withIndex()) {
            var d = c - '0'
            if (i % 2 == 1) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
        }
        return sum % 10 == 0
    }

    private val VERHOEFF_D = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), intArrayOf(1, 2, 3, 4, 0, 6, 7, 8, 9, 5),
        intArrayOf(2, 3, 4, 0, 1, 7, 8, 9, 5, 6), intArrayOf(3, 4, 0, 1, 2, 8, 9, 5, 6, 7),
        intArrayOf(4, 0, 1, 2, 3, 9, 5, 6, 7, 8), intArrayOf(5, 9, 8, 7, 6, 0, 4, 3, 2, 1),
        intArrayOf(6, 5, 9, 8, 7, 1, 0, 4, 3, 2), intArrayOf(7, 6, 5, 9, 8, 2, 1, 0, 4, 3),
        intArrayOf(8, 7, 6, 5, 9, 3, 2, 1, 0, 4), intArrayOf(9, 8, 7, 6, 5, 4, 3, 2, 1, 0),
    )
    private val VERHOEFF_P = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), intArrayOf(1, 5, 7, 6, 2, 8, 3, 0, 9, 4),
        intArrayOf(5, 8, 0, 3, 7, 9, 6, 1, 4, 2), intArrayOf(8, 9, 1, 6, 0, 4, 3, 5, 2, 7),
        intArrayOf(9, 4, 5, 3, 1, 2, 6, 8, 7, 0), intArrayOf(4, 2, 8, 6, 5, 7, 3, 9, 0, 1),
        intArrayOf(2, 7, 9, 3, 8, 0, 6, 4, 1, 5), intArrayOf(7, 0, 4, 6, 9, 1, 3, 2, 5, 8),
    )

    internal fun verhoeffValid(digits: String): Boolean {
        var c = 0
        for ((i, ch) in digits.reversed().withIndex()) {
            c = VERHOEFF_D[c][VERHOEFF_P[i % 8][ch - '0']]
        }
        return c == 0
    }

    internal fun ibanValid(iban: String): Boolean {
        if (iban.length !in 15..34) return false
        val rearranged = iban.substring(4) + iban.substring(0, 4)
        var remainder = 0
        for (ch in rearranged) {
            val value = if (ch.isDigit()) ch - '0' else ch - 'A' + 10
            remainder = if (value >= 10) (remainder * 100 + value) % 97 else (remainder * 10 + value) % 97
        }
        return remainder == 1
    }
}
