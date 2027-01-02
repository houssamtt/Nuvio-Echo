package com.nuvio.tv.ui.newlook.screensaver

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.R
import com.nuvio.tv.core.bins.BinNameResult
import com.nuvio.tv.core.bins.BinsRepository
import com.nuvio.tv.core.bins.binKey
import com.nuvio.tv.core.home.BuiltInRowsRepository
import com.nuvio.tv.core.home.FeaturedTag
import com.nuvio.tv.core.home.NewLookDetails
import com.nuvio.tv.core.home.NewLookEnricher
import com.nuvio.tv.core.tracking.LOCAL_LIBRARY_LIST_KEY
import com.nuvio.tv.core.tracking.TrackingMembershipMutationException
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.LibraryEntryInput
import com.nuvio.tv.domain.model.LibraryListTab
import com.nuvio.tv.domain.model.ListMembershipChanges
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.ui.screens.home.toLibraryEntryInput
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class RatingSource { IMDB, TMDB }

enum class ScreensaverButton { VIEW_DETAILS, WATCHLIST }

@Immutable
data class ScreensaverRating(
    val source: RatingSource,
    val scoreText: String
)

@Immutable
data class ScreensaverSlide(
    val key: String,
    val item: MetaPreview,
    val details: NewLookDetails,
    val backdropUrl: String,
    val logoUrl: String?,
    val rating: ScreensaverRating?,
    val tag: FeaturedTag?,
    val tagSeason: Int?,
    val genres: List<String>,
    val year: String?,
    val runtimeOrSeasons: String?,
    val synopsis: String?
)

@Immutable
data class IdleScreensaverUiState(
    val slides: List<ScreensaverSlide> = emptyList(),
    val currentIndex: Int = 0,
    val focusedButton: ScreensaverButton = ScreensaverButton.VIEW_DETAILS,
    val inWatchlist: Boolean = false,
    val watchlistPending: Boolean = false,
    val watchlistNotice: String? = null,
    val interactionNonce: Long = 0L
) {
    val currentSlide: ScreensaverSlide?
        get() = slides.getOrNull(currentIndex)

    val nextSlide: ScreensaverSlide?
        get() = if (slides.size > 1) slides.getOrNull((currentIndex + 1) % slides.size) else null
}

