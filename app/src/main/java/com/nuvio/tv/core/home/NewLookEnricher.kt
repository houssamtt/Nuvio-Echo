package com.nuvio.tv.core.home

import androidx.compose.runtime.Immutable
import com.nuvio.tv.core.tmdb.TmdbMetadataService
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.TmdbSettingsDataStore
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import javax.inject.Inject
import javax.inject.Singleton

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
    /** Real IMDb rating fetched from Cinemeta Live, when available. */
    val imdbRating: Double? = null,
    /** Resolved IMDb id (tt...), when available. */
    val imdbId: String? = null
)

/**
 * Fills in logos, genres, runtimes and real IMDb ratings for the new look's cards and window (cached by
 * [TmdbMetadataService] and an internal LRU cache), and works out each featured title's tag from its TMDB schedule.
 */
@Singleton
class NewLookEnricher @Inject constructor(
    private val tmdbService: TmdbService,
    private val tmdbMetadataService: TmdbMetadataService,
    private val tmdbApi: TmdbApi,
    private val tmdbSettingsDataStore: TmdbSettingsDataStore
) {
    private val cache = object : LinkedHashMap<String, NewLookDetails>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, NewLookDetails>?) = size > 200
    }

    fun cached(id: String): NewLookDetails? = synchronized(cache) { cache[id] }

    /** [withTag] also looks up why the title would be featured (one more request for shows). */
    suspend fun details(item: MetaPreview, withTag: Boolean = false, topTenIds: Set<String> = emptySet()): NewLookDetails? =
        withContext(Dispatchers.IO) {
            cached(item.id)?.let { if (!withTag || it.tag != null) return@withContext it }
            val tmdbKey = com.nuvio.tv.core.apikeys.ApiKeys.tmdb
            if (tmdbKey.isBlank()) return@withContext null
            val isTv = item.type == ContentType.SERIES || item.type == ContentType.TV ||
                item.apiType.equals("series", true) || item.apiType.equals("tv", true)
            try {
                val tmdbId = tmdbService.ensureTmdbId(item.id, if (isTv) "tv" else "movie", item.imdbId) ?: return@withContext null
                val language = tmdbSettingsDataStore.settings.value.language
                val enrichment = tmdbMetadataService.fetchEnrichment(
                    tmdbId, if (isTv) ContentType.SERIES else ContentType.MOVIE, language
                )
                val resolvedImdbId = resolveImdbId(item, isTv, tmdbId, tmdbKey)
                val realImdbRating = resolvedImdbId?.let { fetchCinemetaImdbRating(isTv, it) }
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
                    val (tag, season) = tagFor(item, isTv, tmdbId.toIntOrNull(), details.rating, topTenIds, language)
                    details = details.copy(tag = tag, tagSeason = season)
                }
                synchronized(cache) { cache[item.id] = details }
                details
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }

    private fun resolveImdbId(item: MetaPreview, isTv: Boolean, tmdbId: String, tmdbKey: String): String? {
        item.imdbId?.takeIf { it.startsWith("tt") }?.let { return it }
        item.id.takeIf { it.startsWith("tt") }?.let { return it }
        val numericId = tmdbId.toIntOrNull() ?: return null
        val typePath = if (isTv) "tv" else "movie"
        val encodedKey = URLEncoder.encode(tmdbKey, "UTF-8")
        val json = fetchJson("https://api.themoviedb.org/3/$typePath/$numericId/external_ids?api_key=$encodedKey")
            ?: return null
        return json.optString("imdb_id").takeIf { it.startsWith("tt") }
    }

    private fun fetchCinemetaImdbRating(isTv: Boolean, imdbId: String): Double? {
        val typePath = if (isTv) "series" else "movie"
        val json = fetchJson("https://cinemeta-live.strem.io/meta/$typePath/$imdbId.json") ?: return null
        val meta = json.optJSONObject("meta") ?: return null
        val raw = meta.opt("imdbRating") ?: return null
        val parsed = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        }
        return parsed?.takeIf { it > 0.0 && it <= 10.0 }
    }

    private fun fetchJson(urlString: String): JSONObject? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 5_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
            }
            if (connection.responseCode !in 200..299) return null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            if (body.isBlank()) null else JSONObject(body)
        } catch (_: Exception) {
            null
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
