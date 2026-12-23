package com.mobilethermo.engine

import android.content.Context
import com.mobilethermo.BuildConfig
import com.mobilethermo.physics.DeviceHardwareCatalog
import com.mobilethermo.physics.DeviceHardwareProfile
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches and locally caches the full smartphone hardware profile catalog from GitHub.
 *
 * Offline-first:
 * - Works out-of-the-box with [DeviceHardwareCatalog.builtInProfiles] when offline.
 * - Uses 24-hour TTL and HTTP ETag / If-None-Match conditional requests to avoid re-downloading
 *   on every launch.
 * - Zero telemetry or user data is ever uploaded.
 */
class PhoneCatalogRepository(private val context: Context) {

    companion object {
        const val GITHUB_CATALOG_URL =
            "https://raw.githubusercontent.com/NTCHuy/MobileThermo/main/hardware/phone_profiles.json"
        private const val CACHE_FILENAME = "phone_profiles_cache.json"
        private const val PREFS_NAME = "mobilethermo_catalog_meta"
        private const val KEY_ETAG = "etag"
        private const val KEY_LAST_SYNC_MS = "last_sync_ms"
        private const val SYNC_TTL_MS = 24L * 60L * 60L * 1000L
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 12_000
        private const val MAX_RESPONSE_BYTES = 5 * 1024 * 1024 // 5 MB safety cap
        private val ALLOWED_GITHUB_REDIRECT_HOSTS = setOf(
            "raw.githubusercontent.com",
            "objects.githubusercontent.com"
        )

        internal fun validateRedirectTarget(originalUrl: String, finalUrl: URL): String? {
            if (!finalUrl.protocol.equals("https", ignoreCase = true)) {
                return "Redirect downgraded from HTTPS"
            }
            if (originalUrl == GITHUB_CATALOG_URL) {
                val finalHost = finalUrl.host.lowercase(Locale.US)
                if (finalHost !in ALLOWED_GITHUB_REDIRECT_HOSTS) {
                    return "Untrusted redirect host: $finalHost"
                }
            }
            return null
        }
    }

    private val cacheFile: File
        get() = File(context.filesDir, CACHE_FILENAME)

    private val syncMutex = Mutex()

    private val metaPrefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun hasCachedRemoteCatalog(): Boolean {
        val f = cacheFile
        return f.exists() && f.isFile && f.length() > 64L
    }

