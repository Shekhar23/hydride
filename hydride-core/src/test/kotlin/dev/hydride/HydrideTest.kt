package dev.hydride

import dev.hydride.cache.CachedResponse
import dev.hydride.cache.FileResponseCache
import dev.hydride.cache.InMemoryResponseCache
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private class FakeProvider(
    override val id: String,
    override val location: ExecutionLocation,
    override val supportsNativeStructuredOutput: Boolean = location == ExecutionLocation.CLOUD,
    var availability: ProviderAvailability = ProviderAvailability.Available,
    var reply: suspend (GenerationRequest) -> String = { "reply from $id" },
) : LlmProvider {
    val requests = mutableListOf<GenerationRequest>()

    override suspend fun availability() = availability

    override suspend fun generate(request: GenerationRequest): ProviderResponse {
        requests += request
        return ProviderResponse(reply(request), model = "$id-model")
    }
}

@Serializable
data class Contact(val name: String, val email: String, val phone: String?)

class HydrideTest {

    private val nano = FakeProvider("nano", ExecutionLocation.ON_DEVICE)
    private val cloud = FakeProvider("cloud", ExecutionLocation.CLOUD)

    private fun hydride(configure: Hydride.Builder.() -> Unit = {}) = Hydride {
        // Insertion order is cloud-first on purpose: the default policy must still try on-device first.
        provider(cloud)
        provider(nano)
        cache = null
        configure()
    }

    @Test
    fun prefersOnDevice() = runTest {
        val result = hydride().generate("hi")

        assertEquals("reply from nano", result.value)
        assertEquals(ExecutionLocation.ON_DEVICE, result.location)
        assertTrue(cloud.requests.isEmpty())
    }

    @Test
    fun fallsBackWhenOnDeviceUnavailable() = runTest {
        nano.availability = ProviderAvailability.Unavailable("not downloaded")

        val result = hydride().generate("hi")

        assertEquals("cloud", result.providerId)
        val skipped = result.attempts.first()
        assertEquals("nano", skipped.providerId)
        assertEquals(AttemptOutcome.Skipped("not downloaded"), skipped.outcome)
    }

    @Test
    fun fallsBackWhenOnDeviceThrows() = runTest {
        nano.reply = { throw ProviderException("boom") }

        val result = hydride().generate("hi")

        assertEquals("cloud", result.providerId)
        assertIs<AttemptOutcome.Failed>(result.attempts.first().outcome)
    }

    @Test
    fun fallsBackWhenOnDeviceTimesOut() = runTest {
        nano.reply = { delay(10.minutes); "too late" }

        val result = hydride { onDeviceTimeout = 5.seconds }.generate("hi")

        assertEquals("cloud", result.providerId)
    }

    @Test
    fun masksPiiForCloudAndRestoresReply() = runTest {
        nano.availability = ProviderAvailability.Unavailable("unsupported")
        cloud.reply = { request -> "Sure, I'll email ${Regex("<EMAIL_1>").find(request.prompt)!!.value} today." }

        val result = hydride().generate("Draft a note to jane@corp.com")

        val sent = cloud.requests.single()
        assertEquals("Draft a note to <EMAIL_1>", sent.prompt)
        assertTrue(sent.systemInstruction!!.contains("placeholders"))
        assertEquals("Sure, I'll email jane@corp.com today.", result.value)
        assertEquals(1, result.piiRedactions)
        assertEquals("Draft a note to <EMAIL_1>", result.attempts.last().sentPrompt)
    }

    @Test
    fun onDeviceSeesRawText() = runTest {
        hydride().generate("Draft a note to jane@corp.com")
        assertEquals("Draft a note to jane@corp.com", nano.requests.single().prompt)
    }

    @Test
    fun blockPolicyKeepsPiiOffTheNetwork() = runTest {
        nano.availability = ProviderAvailability.Unavailable("unsupported")

        val error = assertFailsWith<HydrideException> {
            hydride { piiPolicy = PiiPolicy.BLOCK }.generate("Call me on +91 98765 43210")
        }

        assertTrue(cloud.requests.isEmpty())
        assertIs<AttemptOutcome.Skipped>(error.attempts.last().outcome)
    }