@HiltViewModel
class IdleScreensaverViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val builtInRowsRepository: BuiltInRowsRepository,
    private val newLookEnricher: NewLookEnricher,
    private val binsRepository: BinsRepository,
    private val libraryRepository: LibraryRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(IdleScreensaverUiState())
    val uiState: StateFlow<IdleScreensaverUiState> = _uiState.asStateFlow()

    private val poolMutex = Mutex()
    private var rawPool: List<MetaPreview> = emptyList()
    private var topTenIds: Set<String> = emptySet()
    private var rawCursor = 0
    private var poolBuiltAtMs = 0L
    private var resolveJob: Job? = null
    private var watchlistObserverJob: Job? = null
    private var noticeClearJob: Job? = null

    fun prewarm() {
        viewModelScope.launch {
            ensurePoolLoaded()
            ensureVerifiedAhead(targetVerifiedCount = INITIAL_PREWARM_SLIDES)
        }
    }

    fun onActivated() {
        _uiState.update {
            it.copy(
                focusedButton = ScreensaverButton.VIEW_DETAILS,
                watchlistNotice = null,
                interactionNonce = it.interactionNonce + 1L
            )
        }
        viewModelScope.launch {
            val stale = rawPool.isEmpty() || System.currentTimeMillis() - poolBuiltAtMs > POOL_REFRESH_MS
            if (stale) {
                resetPool()
                ensurePoolLoaded()
            }
            ensureVerifiedAhead(targetVerifiedCount = maxOf(_uiState.value.currentIndex + PREFETCH_AHEAD, INITIAL_PREWARM_SLIDES))
            observeCurrentSlideWatchlist()
        }
    }

    fun focusLeft() {
        _uiState.update {
            it.copy(
                focusedButton = ScreensaverButton.VIEW_DETAILS,
                interactionNonce = it.interactionNonce + 1L
            )
        }
    }

    fun focusRight() {
        _uiState.update {
            it.copy(
                focusedButton = ScreensaverButton.WATCHLIST,
                interactionNonce = it.interactionNonce + 1L
            )
        }
    }

    fun nextSlide(fromAutoTimer: Boolean = false) {
        val state = _uiState.value
        val total = state.slides.size
        if (total == 0) {
            prewarm()
            return
        }
        val nextIndex = if (state.currentIndex + 1 < total) {
            state.currentIndex + 1
        } else {
            0
        }
        _uiState.update {
            it.copy(
                currentIndex = nextIndex,
                watchlistNotice = null,
                interactionNonce = if (fromAutoTimer) it.interactionNonce else it.interactionNonce + 1L
            )
        }
        observeCurrentSlideWatchlist()
        if (state.slides.size - nextIndex <= PREFETCH_THRESHOLD) {
            resolveJob?.cancel()
            resolveJob = viewModelScope.launch {
                ensureVerifiedAhead(targetVerifiedCount = nextIndex + PREFETCH_AHEAD)
            }
        }
    }

    fun prevSlide() {
        val state = _uiState.value
        val total = state.slides.size
        if (total == 0) return
        val prevIndex = if (state.currentIndex > 0) state.currentIndex - 1 else total - 1
        _uiState.update {
            it.copy(
                currentIndex = prevIndex,
                watchlistNotice = null,
                interactionNonce = it.interactionNonce + 1L
            )
        }
        observeCurrentSlideWatchlist()
    }

    fun toggleWatchlist() {
        val slide = _uiState.value.currentSlide ?: return
        if (_uiState.value.watchlistPending) return
        val wasInWatchlist = _uiState.value.inWatchlist

        _uiState.update {
            it.copy(
                watchlistPending = true,
                watchlistNotice = null,
                interactionNonce = it.interactionNonce + 1L
            )
        }

        viewModelScope.launch {
            val input = buildLibraryEntryInput(slide)
            val notice = runCatching {
                if (wasInWatchlist) {
                    removeFromAllServices(input, slide.details.imdbId)
                } else {
                    addToAllServices(input)
                }
            }.getOrElse { error ->
                Log.w(TAG, "Watchlist update failed for ${input.itemId}: ${error.message}")
                if (error is TrackingMembershipMutationException) {
                    if (wasInWatchlist) "Removed locally" else "Saved locally"
                } else {
                    "Couldn't update watchlist"
                }
            }

            _uiState.update { state ->
                val stillSameSlide = state.currentSlide?.key == slide.key
                state.copy(
                    inWatchlist = if (stillSameSlide && notice != "Couldn't update watchlist") !wasInWatchlist else state.inWatchlist,
                    watchlistPending = false,
                    watchlistNotice = if (stillSameSlide) notice else null
                )
            }
            if (notice != null) scheduleNoticeClear()
            observeCurrentSlideWatchlist()
        }
    }

    private fun scheduleNoticeClear() {
        noticeClearJob?.cancel()
        noticeClearJob = viewModelScope.launch {
            kotlinx.coroutines.delay(3_000L)
            _uiState.update { it.copy(watchlistNotice = null) }
        }
    }

    private fun observeCurrentSlideWatchlist() {
        val slide = _uiState.value.currentSlide ?: return
        watchlistObserverJob?.cancel()
        watchlistObserverJob = viewModelScope.launch {
            val itemKey = binKey(slide.item.id, slide.item.apiType)
            val imdbKey = slide.details.imdbId?.let { binKey(it, slide.item.apiType) }

            combine(
                binsRepository.state,
                libraryRepository.isInWatchlist(slide.item.id, slide.item.apiType)
            ) { binsState, inProviderWatchlist ->
                val inLocalBins = binsState.bins.any { bin ->
                    bin.contains(itemKey) || (imdbKey != null && bin.contains(imdbKey))
                }
                inLocalBins || inProviderWatchlist
            }
                .distinctUntilChanged()
                .collect { saved ->
                    _uiState.update { state ->
                        if (state.currentSlide?.key == slide.key) {
                            state.copy(inWatchlist = saved)
                        } else {
                            state
                        }
                    }
                }
        }
    }

    private suspend fun addToAllServices(input: LibraryEntryInput): String? {
        val binsState = binsRepository.state.first()
        var targetBinId = (binsState.bins.firstOrNull { it.starred } ?: binsState.bins.firstOrNull())?.id
        if (targetBinId == null) {
            val created = binsRepository.createBin(appContext.getString(R.string.bins_default_name))
            targetBinId = (created as? BinNameResult.Ok)?.binId
                ?: binsRepository.state.first().bins.firstOrNull()?.id
        }

        var localSaved = false
        if (targetBinId != null) {
            runCatching {
                binsRepository.add(targetBinId, input)
                localSaved = true
            }.onFailure { error ->
                Log.w(TAG, "Failed adding ${input.itemId} to bin $targetBinId: ${error.message}")
            }
        }

        val tabs = libraryRepository.membershipListTabs.first()
        val normalizedType = normalizeType(input.itemType)
        val snapshot = runCatching { libraryRepository.getMembershipSnapshot(input).listMembership }
            .getOrDefault(emptyMap())

        val desired = mutableMapOf<String, Boolean>()
        desired[LOCAL_LIBRARY_LIST_KEY] = if (localSaved) true else (snapshot[LOCAL_LIBRARY_LIST_KEY] == true)

        // Trakt: add to Watchlist while preserving any existing Trakt personal lists.
        val traktTabs = tabs.filter { it.trackingProviderId == TrackingProviderId.TRAKT.storageId }
        val traktWatchlist = traktTabs.firstOrNull {
            it.type == LibraryListTab.Type.WATCHLIST && it.supportsType(normalizedType)
        }
        if (traktWatchlist != null && snapshot[traktWatchlist.key] != true) {
            traktTabs.forEach { tab -> desired[tab.key] = snapshot[tab.key] == true }
            desired[traktWatchlist.key] = true
        }

        // Simkl: only place in Plan to Watch if the title has no Simkl status yet.
        val simklTabs = tabs.filter {
            it.trackingProviderId == TrackingProviderId.SIMKL.storageId ||
                (it.trackingProviderId == null && it.title.equals("Plan to Watch", ignoreCase = true))
        }
        val hasAnySimklStatus = simklTabs.any { snapshot[it.key] == true }
        if (!hasAnySimklStatus) {
            val planToWatch = simklTabs.firstOrNull {
                it.type == LibraryListTab.Type.WATCHLIST && it.supportsType(normalizedType)
            } ?: simklTabs.firstOrNull {
                it.title.equals("Plan to Watch", ignoreCase = true) && it.supportsType(normalizedType)
            }
            if (planToWatch != null) {
                desired[planToWatch.key] = true
            }
        }

        val hasRemoteChanges = desired.keys.any { it != LOCAL_LIBRARY_LIST_KEY }
        if (hasRemoteChanges) {
            runCatching {
                libraryRepository.applyMembershipChanges(input, ListMembershipChanges(desired))
            }.onFailure { error ->
                Log.w(TAG, "Remote watchlist sync failed for ${input.itemId}: ${error.message}")
                if (localSaved) return "Saved locally"
                throw error
            }
        } else if (!localSaved) {
            throw IllegalStateException("No local bin or connected watchlist available")
        }
        return null
    }

    private suspend fun removeFromAllServices(input: LibraryEntryInput, resolvedImdbId: String?): String? {
        val candidateIds = listOfNotNull(input.itemId, resolvedImdbId).distinct()
        val binsState = binsRepository.state.first()
        for (bin in binsState.bins) {
            for (id in candidateIds) {
                if (bin.contains(binKey(id, input.itemType))) {
                    runCatching { binsRepository.remove(bin.id, id, input.itemType) }
                        .onFailure { Log.w(TAG, "Failed removing $id from bin ${bin.id}: ${it.message}") }
                }
            }
        }

        val tabs = libraryRepository.membershipListTabs.first()
        val normalizedType = normalizeType(input.itemType)
        val snapshot = runCatching { libraryRepository.getMembershipSnapshot(input).listMembership }
            .getOrDefault(emptyMap())

        val desired = mutableMapOf<String, Boolean>()
        desired[LOCAL_LIBRARY_LIST_KEY] = false

        val traktTabs = tabs.filter { it.trackingProviderId == TrackingProviderId.TRAKT.storageId }
        val traktWatchlist = traktTabs.firstOrNull {
            it.type == LibraryListTab.Type.WATCHLIST && it.supportsType(normalizedType)
        }
        if (traktWatchlist != null && snapshot[traktWatchlist.key] == true) {
            traktTabs.forEach { tab -> desired[tab.key] = snapshot[tab.key] == true }
            desired[traktWatchlist.key] = false
        }

        val simklTabs = tabs.filter {
            it.trackingProviderId == TrackingProviderId.SIMKL.storageId ||
                (it.trackingProviderId == null && it.title.equals("Plan to Watch", ignoreCase = true))
        }
        val planToWatch = simklTabs.firstOrNull {
            it.type == LibraryListTab.Type.WATCHLIST && it.supportsType(normalizedType)
        } ?: simklTabs.firstOrNull {
            it.title.equals("Plan to Watch", ignoreCase = true) && it.supportsType(normalizedType)
        }
        if (planToWatch != null && snapshot[planToWatch.key] == true) {
            desired[planToWatch.key] = false
        }

        if (desired.keys.any { it != LOCAL_LIBRARY_LIST_KEY }) {
            val result = runCatching {
                libraryRepository.applyMembershipChanges(
                    item = input,
                    changes = ListMembershipChanges(desired),
                    confirmedRemovalProviders = emptySet()
                )
            }.onFailure { error ->
                Log.w(TAG, "Remote watchlist removal failed for ${input.itemId}: ${error.message}")
            }.getOrNull()

            if (result?.requiresRemovalConfirmation == true) {
                return "Removed locally · Simkl history kept"
            }
        }
        return null
    }

    private fun buildLibraryEntryInput(slide: ScreensaverSlide): LibraryEntryInput {
        val base = slide.item.toLibraryEntryInput(slide.item.sourceAddonBaseUrl)
        val enrichedYear = base.year ?: slide.year?.take(4)?.toIntOrNull()
        return base.copy(
            year = enrichedYear,
            imdbId = slide.details.imdbId ?: base.imdbId,
            background = slide.backdropUrl,
            logo = slide.logoUrl ?: base.logo,
            description = slide.synopsis ?: base.description,
            releaseInfo = slide.year ?: base.releaseInfo,
            imdbRating = (slide.details.imdbRating ?: base.imdbRating?.toDouble())?.toFloat(),
            genres = slide.genres.ifEmpty { base.genres }
        )
    }

    private fun resetPool() {
        rawPool = emptyList()
        topTenIds = emptySet()
        rawCursor = 0
        _uiState.update { it.copy(slides = emptyList(), currentIndex = 0) }
    }

    private suspend fun ensurePoolLoaded() = poolMutex.withLock {
        if (rawPool.isNotEmpty()) return@withLock
        runCatching { builtInRowsRepository.refresh() }
            .onFailure { Log.w(TAG, "Built-in rows refresh failed: ${it.message}") }

        val rows = builtInRowsRepository.rows.value
        val topTen = buildSet {
            rows.trendingWeek.take(10).forEach { add(it.id) }
            rows.topMoviesToday.take(10).forEach { add(it.id) }
            rows.topShowsToday.take(10).forEach { add(it.id) }
        }
        val buckets = listOf(
            rows.trendingWeek,
            rows.topMoviesToday,
            rows.topShowsToday,
            rows.forYou,
            rows.becauseYouWatched?.items.orEmpty()
        ).map { list ->
            list.filter { !it.backdropUrl.isNullOrBlank() && isFamilyFriendlyCandidate(it) }
        }

        val seenIds = mutableSetOf<String>()
        val interleaved = mutableListOf<MetaPreview>()
        val maxLen = buckets.maxOfOrNull { it.size } ?: 0
        for (index in 0 until maxLen) {
            for (bucket in buckets) {
                val item = bucket.getOrNull(index) ?: continue
                if (seenIds.add(item.id)) {
                    interleaved.add(item)
                }
            }
        }
        rawPool = interleaved.shuffled()
        topTenIds = topTen
        rawCursor = 0
        poolBuiltAtMs = System.currentTimeMillis()
    }

    private suspend fun ensureVerifiedAhead(targetVerifiedCount: Int) = poolMutex.withLock {
        if (rawPool.isEmpty()) return@withLock
        while (_uiState.value.slides.size < targetVerifiedCount && rawCursor < rawPool.size) {
            val candidate = rawPool[rawCursor++]
            val slide = resolveVerifiedSlide(candidate) ?: continue
            _uiState.update { state ->
                if (state.slides.any { it.key == slide.key }) state
                else state.copy(slides = state.slides + slide)
            }
            if (_uiState.value.slides.size == 1) {
                observeCurrentSlideWatchlist()
            }
        }
    }

    private suspend fun resolveVerifiedSlide(item: MetaPreview): ScreensaverSlide? {
        val fetched = runCatching {
            newLookEnricher.details(item = item, withTag = true, topTenIds = topTenIds)
        }.getOrNull()

        val details = when {
            fetched != null -> fetched
            // Items from BuiltInRowsRepository have empty genres until enriched; skip when unverified.
            item.genres.isNotEmpty() && isFamilyFriendlyCandidate(item) -> NewLookDetails(
                logo = item.logo,
                backdrop = item.backdropUrl,
                genres = item.genres,
                year = item.releaseInfo,
                overview = item.description
            )
            else -> return null
        }

        if (!isFamilyFriendlyCandidate(item) || hasBlockedGenre(details.genres)) {
            return null
        }

        val backdrop = details.backdrop?.takeIf { it.isNotBlank() }
            ?: item.backdropUrl?.takeIf { it.isNotBlank() }
            ?: return null

        val imdbScore = details.imdbRating?.takeIf { it > 0.0 }
        val tmdbFallback = details.rating?.takeIf { it > 0.0 }
            ?: item.imdbRating?.toDouble()?.takeIf { it > 0.0 }

        val rating = when {
            imdbScore != null -> ScreensaverRating(RatingSource.IMDB, formatScore(imdbScore))
            tmdbFallback != null -> ScreensaverRating(RatingSource.TMDB, formatScore(tmdbFallback))
            else -> null
        }

        val genres = details.genres.ifEmpty { item.genres }.take(2)
        val year = (details.year ?: item.releaseInfo)?.take(4)?.takeIf { it.isNotBlank() }
        val synopsis = (details.overview ?: item.description)?.trim()?.takeIf { it.isNotBlank() }

        return ScreensaverSlide(
            key = "${item.apiType}:${item.id}",
            item = item,
            details = details,
            backdropUrl = backdrop,
            logoUrl = (details.logo ?: item.logo)?.takeIf { it.isNotBlank() },
            rating = rating,
            tag = details.tag,
            tagSeason = details.tagSeason,
            genres = genres,
            year = year,
            runtimeOrSeasons = formatRuntimeOrSeasons(item, details),
            synopsis = synopsis
        )
    }

    private fun isFamilyFriendlyCandidate(item: MetaPreview): Boolean {
        if (hasBlockedGenre(item.genres)) return false
        val normalizedAge = item.ageRating?.trim()?.uppercase(Locale.US)
        if (normalizedAge != null && normalizedAge in BLOCKED_AGE_RATINGS) return false
        return true
    }

    private fun hasBlockedGenre(genres: List<String>): Boolean {
        return genres.any { genre ->
            val lower = genre.trim().lowercase(Locale.US)
            BLOCKED_GENRE_TOKENS.any { token -> lower.contains(token) }
        }
    }

    private fun formatRuntimeOrSeasons(item: MetaPreview, details: NewLookDetails): String? {
        return if (isSeriesItem(item)) {
            item.seasonCount?.takeIf { it > 0 }?.let { count ->
                if (count == 1) "1 Season" else "$count Seasons"
            }
        } else {
            details.runtimeMinutes?.takeIf { it > 0 }?.let { minutes ->
                val hours = minutes / 60
                val mins = minutes % 60
                when {
                    hours > 0 && mins > 0 -> "${hours}h ${mins}m"
                    hours > 0 -> "${hours}h"
                    else -> "${mins}m"
                }
            } ?: item.runtime?.takeIf { it.isNotBlank() }
        }
    }

    private fun isSeriesItem(item: MetaPreview): Boolean {
        if (item.type == ContentType.SERIES || item.type == ContentType.TV) return true
        return normalizeType(item.apiType) == "series"
    }

    private fun normalizeType(raw: String): String = when (raw.trim().lowercase(Locale.US)) {
        "tv", "show", "tvshow", "anime" -> "series"
        else -> raw.trim().lowercase(Locale.US)
    }

    private fun LibraryListTab.supportsType(normalizedType: String): Boolean =
        supportedContentTypes == null || supportedContentTypes.any { it.equals(normalizedType, ignoreCase = true) }

    private fun formatScore(score: Double): String = String.format(Locale.US, "%.1f", score)

    private companion object {
        const val TAG = "IdleScreensaverVM"
        const val INITIAL_PREWARM_SLIDES = 4
        const val PREFETCH_AHEAD = 5
        const val PREFETCH_THRESHOLD = 3
        const val POOL_REFRESH_MS = 60L * 60L * 1000L

        val BLOCKED_GENRE_TOKENS = listOf(
            "horror",
            "erotic",
            "erotica",
            "adult",
            "porn",
            "hentai",
            "sexploitation",
            "gore",
            "slasher"
        )

        val BLOCKED_AGE_RATINGS = setOf("NC-17", "NC17", "X", "XXX", "ADULT", "R18", "18+")
    }
}
