package dev.aaa1115910.bv.network.api

import android.content.Context
import dev.aaa1115910.bv.BVApp
import dev.aaa1115910.bv.util.Prefs
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Keeps the list of SponsorBlock API servers. The upstream list is cached in
 * memory and on disk; a user supplied list always takes precedence.
 */
object SponsorBlockServerRepository {
    private const val CACHE_TTL_MILLIS = 24L * 60 * 60 * 1000
    private const val RETRY_INTERVAL_MILLIS = 60L * 60 * 1000
    private const val CACHE_FILE_NAME = "sponsorblock_servers.json"
    private const val CONNECT_TIMEOUT_MILLIS = 8_000
    private const val READ_TIMEOUT_MILLIS = 8_000
    private const val SERVER_LIST_URL =
        "https://raw.githubusercontent.com/BilibiliSponsorBlock/server_list/main/data/servers.json"
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android) BiliBiliVideo/SponsorBlock"

    private val logger = KotlinLogging.logger {}
    private val refreshMutex = Mutex()
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val cachedServers = AtomicReference<List<String>?>(null)
    private val cachedLastModified = AtomicReference<Long?>(null)

    @Volatile
    private var fileLoaded = false

    @Volatile
    private var lastRefreshAttempt = 0L

    /**
     * Returns the servers to query: the custom list when configured, otherwise the
     * cached upstream list, otherwise the bundled defaults. Never touches the network.
     */
    fun currentServers(context: Context = BVApp.context): List<String> {
        val custom = SponsorBlockServerCatalog.parseCustomServers(
            runCatching { Prefs.sponsorBlockCustomServers }.getOrDefault("")
        )
        if (custom.isNotEmpty()) return custom

        ensureFileCacheLoaded(context)
        return cachedServers.get() ?: SponsorBlockServerCatalog.BUNDLED_SERVERS
    }

    /**
     * Refreshes the server list in the background when the cached copy is stale.
     */
    fun refreshAsync(context: Context = BVApp.context) {
        refreshScope.launch {
            refreshIfStale(context)
        }
    }

    /**
     * Refreshes the server list when the cached copy is older than the TTL.
     */
    suspend fun refreshIfStale(context: Context = BVApp.context) {
        withContext(Dispatchers.IO) {
            ensureFileCacheLoaded(context)
            if (isStale()) {
                refreshMutex.withLock {
                    ensureFileCacheLoaded(context)
                    val now = System.currentTimeMillis()
                    // After a failed download, isStale() stays true. Throttle retries so every
                    // playback does not immediately try GitHub again while offline/blocked.
                    if (isStale() && now - lastRefreshAttempt >= RETRY_INTERVAL_MILLIS) {
                        lastRefreshAttempt = now
                        downloadAndStore(context)
                    }
                }
            }
        }
    }

    /**
     * Downloads the upstream server list, validates it and writes it to the cache file.
     * Failures are swallowed; the previous cache (or the bundled list) stays in use.
     */
    suspend fun refresh(context: Context = BVApp.context): Boolean = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            downloadAndStore(context)
        }
    }

    private fun downloadAndStore(context: Context): Boolean {
        val raw = runCatching { downloadServerList() }
            .onFailure { logger.warn { "Failed to download SponsorBlock server list: ${it.message}" } }
            .getOrNull()
            ?: return false

        val servers = SponsorBlockServerCatalog.parseServers(raw)
        if (servers.isEmpty()) {
            logger.warn { "Downloaded SponsorBlock server list is empty or invalid" }
            return false
        }

        runCatching { writeCacheFile(context, raw) }
            .onFailure { logger.warn { "Failed to write SponsorBlock server list cache: ${it.message}" } }

        cachedServers.set(servers)
        cachedLastModified.set(System.currentTimeMillis())
        return true
    }

    private fun ensureFileCacheLoaded(context: Context) {
        if (fileLoaded) return
        synchronized(this) {
            if (fileLoaded) return
            val file = cacheFile(context)
            val lastModified = file.lastModified()
            if (file.isFile && lastModified > 0L) {
                val servers = runCatching {
                    SponsorBlockServerCatalog.parseServers(file.readText())
                }.getOrNull()
                if (!servers.isNullOrEmpty()) {
                    cachedServers.compareAndSet(null, servers)
                    cachedLastModified.compareAndSet(null, lastModified)
                }
            }
            fileLoaded = true
        }
    }

    private fun isStale(): Boolean {
        val lastModified = cachedLastModified.get() ?: return true
        return System.currentTimeMillis() - lastModified > CACHE_TTL_MILLIS
    }

    @Throws(IOException::class)
    private fun downloadServerList(): String {
        val connection = (URL(SERVER_LIST_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MILLIS
            readTimeout = READ_TIMEOUT_MILLIS
            requestMethod = "GET"
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("SponsorBlock server list returned HTTP $code")
            }
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun writeCacheFile(context: Context, raw: String) {
        val file = cacheFile(context)
        val directory = file.parentFile
        if (directory != null && !directory.exists()) directory.mkdirs()
        file.writeText(raw)
    }

    private fun cacheFile(context: Context): File =
        File(context.filesDir, CACHE_FILE_NAME)
}
