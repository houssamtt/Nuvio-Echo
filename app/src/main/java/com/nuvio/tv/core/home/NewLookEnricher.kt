package com.nuvio.tv.core.home

import android.util.Log
import androidx.compose.runtime.Immutable
import com.nuvio.tv.core.tmdb.TmdbMetadataService
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.TmdbSettingsDataStore
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "NewLookEnricher"
private const val RATING_CACHE_TTL_MS = 6L * 60L * 60L * 1000L // 6 hours
private const val IMDB_RETRY_COOLDOWN_MS = 45_000L
private const val DEFAULT_USER_AGENT = "NuvioTV/1.0"
private const val IMDB_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

/** Why a title is in the hero carousel, shown on the window's tag. */
enum class FeaturedTag { COMING_SOON, NEW_EPISODES, NEW_RELEASE, TOP_10, AIRING_NOW, HIGHLY_RATED, TRENDING }

/** What the new look shows about a title beyond its catalog entry: art, details line and the hero's tag. */
@Immutable
data class NewLookDetails(
    val logo: String? = null,
    val backdrop: String? = null,
    val genres: List<String> = emptyList(),
    val runtimeMinutes: Int? = null,
    val rating: Double? = null,
    val year: String? = null,
    val overview: String? = null,
    val tag: FeaturedTag? = null,
    /** For COMING_SOON: the season that's coming. */
    val tagSeason: Int? = null,
    /** Real IMDb rating fetched from Cinemeta / IMDb GraphQL, when available. */
    val imdbRating: Double? = null,
    /** Resolved IMDb id (tt...), when available. */
    val imdbId: String? = null
)

/**
 * Fills in logos, genres, runtimes and real IMDb ratings for the new look's cards and window (cached by
 * [TmdbMetadataService] and internal LRU caches), and works out each featured title's tag from its TMDB schedule.
 */