    @Test
    fun onDeviceOnlyNeverCallsCloud() = runTest {
        nano.reply = { throw ProviderException("boom") }

        assertFailsWith<HydrideException> {
            hydride().generate("hi", RequestOptions(routing = RoutingPolicy.ON_DEVICE_ONLY))
        }
        assertTrue(cloud.requests.isEmpty())
    }

    @Test
    fun structuredOutputParsesFencedOnDeviceJson() = runTest {
        nano.reply = { "```json\n{\"name\":\"Jane\",\"email\":\"jane@corp.com\",\"phone\":null}\n```" }

        val result = hydride().generateStructured<Contact>("Extract the contact")

        assertEquals(Contact("Jane", "jane@corp.com", null), result.value)
        val sent = nano.requests.single()
        assertTrue(sent.prompt.contains("JSON Schema"), "on-device prompt should carry the schema")
        assertNull(sent.responseSchema)
    }

    @Test
    fun invalidOnDeviceJsonFallsBackToCloud() = runTest {
        nano.reply = { "The contact is Jane." }
        cloud.reply = { request ->
            assertNotNull(request.responseSchema, "cloud provider should get the native schema")
            assertFalse(request.prompt.contains("JSON Schema"))
            """{"name":"Jane","email":"<EMAIL_1>","phone":null}"""
        }

        val result = hydride().generateStructured<Contact>("Jane's email is jane@corp.com")

        assertEquals(Contact("Jane", "jane@corp.com", null), result.value)
        assertEquals("cloud", result.providerId)
        assertIs<StructuredOutputException>((result.attempts.first().outcome as AttemptOutcome.Failed).error)
    }

    @Test
    fun cachesSuccessfulResponses() = runTest {
        val hydride = hydride { cache = InMemoryResponseCache() }

        val first = hydride.generate("hi")
        val second = hydride.generate("hi")

        assertFalse(first.fromCache)
        assertTrue(second.fromCache)
        assertEquals(first.value, second.value)
        assertEquals(1, nano.requests.size)
    }

    @Test
    fun cacheRespectsRoutingPolicy() = runTest {
        nano.availability = ProviderAvailability.Unavailable("unsupported")
        val hydride = hydride { cache = InMemoryResponseCache() }
        hydride.generate("hi") // served by cloud and cached

        nano.availability = ProviderAvailability.Available
        val result = hydride.generate("hi", RequestOptions(routing = RoutingPolicy.ON_DEVICE_ONLY))

        assertFalse(result.fromCache)
        assertEquals("nano", result.providerId)
    }

    @Test
    fun reportsEveryAttemptWhenAllFail() = runTest {
        nano.availability = ProviderAvailability.Unavailable("unsupported")
        cloud.reply = { throw ProviderException("HTTP 503") }

        val error = assertFailsWith<HydrideException> { hydride().generate("hi") }

        assertEquals(listOf("nano", "cloud"), error.attempts.map { it.providerId })
        assertTrue(error.message!!.contains("HTTP 503"))
    }
}

class CacheTest {

    private fun entry(at: Long) = CachedResponse("text", "nano", ExecutionLocation.ON_DEVICE, null, at)

    @Test
    fun inMemoryExpiresAndEvicts() = runTest {
        var now = 0L
        val cache = InMemoryResponseCache(maxEntries = 2, ttl = 1.minutes, clock = { now })

        cache.put("a", entry(0))
        cache.put("b", entry(0))
        cache.get("a") // touch a so b is least recently used
        cache.put("c", entry(0))
        assertNull(cache.get("b"))
        assertNotNull(cache.get("a"))

        now = 2.minutes.inWholeMilliseconds
        assertNull(cache.get("a"))
    }

    @Test
    fun fileCacheRoundTripsAndExpires() = runTest {
        val dir = Files.createTempDirectory("hydride-cache").toFile()
        var now = 0L
        val cache = FileResponseCache(dir, ttl = 1.minutes, clock = { now })

        cache.put("k", entry(0))
        assertEquals(entry(0), FileResponseCache(dir, ttl = 1.minutes, clock = { now }).get("k"))

        now = 2.minutes.inWholeMilliseconds
        assertNull(cache.get("k"))
        dir.deleteRecursively()
    }
}
