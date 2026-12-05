package dev.hydride.cache

import dev.hydride.ExecutionLocation
import dev.hydride.GenerationRequest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.security.MessageDigest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

@Serializable
public data class CachedResponse(
    val text: String,
    val providerId: String,
    val location: ExecutionLocation,
    val model: String? = null,
    val createdAtEpochMs: Long,
)

/**
 * Stores successful responses keyed by the request that produced them. Entries hold the
 * *unmasked* reply, so persistent implementations must live in app-private storage.
 */
public interface ResponseCache {
    public suspend fun get(key: String): CachedResponse?
    public suspend fun put(key: String, value: CachedResponse)
    public suspend fun clear()
}

public object CacheKeys {
    /**
     * SHA-256 over every field that changes the answer. Computed from the *original* prompt,
     * never the masked one: masking is deterministic per request, but two prompts that differ
     * only in PII must not share an entry.
     */
    public fun of(request: GenerationRequest): String {
        val canonical = Json.encodeToString(
            JsonObject.serializer(),
            JsonObject(
                buildMap {
                    put("p", JsonPrimitive(request.prompt))
                    request.systemInstruction?.let { put("s", JsonPrimitive(it)) }
                    request.maxOutputTokens?.let { put("m", JsonPrimitive(it)) }
                    request.temperature?.let { put("t", JsonPrimitive(it)) }
                    request.responseSchema?.let { put("j", it) }
                },
            ),
        )
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/** Process-wide LRU cache with a time-to-live. */
public class InMemoryResponseCache(
    private val maxEntries: Int = 128,
    private val ttl: Duration = 1.hours,
    private val clock: () -> Long = System::currentTimeMillis,
) : ResponseCache {
    private val entries = object : LinkedHashMap<String, CachedResponse>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedResponse>?): Boolean =
            size > maxEntries
    }

    override suspend fun get(key: String): CachedResponse? = synchronized(entries) {
        val hit = entries[key] ?: return null
        if (clock() - hit.createdAtEpochMs > ttl.inWholeMilliseconds) {
            entries.remove(key)
            null
        } else {
            hit
        }
    }

    override suspend fun put(key: String, value: CachedResponse) {
        synchronized(entries) { entries[key] = value }
    }

    override suspend fun clear() {
        synchronized(entries) { entries.clear() }
    }
}

/**
 * Survives process death. Pass an app-private directory such as `File(context.cacheDir, "hydride")`
 * so the OS can reclaim it under storage pressure. Writes are atomic (temp file + rename).
 */
public class FileResponseCache(
    private val directory: File,
    private val ttl: Duration = 24.hours,
    private val clock: () -> Long = System::currentTimeMillis,
) : ResponseCache {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    override suspend fun get(key: String): CachedResponse? = synchronized(lock) {
        val file = fileFor(key)
        if (!file.exists()) return null
        val entry = runCatching { json.decodeFromString(CachedResponse.serializer(), file.readText()) }.getOrNull()
        if (entry == null || clock() - entry.createdAtEpochMs > ttl.inWholeMilliseconds) {
            file.delete()
            null
        } else {
            entry
        }
    }

    override suspend fun put(key: String, value: CachedResponse) {
        synchronized(lock) {
            directory.mkdirs()
            val tmp = File(directory, "$key.tmp")
            tmp.writeText(json.encodeToString(CachedResponse.serializer(), value))
            if (!tmp.renameTo(fileFor(key))) tmp.delete()
        }
    }

    override suspend fun clear() {
        synchronized(lock) { directory.listFiles()?.forEach { it.delete() } }
    }

    private fun fileFor(key: String) = File(directory, "$key.json")
}