@Singleton
class NewLookEnricher @Inject constructor(
    private val tmdbService: TmdbService,
    private val tmdbMetadataService: TmdbMetadataService,
    private val tmdbApi: TmdbApi,
    private val tmdbSettingsDataStore: TmdbSettingsDataStore
) {
    private data class CachedRating(val value: Double, val fetchedAtMs: Long)
    private data class HttpJsonResult(val json: JSONObject?, val statusCode: Int)

    private val imdbIdRegex = Regex("""^tt\d+$""", RegexOption.IGNORE_CASE)
    private val ratingSemaphore = Semaphore(4)

    private val cache = object : LinkedHashMap<String, NewLookDetails>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, NewLookDetails>?) = size > 200
    }

    private val ratingCache = object : LinkedHashMap<String, CachedRating>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedRating>?) = size > 500
    }

    private val imdbRetryAfterMs = ConcurrentHashMap<String, Long>()

    fun cached(id: String): NewLookDetails? = synchronized(cache) { cache[id] }

    /** [withTag] also looks up why the title would be featured (one more request for shows). */
    suspend fun details(item: MetaPreview, withTag: Boolean = false, topTenIds: Set<String> = emptySet()): NewLookDetails? =
        withContext(Dispatchers.IO) {
            val isTv = isSeriesItem(item)
            val tmdbKey = com.nuvio.tv.core.apikeys.ApiKeys.tmdb
            val language = tmdbSettingsDataStore.settings.value.language
            val directImdbId = normalizeImdbId(item.imdbId) ?: normalizeImdbId(item.id)
            val existing = cached(item.id)
            val now = System.currentTimeMillis()

            if (existing != null) {
                val needsTag = withTag && existing.tag == null
                val needsImdbRetry = existing.imdbRating == null && now >= (imdbRetryAfterMs[item.id] ?: 0L)
                if (!needsTag && !needsImdbRetry) return@withContext existing

                var updated = existing
                var resolvedTmdbId: String? = null
                if (needsImdbRetry) {
                    val cachedImdb = existing.imdbId?.let(::normalizeImdbId) ?: directImdbId
                    val retryImdbId = cachedImdb ?: run {
                        resolvedTmdbId = ensureTmdbIdSafe(item, isTv)
                        resolvedTmdbId?.let { resolveImdbId(item, isTv, it, tmdbKey) }
                    }
                    val retryRating = retryImdbId?.let { fetchRealImdbRating(isTv, it) }
                    if (retryRating != null) {
                        updated = updated.copy(imdbRating = retryRating, imdbId = retryImdbId)
                        imdbRetryAfterMs.remove(item.id)
                    } else {
                        if (retryImdbId != null && updated.imdbId == null) {
                            updated = updated.copy(imdbId = retryImdbId)
                        }
                        imdbRetryAfterMs[item.id] = System.currentTimeMillis() + IMDB_RETRY_COOLDOWN_MS
                    }
                }
                if (needsTag) {
                    val tmdbIdForTag = resolvedTmdbId ?: ensureTmdbIdSafe(item, isTv)
                    val (tag, season) = tagFor(
                        item = item,
                        isTv = isTv,
                        tmdbId = tmdbIdForTag?.toIntOrNull(),
                        rating = updated.imdbRating ?: updated.rating,
                        topTenIds = topTenIds,
                        language = language
                    )
                    updated = updated.copy(tag = tag, tagSeason = season)
                }
                synchronized(cache) { cache[item.id] = updated }
                return@withContext updated
            }

            try {
                val tmdbId = if (tmdbKey.isNotBlank()) ensureTmdbIdSafe(item, isTv) else null

                // Still resolve the real IMDb score even if TMDB key is missing or ensureTmdbId failed.
                if (tmdbId == null) {
                    if (directImdbId == null) return@withContext null
                    val cachedScore = getCachedRating(directImdbId)
                    val rating = cachedScore ?: if (now >= (imdbRetryAfterMs[item.id] ?: 0L)) {
                        fetchRealImdbRating(isTv, directImdbId).also { found ->
                            if (found != null) imdbRetryAfterMs.remove(item.id)
                            else imdbRetryAfterMs[item.id] = System.currentTimeMillis() + IMDB_RETRY_COOLDOWN_MS
                        }
                    } else null
                    // Don't persist into `cache` so TMDB enrichment can still populate later.
                    return@withContext rating?.let { NewLookDetails(imdbRating = it, imdbId = directImdbId) }
                }

                val (enrichment, resolvedImdbId, realImdbRating) = coroutineScope {
                    val enrichmentDeferred = async {
                        try {
                            tmdbMetadataService.fetchEnrichment(
                                tmdbId, if (isTv) ContentType.SERIES else ContentType.MOVIE, language
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                    val imdbDeferred = async {
                        val imdbId = directImdbId ?: resolveImdbId(item, isTv, tmdbId, tmdbKey)
                        val rating = imdbId?.let { fetchRealImdbRating(isTv, it) }
                        imdbId to rating
                    }
                    val e = enrichmentDeferred.await()
                    val (imdbId, rating) = imdbDeferred.await()
                    Triple(e, imdbId, rating)
                }

                if (realImdbRating != null) {
                    imdbRetryAfterMs.remove(item.id)
                } else {
                    imdbRetryAfterMs[item.id] = System.currentTimeMillis() + IMDB_RETRY_COOLDOWN_MS
                }

                var details = NewLookDetails(
                    logo = enrichment?.logo,
                    backdrop = enrichment?.backdrop,
                    genres = enrichment?.genres.orEmpty(),
                    runtimeMinutes = enrichment?.runtimeMinutes,
                    rating = enrichment?.rating,
                    year = enrichment?.releaseInfo,
                    overview = enrichment?.description,
                    imdbRating = realImdbRating,
                    imdbId = resolvedImdbId
                )
                if (withTag) {
                    val (tag, season) = tagFor(
                        item = item,
                        isTv = isTv,
                        tmdbId = tmdbId.toIntOrNull(),
                        rating = details.imdbRating ?: details.rating,
                        topTenIds = topTenIds,
                        language = language
                    )
                    details = details.copy(tag = tag, tagSeason = season)
                }
                synchronized(cache) { cache[item.id] = details }
                details
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to enrich ${item.id}: ${e.message}")
                null
            }
        }

    private fun isSeriesItem(item: MetaPreview): Boolean {
        if (item.type == ContentType.SERIES || item.type == ContentType.TV) return true
        val apiType = item.apiType.trim().lowercase()
        return apiType in setOf("series", "tv", "show", "tvshow")
    }

    private fun normalizeImdbId(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val withoutPrefix = if (trimmed.startsWith("imdb:", ignoreCase = true)) trimmed.substring(5) else trimmed
        val cleaned = withoutPrefix.substringBefore(':').trim().lowercase()
        return cleaned.takeIf { imdbIdRegex.matches(it) }
    }

    private suspend fun ensureTmdbIdSafe(item: MetaPreview, isTv: Boolean): String? =
        try {
            tmdbService.ensureTmdbId(item.id, if (isTv) "tv" else "movie", item.imdbId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private suspend fun resolveImdbId(item: MetaPreview, isTv: Boolean, tmdbId: String, tmdbKey: String): String? {
        normalizeImdbId(item.imdbId)?.let { return it }
        normalizeImdbId(item.id)?.let { return it }

        val numericId = tmdbId.toIntOrNull() ?: return null
        val typePath = if (isTv) "tv" else "movie"

        // Reuse app-level cached mapping first.
        val fromService = try {
            withTimeoutOrNull(5_000L) { tmdbService.tmdbToImdb(numericId, typePath) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        normalizeImdbId(fromService)?.let { return it }

        if (tmdbKey.isBlank()) return null
        val encodedKey = URLEncoder.encode(tmdbKey, "UTF-8")
        val res = fetchJsonWithRetry(
            urlString = "https://api.themoviedb.org/3/$typePath/$numericId/external_ids?api_key=$encodedKey"
        )
        return normalizeImdbId(res.json?.optString("imdb_id"))
    }

    private suspend fun fetchRealImdbRating(isTv: Boolean, imdbId: String): Double? {
        getCachedRating(imdbId)?.let { return it }
        return ratingSemaphore.withPermit {
            getCachedRating(imdbId)?.let { return@withPermit it }

            val fromCinemeta = fetchImdbFromCinemeta(isTv, imdbId)
            val rating = fromCinemeta ?: fetchImdbFromGraphQl(imdbId).also { gql ->
                if (gql != null) {
                    Log.d(TAG, "Filled IMDb rating for $imdbId via IMDb GraphQL fallback: $gql")
                } else {
                    Log.d(TAG, "No IMDb rating found for $imdbId across Cinemeta or GraphQL")
                }
            }
            if (rating != null) putCachedRating(imdbId, rating)
            rating
        }
    }

    private suspend fun fetchImdbFromCinemeta(isTv: Boolean, imdbId: String): Double? {
        val primaryType = if (isTv) "series" else "movie"
        val alternateType = if (isTv) "movie" else "series"

        val livePrimary = fetchJsonWithRetry("https://cinemeta-live.strem.io/meta/$primaryType/$imdbId.json")
        val liveMeta = livePrimary.json?.optJSONObject("meta")
        if (liveMeta != null) {
            parseRatingValue(liveMeta.opt("imdbRating"))?.let { return it }
        } else if (livePrimary.statusCode == 404 || livePrimary.statusCode in 200..299) {
            val liveAlt = fetchJsonWithRetry("https://cinemeta-live.strem.io/meta/$alternateType/$imdbId.json")
            parseRatingValue(liveAlt.json?.optJSONObject("meta")?.opt("imdbRating"))?.let { return it }
        }

        val v3Primary = fetchJsonWithRetry("https://v3-cinemeta.strem.io/meta/$primaryType/$imdbId.json")
        return parseRatingValue(v3Primary.json?.optJSONObject("meta")?.opt("imdbRating"))
    }

    private suspend fun fetchImdbFromGraphQl(imdbId: String): Double? {
        if (!imdbIdRegex.matches(imdbId)) return null
        val payload = JSONObject()
            .put("query", """{ title(id: "$imdbId") { ratingsSummary { aggregateRating } } }""")
            .toString()
        val res = fetchJsonWithRetry(
            urlString = "https://graphql.imdb.com/",
            postBody = payload,
            userAgent = IMDB_USER_AGENT
        )
        val raw = res.json
            ?.optJSONObject("data")
            ?.optJSONObject("title")
            ?.optJSONObject("ratingsSummary")
            ?.opt("aggregateRating")
        return parseRatingValue(raw)
    }

    private fun parseRatingValue(raw: Any?): Double? {
        val parsed = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim()
                .takeUnless { it.isEmpty() || it.equals("N/A", ignoreCase = true) }
                ?.substringBefore('/')
                ?.replace(',', '.')
                ?.toDoubleOrNull()
            else -> null
        }
        return parsed?.takeIf { !it.isNaN() && !it.isInfinite() && it > 0.0 && it <= 10.0 }
    }

    private fun getCachedRating(imdbId: String): Double? = synchronized(ratingCache) {
        val entry = ratingCache[imdbId] ?: return@synchronized null
        if (System.currentTimeMillis() - entry.fetchedAtMs <= RATING_CACHE_TTL_MS) {
            entry.value
        } else {
            ratingCache.remove(imdbId)
            null
        }
    }

    private fun putCachedRating(imdbId: String, rating: Double) = synchronized(ratingCache) {
        ratingCache[imdbId] = CachedRating(rating, System.currentTimeMillis())
    }

    private suspend fun fetchJsonWithRetry(
        urlString: String,
        postBody: String? = null,
        userAgent: String = DEFAULT_USER_AGENT
    ): HttpJsonResult {
        val first = fetchJson(urlString, postBody, userAgent)
        if (first.statusCode == -1 || first.statusCode == 429 || first.statusCode in 500..599) {
            delay(250L)
            return fetchJson(urlString, postBody, userAgent)
        }
        return first
    }

    private fun fetchJson(
        urlString: String,
        postBody: String? = null,
        userAgent: String = DEFAULT_USER_AGENT
    ): HttpJsonResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = if (postBody != null) "POST" else "GET"
                connectTimeout = 6_000
                readTimeout = 6_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", userAgent)
                if (postBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    outputStream.use { it.write(postBody.toByteArray(Charsets.UTF_8)) }
                }
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                runCatching { connection.errorStream?.close() }
                return HttpJsonResult(null, code)
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            HttpJsonResult(if (body.isBlank()) null else JSONObject(body), code)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            HttpJsonResult(null, -1)
        } finally {
            connection?.disconnect()
        }
    }

    private suspend fun tagFor(
        item: MetaPreview,
        isTv: Boolean,
        tmdbId: Int?,
        rating: Double?,
        topTenIds: Set<String>,
        language: String
    ): Pair<FeaturedTag, Int?> {
        val today = LocalDate.now()
        val score = rating ?: item.imdbRating?.toDouble()
        if (isTv && tmdbId != null) {
            val schedule = runCatching { tmdbApi.getTvSchedule(tmdbId, com.nuvio.tv.core.apikeys.ApiKeys.tmdb, language).body() }.getOrNull()
            val next = schedule?.nextEpisodeToAir
            val nextDate = next?.airDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            if (next != null && nextDate != null && !nextDate.isBefore(today)) {
                val season = next.seasonNumber
                if (next.episodeNumber == 1 && season != null && season > 1) return FeaturedTag.COMING_SOON to season
                if (ChronoUnit.DAYS.between(today, nextDate) <= 14) return FeaturedTag.NEW_EPISODES to null
            }
            if (item.id in topTenIds) return FeaturedTag.TOP_10 to null
            val lastDate = schedule?.lastEpisodeToAir?.airDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            if (lastDate != null && ChronoUnit.DAYS.between(lastDate, today) <= 21) return FeaturedTag.AIRING_NOW to null
        } else {
            val released = item.released?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            if (released != null && !released.isAfter(today) && ChronoUnit.DAYS.between(released, today) <= 75) {
                return FeaturedTag.NEW_RELEASE to null
            }
            if (item.id in topTenIds) return FeaturedTag.TOP_10 to null
        }
        if (score != null && score >= 7.8) return FeaturedTag.HIGHLY_RATED to null
        return FeaturedTag.TRENDING to null
    }
}
