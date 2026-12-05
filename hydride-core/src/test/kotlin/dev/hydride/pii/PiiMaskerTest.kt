package dev.hydride.pii

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PiiMaskerTest {

    private val masker = PiiMasker()

    @Test
    fun masksCommonPiiAndRestoresIt() {
        val vault = PiiVault()
        val original = "Email jane.doe@example.com or call +1 (415) 555-0132 about card 4111 1111 1111 1111."

        val masked = masker.mask(original, vault)

        assertEquals("Email <EMAIL_1> or call <PHONE_1> about card <CARD_1>.", masked)
        assertEquals(3, vault.size)
        assertEquals(original, vault.restore(masked))
    }

    @Test
    fun sameValueGetsSamePlaceholder() {
        val vault = PiiVault()
        val masked = masker.mask("a@b.io wrote to c@d.io, then a@b.io replied", vault)
        assertEquals("<EMAIL_1> wrote to <EMAIL_2>, then <EMAIL_1> replied", masked)
    }

    @Test
    fun rejectsNumbersThatFailChecksums() {
        val vault = PiiVault()
        // Fails Luhn, and is too long to be a phone number.
        val text = "Order 4111 1111 1111 1112 shipped"
        assertEquals(text, masker.mask(text, vault))
    }

    @Test
    fun leavesOrdinaryNumbersAlone() {
        val text = "In 2024 we sold 1,500 units at 3.5% margin across 12 stores."
        assertEquals(text, masker.mask(text, PiiVault()))
    }

    @Test
    fun indiaDetectorsUseChecksums() {
        val masker = PiiMasker(PiiDetectors.DEFAULT_WITH_INDIA)
        val vault = PiiVault()
        val masked = masker.mask("Aadhaar 2345 6789 0124, PAN ABCPE1234F", vault)
        assertEquals("Aadhaar <AADHAAR_1>, PAN <PAN_1>", masked)

        assertTrue(PiiDetectors.verhoeffValid("234567890124"))
        assertFalse(PiiDetectors.verhoeffValid("234567890123"))
    }

    @Test
    fun detectsValidIbanOnly() {
        assertTrue(PiiDetectors.ibanValid("GB82WEST12345698765432"))
        assertFalse(PiiDetectors.ibanValid("GB82WEST12345698765433"))
        assertEquals("Pay <IBAN_1>", masker.mask("Pay GB82 WEST 1234 5698 7654 32", PiiVault()))
    }

    @Test
    fun masksSecrets() {
        val masked = masker.mask("key=sk-ant-api03-abcdefghijklmnopqrstuvwxyz", PiiVault())
        assertEquals("key=<SECRET_1>", masked)
    }

    @Test
    fun restoreIntoJsonEscapesValues() {
        val nameMasker = PiiMasker(listOf(RegexPiiDetector("NAME", Regex("""Dan "The Man" Smith"""))))
        val vault = PiiVault()
        nameMasker.mask("""Write to Dan "The Man" Smith""", vault)

        val restored = vault.restore("""{"name":"<NAME_1>"}""", PiiVault::jsonStringEscape)

        assertEquals("""{"name":"Dan \"The Man\" Smith"}""", restored)
        assertEquals("""Dan "The Man" Smith""", Json.parseToJsonElement(restored).jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun restoresDoubleDigitPlaceholdersCorrectly() {
        val vault = PiiVault()
        val emails = (1..11).joinToString(" ") { "u$it@x.io" }
        val masked = masker.mask(emails, vault)
        assertEquals(emails, vault.restore(masked))
    }
}
