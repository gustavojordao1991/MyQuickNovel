package com.lagradost.quicknovel.util

import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.quicknovel.BaseApplication.Companion.getKey
import com.lagradost.quicknovel.BaseApplication.Companion.setKey
import com.lagradost.quicknovel.MainActivity.Companion.app

data class SharedSweetSpotCatalog(
    @JsonProperty("version") val version: Int = 1,
    @JsonProperty("updatedAt") val updatedAt: String? = null,
    @JsonProperty("providers") val providers: Map<String, SharedSweetSpotEntry>? = null,
)

data class SharedSweetSpotEntry(
    @JsonProperty("concurrency") val concurrency: Int = AdaptiveDownloadController.DEFAULT_INITIAL_CONCURRENCY,
    @JsonProperty("delayMs") val delayMs: Long = AdaptiveDownloadController.DEFAULT_INITIAL_DELAY_MS,
    @JsonProperty("notes") val notes: String? = null,
    @JsonProperty("updatedAt") val updatedAt: String? = null,
)

data class CachedSharedCatalog(
    @JsonProperty("fetchedAtMs") val fetchedAtMs: Long = 0L,
    @JsonProperty("catalog") val catalog: SharedSweetSpotCatalog? = null,
)

data class ResolvedSweetSpot(
    val spot: DownloadSweetSpot,
    val source: String, // "local", "remote", or "default"
)

object SharedSweetSpotManager {
    private const val TAG = "SharedSweetSpot"
    const val DEFAULT_REPO_RAW_URL =
        "https://raw.githubusercontent.com/gustavojordao1991/MyQuickNovel/master/sweetspots.json"
    private const val CACHE_KEY = "shared_sweetspots_catalog_cache"
    const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L // 6 hours

    private val jsonMapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    fun parseCatalog(json: String): SharedSweetSpotCatalog? {
        if (json.isBlank()) return null
        return try {
            jsonMapper.readValue(json, SharedSweetSpotCatalog::class.java)
        } catch (_: Exception) {
            null
        }
    }

    fun sanitizeEntry(entry: SharedSweetSpotEntry?): DownloadSweetSpot? {
        if (entry == null) return null
        return DownloadSweetSpot(
            concurrency = entry.concurrency.coerceIn(
                AdaptiveDownloadController.DEFAULT_MIN_CONCURRENCY,
                AdaptiveDownloadController.DEFAULT_MAX_CONCURRENCY
            ),
            delayMs = entry.delayMs.coerceIn(
                AdaptiveDownloadController.DEFAULT_MIN_DELAY_MS,
                AdaptiveDownloadController.DEFAULT_MAX_DELAY_MS
            ),
        )
    }

    /**
     * Resolves initial tuning priority:
     * 1. Valid local stable sweet spot (DataStore)
     * 2. Remote sweet spot from GitHub sweetspots.json
     * 3. Safe default (8 threads, 300ms)
     */
    fun chooseInitialSpot(
        localSaved: DownloadSweetSpot?,
        remoteSpot: DownloadSweetSpot?,
    ): ResolvedSweetSpot {
        if (localSaved != null && localSaved.concurrency >= 6 && localSaved.delayMs <= 600L) {
            val sanitized = AdaptiveDownloadController.sanitizeSavedSpot(localSaved)
            return ResolvedSweetSpot(sanitized, "local")
        }
        if (remoteSpot != null) {
            return ResolvedSweetSpot(remoteSpot, "remote")
        }
        return ResolvedSweetSpot(
            DownloadSweetSpot(
                AdaptiveDownloadController.DEFAULT_INITIAL_CONCURRENCY,
                AdaptiveDownloadController.DEFAULT_INITIAL_DELAY_MS
            ),
            "default"
        )
    }

    suspend fun getRemoteSpotForProvider(
        providerName: String,
        url: String = DEFAULT_REPO_RAW_URL,
        forceRefresh: Boolean = false,
    ): DownloadSweetSpot? {
        val now = System.currentTimeMillis()
        val cached = getKey<CachedSharedCatalog>(CACHE_KEY, null)
        val catalog = if (!forceRefresh && cached?.catalog != null && (now - cached.fetchedAtMs) < CACHE_TTL_MS) {
            cached.catalog
        } else {
            val fetched = try {
                val resp = app.get(url)
                if (resp.code in 200..299) parseCatalog(resp.text) else null
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to fetch shared sweet spots: ${t.message}")
                null
            }
            if (fetched != null) {
                setKey(CACHE_KEY, CachedSharedCatalog(fetchedAtMs = now, catalog = fetched))
                Log.d(TAG, "Updated shared sweet spots cache (${fetched.providers?.size ?: 0} providers)")
                fetched
            } else {
                cached?.catalog
            }
        }
        return sanitizeEntry(catalog?.providers?.get(providerName))
    }

    suspend fun resolveInitialSpot(
        providerName: String,
        localSaved: DownloadSweetSpot?,
    ): ResolvedSweetSpot {
        val hasValidLocal = localSaved != null && localSaved.concurrency >= 6 && localSaved.delayMs <= 600L
        if (hasValidLocal) {
            return chooseInitialSpot(localSaved, null)
        }
        val remote = getRemoteSpotForProvider(providerName)
        return chooseInitialSpot(localSaved, remote)
    }
}