    fun isCacheFresh(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!hasCachedRemoteCatalog()) return false
        val lastSync = metaPrefs.getLong(KEY_LAST_SYNC_MS, 0L)
        return lastSync > 0L && nowMs >= lastSync && (nowMs - lastSync) < SYNC_TTL_MS
    }

    suspend fun loadCachedCatalog(): List<DeviceHardwareProfile> = withContext(Dispatchers.IO) {
        val f = cacheFile
        if (!f.exists() || !f.isFile) {
            return@withContext DeviceHardwareCatalog.builtInProfiles
        }
        try {
            val json = f.readText(Charsets.UTF_8)
            val parsed = DeviceHardwareCatalog.parseCatalogJson(json)
            if (parsed.isNotEmpty()) {
                DeviceHardwareCatalog.mergeWithBuiltIn(parsed)
            } else {
                DeviceHardwareCatalog.builtInProfiles
            }
        } catch (_: Exception) {
            DeviceHardwareCatalog.builtInProfiles
        }
    }

    suspend fun syncFromGitHub(
        urlString: String = GITHUB_CATALOG_URL,
        force: Boolean = false
    ): Result<List<DeviceHardwareProfile>> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            if (!force && isCacheFresh()) {
                return@withLock Result.success(loadCachedCatalog())
            }

            var conn: HttpURLConnection? = null
            try {
                var currentUrl = URL(urlString)
                if (!currentUrl.protocol.equals("https", ignoreCase = true)) {
                    return@withLock Result.failure(IllegalArgumentException("HTTPS required"))
                }
                val savedEtag = if (hasCachedRemoteCatalog()) metaPrefs.getString(KEY_ETAG, null) else null
                var code = -1
                var hops = 0
                while (true) {
                    conn?.disconnect()
                    conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        instanceFollowRedirects = false
                        setRequestProperty("Accept", "application/json")
                        setRequestProperty("User-Agent", "MobileThermo-Android/${BuildConfig.VERSION_NAME}")
                        if (hops == 0 && !savedEtag.isNullOrBlank()) {
                            setRequestProperty("If-None-Match", savedEtag)
                        }
                    }
                    code = conn.responseCode
                    if (code in listOf(301, 302, 303, 307, 308)) {
                        val loc = conn.getHeaderField("Location")
                            ?: return@withLock Result.failure(IOException("Redirect missing Location header"))
                        val nextUrl = URL(currentUrl, loc)
                        val redirectError = validateRedirectTarget(urlString, nextUrl)
                        if (redirectError != null) {
                            return@withLock Result.failure(IOException(redirectError))
                        }
                        if (++hops > 5) {
                            return@withLock Result.failure(IOException("Too many redirects"))
                        }
                        currentUrl = nextUrl
                        continue
                    }
                    break
                }
                val finalErr = validateRedirectTarget(urlString, conn!!.url)
                if (finalErr != null) {
                    return@withLock Result.failure(IOException(finalErr))
                }
                if (code == HttpURLConnection.HTTP_NOT_MODIFIED && hasCachedRemoteCatalog()) {
                    val cachedText = runCatching { cacheFile.readText(Charsets.UTF_8) }.getOrNull()
                    val cachedParsed = cachedText?.let { DeviceHardwareCatalog.parseCatalogJson(it) }.orEmpty()
                    if (cachedParsed.isNotEmpty()) {
                        metaPrefs.edit().putLong(KEY_LAST_SYNC_MS, System.currentTimeMillis()).apply()
                        return@withLock Result.success(DeviceHardwareCatalog.mergeWithBuiltIn(cachedParsed))
                    }
                    metaPrefs.edit().remove(KEY_ETAG).apply()
                    return@withLock Result.failure(IOException("Cached catalog unreadable on 304"))
                }
                if (code !in 200..299) {
                    return@withLock Result.failure(IOException("HTTP $code"))
                }

                val rawJson = conn.inputStream.use { input ->
                    val buf = ByteArray(16 * 1024)
                    val out = ByteArrayOutputStream()
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_RESPONSE_BYTES) {
                            throw IOException("Catalog exceeds maximum allowed size")
                        }
                        out.write(buf, 0, n)
                    }
                    out.toString(Charsets.UTF_8.name())
                }

                val parsed = DeviceHardwareCatalog.parseCatalogJson(rawJson)
                if (parsed.isEmpty()) {
                    return@withLock Result.failure(IOException("Empty or invalid catalog JSON"))
                }

                // Atomic cache write using a unique temp file
                val tmp = File.createTempFile("$CACHE_FILENAME.", ".tmp", context.filesDir)
                try {
                    tmp.writeText(rawJson, Charsets.UTF_8)
                    if (!tmp.renameTo(cacheFile)) {
                        throw IOException("Failed to atomically replace catalog cache")
                    }
                } finally {
                    if (tmp.exists()) tmp.delete()
                }

                val etag = conn.getHeaderField("ETag")
                metaPrefs.edit().apply {
                    putLong(KEY_LAST_SYNC_MS, System.currentTimeMillis())
                    if (!etag.isNullOrBlank()) {
                        putString(KEY_ETAG, etag)
                    } else {
                        remove(KEY_ETAG)
                    }
                }.apply()

                Result.success(DeviceHardwareCatalog.mergeWithBuiltIn(parsed))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                conn?.disconnect()
            }
        }
    }
}
