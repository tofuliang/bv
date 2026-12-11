package dev.aaa1115910.bv.network.api

import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Pure Kotlin helpers for the SponsorBlock server list: parsing, URL normalization
 * and picking the first server that returns data.
 */
object SponsorBlockServerCatalog {
    /** Maximum number of server requests in flight at once. */
    const val MAX_CONCURRENT_SERVERS = 4

    private const val DEFAULT_SCHEME = "https://"
    private const val API_PATH_SUFFIX = "/api"
    private val SCHEME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
    private val CUSTOM_SERVER_SEPARATOR = Regex("[,\\s;]+")

    /**
     * Used when neither a custom server nor a cached server list is available.
     * These are host roots; the API path is appended by the HTTP client.
     */
    val BUNDLED_SERVERS: List<String> = listOf(
        "https://bsb.prts.cc",
        "https://bsb.mugendaimewtype.com",
        "https://bsb.nekoha149.dpdns.org",
        "https://bsb.9612306.xyz",
        "https://bsb.yqu.moe",
    )

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /**
     * Parses the raw servers.json payload from BilibiliSponsorBlock/server_list.
     * Primary servers come first, then mirrors; entries are normalized and deduplicated.
     */
    fun parseServers(rawJson: String): List<String> {
        if (rawJson.isBlank()) return emptyList()
        val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() as? JsonObject
            ?: return emptyList()
        val servers = root["servers"] as? JsonArray ?: return emptyList()

        val primaries = mutableListOf<String>()
        val mirrors = mutableListOf<String>()
        servers.forEach { element ->
            val server = element as? JsonObject ?: return@forEach
            val url = server.stringValue("url") ?: return@forEach
            val normalized = normalizeServerUrl(url) ?: return@forEach
            if (server.stringValue("role")?.equals("primary", ignoreCase = true) == true) {
                primaries += normalized
            } else {
                mirrors += normalized
            }
        }
        return (primaries + mirrors).distinct()
    }

    /**
     * Splits a user provided server string on commas, semicolons and whitespace,
     * then normalizes and deduplicates every entry.
     */
    fun parseCustomServers(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return raw.split(CUSTOM_SERVER_SEPARATOR)
            .asSequence()
            .mapNotNull { normalizeServerUrl(it) }
            .distinct()
            .toList()
    }

    /**
     * Normalizes a server URL to `https://host[:port][/path]`, stripping any
     * trailing `/api` and `/`. Returns null for non-https or host-less input.
     */
    fun normalizeServerUrl(raw: String): String? {
        var candidate = raw.trim()
        if (candidate.isEmpty()) return null
        if (!SCHEME_REGEX.containsMatchIn(candidate)) {
            candidate = DEFAULT_SCHEME + candidate
        }
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        val host = uri.host
        if (host.isNullOrEmpty()) return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null

        val path = stripApiAndTrailingSlashes(uri.path.orEmpty())
        return buildString {
            append("https://")
            append(host.lowercase())
            if (uri.port != -1) {
                append(':')
                append(uri.port)
            }
            append(path)
        }
    }

    /**
     * Walks every given server in order with at most [maxConcurrency] requests in flight,
     * returning the first non-empty successful result and cancelling the rest. When no
     * server has data (HTTP 404) an empty list is returned; when every server fails the
     * first error in server order is returned. [CancellationException] is always propagated.
     */
    suspend fun <T> selectFirstNonEmpty(
        servers: List<String>,
        maxConcurrency: Int = MAX_CONCURRENT_SERVERS,
        query: suspend (String) -> Result<List<T>>,
    ): Result<List<T>> {
        if (servers.isEmpty()) {
            return Result.failure(IllegalStateException("No SponsorBlock server available"))
        }

        return coroutineScope {
            val results = Channel<Pair<Int, Result<List<T>>>>(Channel.UNLIMITED)
            val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
            val winnerFound = AtomicBoolean(false)
            val jobs = servers.mapIndexed { index, server ->
                launch {
                    val result = try {
                        semaphore.withPermit {
                            // Check before starting and mark before releasing the permit: otherwise
                            // a released permit could admit one more request after data was found.
                            if (winnerFound.get()) return@launch
                            val result = query(server)
                            if (result.getOrNull()?.isNotEmpty() == true) {
                                winnerFound.set(true)
                            }
                            result
                        }
                    } catch (e: CancellationException) {
                        if (!currentCoroutineContext().isActive) throw e
                        Result.failure(e)
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                    results.trySend(index to result)
                }
            }

            val errors = arrayOfNulls<Throwable>(servers.size)
            var received = 0
            var sawEmptyResponse = false
            try {
                while (received < servers.size) {
                    val (index, result) = results.receive()
                    received++
                    val segments = result.getOrNull()
                    if (segments != null) {
                        if (segments.isNotEmpty()) {
                            winnerFound.set(true)
                            jobs.forEach { it.cancel() }
                            return@coroutineScope Result.success(segments)
                        }
                        sawEmptyResponse = true
                    } else {
                        val error = result.exceptionOrNull()
                        if (error is CancellationException && !currentCoroutineContext().isActive) {
                            throw error
                        }
                        errors[index] = error
                    }
                }
                // A 404 from any reachable server is authoritative "no segments" and must not
                // turn into a failure just because another server timed out or is offline.
                if (sawEmptyResponse) {
                    Result.success(emptyList<T>())
                } else {
                    val firstError = errors.firstOrNull { it != null }
                    if (firstError != null) {
                        Result.failure<List<T>>(firstError)
                    } else {
                        Result.success(emptyList<T>())
                    }
                }
            } finally {
                results.close()
            }
        }
    }

    private fun JsonObject.stringValue(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun stripApiAndTrailingSlashes(path: String): String {
        var result = path
        while (result.endsWith("/")) result = result.dropLast(1)
        if (result.endsWith(API_PATH_SUFFIX, ignoreCase = true)) {
            result = result.dropLast(API_PATH_SUFFIX.length)
        }
        while (result.endsWith("/")) result = result.dropLast(1)
        return result
    }
}
