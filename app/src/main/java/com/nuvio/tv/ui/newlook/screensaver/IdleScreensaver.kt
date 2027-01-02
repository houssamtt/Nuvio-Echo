@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.newlook.screensaver

import android.os.SystemClock
import android.text.format.DateFormat
import android.view.KeyEvent
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.nuvio.tv.R
import com.nuvio.tv.core.home.BuiltInRowsRepository
import com.nuvio.tv.core.home.NewLookDetails
import com.nuvio.tv.core.home.NewLookEnricher
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

@EntryPoint
@InstallIn(SingletonComponent::class)
interface IdleScreensaverEntryPoint {
    fun builtInRows(): BuiltInRowsRepository
    fun enricher(): NewLookEnricher
}

/**
 * Configuration for the in-app Netflix-style screensaver.
 */
data class ScreensaverConfig(
    val enabled: Boolean = true,
    /** Idle duration before the screensaver opens automatically. */
    val idleTimeoutMinutes: Int = 3,
    /** Seconds each show/movie backdrop stays on screen (15, 20, or 30). */
    val slideIntervalSeconds: Int = 20,
    val showClock: Boolean = true,
    val showDetails: Boolean = true,
    /**
     * Safety cap (minutes) for keeping the TV screen awake while the screensaver runs.
     * After this elapses, the screen-on hold is released so the TV's own sleep timer can take over.
     * Set to 0 to keep awake indefinitely.
     */
    val maxActiveMinutes: Int = 120
) {
    companion object {
        val INTERVAL_PRESETS = listOf(15, 20, 30)
    }
}

/**
 * Tracks whether any video player is actively playing (not paused).
 * Using integer tokens avoids memory leaks and race conditions when switching streams.
 */
object IdleScreensaverPlayback {
    private val nextToken = AtomicInteger(1)
    private val _activeTokens = MutableStateFlow<Set<Int>>(emptySet())
    val activeTokens: StateFlow<Set<Int>> = _activeTokens.asStateFlow()

    fun acquireToken(): Int = nextToken.getAndIncrement()

    fun setPlaying(token: Int, playing: Boolean) {
        _activeTokens.update { current ->
            if (playing) current + token else current - token
        }
    }
}

/**
 * One-line helper for the video player screen:
 *   ReportScreensaverPlayback(isPlaying = ...)
 * Keeps the screensaver off while video plays, and lets the 3-minute idle timer start when paused.
 */
@Composable
fun ReportScreensaverPlayback(isPlaying: Boolean) {
    val token = remember { IdleScreensaverPlayback.acquireToken() }
    LaunchedEffect(token, isPlaying) {
        IdleScreensaverPlayback.setPlaying(token, isPlaying)
    }
    DisposableEffect(token) {
        onDispose { IdleScreensaverPlayback.setPlaying(token, false) }
    }
}

/**
 * Activity-scoped idle tracker. Feed it from MainActivity.dispatchKeyEvent and onUserInteraction.
 * All calls run on the main thread.
 */
@Stable
class IdleScreensaverController {
    var isActive by mutableStateOf(false)
        private set
    private var manualSuppressed by mutableStateOf(false)
    private var playbackSuppressed by mutableStateOf(false)
    val isSuppressed: Boolean
        get() = manualSuppressed || playbackSuppressed
    var lastInteractionMs by mutableLongStateOf(SystemClock.elapsedRealtime())
        private set

    /**
     * Tracks key codes that dismissed the screensaver on ACTION_DOWN so their repeats and matching
     * ACTION_UP are also consumed instead of clicking or resuming whatever is underneath.
     */
    private val swallowKeyCodes = mutableSetOf<Int>()

    fun markInteraction() {
        lastInteractionMs = SystemClock.elapsedRealtime()
    }

    fun setSuppressed(suppressed: Boolean) {
        val wasSuppressed = isSuppressed
        manualSuppressed = suppressed
        handleSuppressedChange(wasSuppressed, isSuppressed)
    }

    internal fun setPlaybackPlaying(playing: Boolean) {
        val wasSuppressed = isSuppressed
        playbackSuppressed = playing
        handleSuppressedChange(wasSuppressed, isSuppressed)
    }

    private fun handleSuppressedChange(wasSuppressed: Boolean, nowSuppressed: Boolean) {
        if (wasSuppressed == nowSuppressed) return
        if (nowSuppressed) {
            dismiss(resetTimer = true)
        } else {
            markInteraction()
        }
    }

    fun activate() {
        if (!isSuppressed) isActive = true
    }

    fun dismiss(resetTimer: Boolean = true) {
        isActive = false
        if (resetTimer) markInteraction()
    }

    fun onBackground() {
        isActive = false
        swallowKeyCodes.clear()
        markInteraction()
    }

    /**
     * Call at the top of MainActivity.dispatchKeyEvent(event).
     * Returns true when the event should be consumed by the screensaver.
     */
    fun shouldConsumeKeyEvent(event: KeyEvent): Boolean {
        // Leave volume/mute/power keys untouched so adjusting audio or sleeping doesn't get swallowed.
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_SLEEP,
            KeyEvent.KEYCODE_WAKEUP -> return false
        }

        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (isActive) {
                    swallowKeyCodes.add(event.keyCode)
                    dismiss(resetTimer = true)
                    true
                } else if (event.keyCode in swallowKeyCodes) {
                    if (event.repeatCount > 0) {
                        true
                    } else {
                        // A fresh press arrived without a prior ACTION_UP; release the stale entry.
                        swallowKeyCodes.remove(event.keyCode)
                        markInteraction()
                        false
                    }
                } else {
                    markInteraction()
                    false
                }
            }
            KeyEvent.ACTION_UP -> {
                if (swallowKeyCodes.remove(event.keyCode)) {
                    true
                } else {
                    isActive
                }
            }
            KeyEvent.ACTION_MULTIPLE -> {
                if (isActive) {
                    dismiss(resetTimer = true)
                    true
                } else {
                    event.keyCode in swallowKeyCodes
                }
            }
            else -> false
        }
    }
}

/**
 * Wrap your root app UI with this composable. When the app is idle for [ScreensaverConfig.idleTimeoutMinutes]
 * (including while a video is paused), it fades in a full-screen rotating artwork showcase.
 */
@Composable
fun IdleScreensaverHost(
    controller: IdleScreensaverController,
    config: ScreensaverConfig = ScreensaverConfig(),
    /** Optional additional titles (e.g., hero or catalog items) to mix into the rotation pool. */
    extraItems: List<MetaPreview> = emptyList(),
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }

    val activePlayers by IdleScreensaverPlayback.activeTokens.collectAsState()
    LaunchedEffect(activePlayers) {
        controller.setPlaybackPlaying(activePlayers.isNotEmpty())
    }

    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    isResumed = true
                    controller.markInteraction()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    isResumed = false
                    controller.onBackground()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(controller.isSuppressed, config.enabled) {
        if (controller.isSuppressed || !config.enabled) {
            controller.dismiss(resetTimer = true)
        }
    }

    // Idle countdown loop.
    LaunchedEffect(
        config.enabled,
        config.idleTimeoutMinutes,
        isResumed,
        controller.isSuppressed,
        controller.isActive
    ) {
        if (!config.enabled || !isResumed || controller.isSuppressed || controller.isActive) return@LaunchedEffect
        val timeoutMs = config.idleTimeoutMinutes.coerceAtLeast(1) * 60_000L
        while (true) {
            val elapsed = SystemClock.elapsedRealtime() - controller.lastInteractionMs
            val remaining = timeoutMs - elapsed
            if (remaining <= 0L) {
                controller.activate()
                break
            }
            delay(remaining.coerceAtMost(5_000L))
        }
    }

    val entryPoint = remember(context) {
        EntryPointAccessors.fromApplication(context.applicationContext, IdleScreensaverEntryPoint::class.java)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        content()

        AnimatedVisibility(
            visible = controller.isActive,
            enter = fadeIn(tween(durationMillis = 900)),
            exit = fadeOut(tween(durationMillis = 450))
        ) {
            IdleScreensaverOverlay(
                builtInsRepo = remember(entryPoint) { entryPoint.builtInRows() },
                enricher = remember(entryPoint) { entryPoint.enricher() },
                config = config,
                extraItems = extraItems,
                onDismiss = { controller.dismiss(resetTimer = true) }
            )
        }
    }
}

@Composable
private fun IdleScreensaverOverlay(
    builtInsRepo: BuiltInRowsRepository,
    enricher: NewLookEnricher,
    config: ScreensaverConfig,
    extraItems: List<MetaPreview>,
    onDismiss: () -> Unit
) {
    BackHandler(enabled = true) { onDismiss() }

    val context = LocalContext.current
    val density = LocalDensity.current
    val builtIns by builtInsRepo.rows.collectAsState()
    val detailsMap = remember { mutableStateMapOf<String, NewLookDetails>() }

    // Keep the screen awake independently of the player's window flags, up to maxActiveMinutes.
    var keepAwake by remember { mutableStateOf(true) }
    LaunchedEffect(config.maxActiveMinutes) {
        keepAwake = true
        if (config.maxActiveMinutes > 0) {
            delay(config.maxActiveMinutes * 60_000L)
            keepAwake = false
        }
    }

    // Build a shuffled pool once when the screensaver opens; refresh built-ins if empty.
    var playlist by remember { mutableStateOf<List<MetaPreview>>(emptyList()) }
    LaunchedEffect(builtIns, extraItems) {
        val candidatePool = (builtIns.trendingWeek + builtIns.topMoviesToday + builtIns.topShowsToday + extraItems)
            .filter { !it.backdropUrl.isNullOrBlank() }
            .distinctBy { it.id }
        if (playlist.isEmpty() && candidatePool.isNotEmpty()) {
            playlist = candidatePool.shuffled()
        } else if (candidatePool.isEmpty()) {
            builtInsRepo.refresh()
        }
    }

    var slideIndex by remember { mutableIntStateOf(0) }
    val intervalMs = remember(config.slideIntervalSeconds) {
        config.slideIntervalSeconds.coerceAtLeast(5) * 1_000L
    }

    LaunchedEffect(playlist.size, slideIndex, intervalMs) {
        if (playlist.size <= 1) return@LaunchedEffect
        delay(intervalMs)
        slideIndex = (slideIndex + 1) % playlist.size
    }

    val currentItem = if (playlist.isNotEmpty()) playlist[slideIndex % playlist.size] else null
    val nextItem = if (playlist.size > 1) playlist[(slideIndex + 1) % playlist.size] else null

    val movieLabel = stringResource(R.string.home_type_movie)
    val showLabel = stringResource(R.string.home_type_show)
    val clock = if (config.showClock) rememberClockDisplay() else null

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
    ) {
        val widthPx = with(density) { maxWidth.roundToPx() }.coerceAtLeast(1)
        val heightPx = with(density) { maxHeight.roundToPx() }.coerceAtLeast(1)

        if (keepAwake) {
            AndroidView(
                factory = { View(it).apply { keepScreenOn = true } },
                modifier = Modifier.size(1.dp).graphicsLayer { alpha = 0f }
            )
        }

        // Fetch metadata/logo for the current slide and preload the next slide's artwork + logo
        // so transitions never flash black.
        LaunchedEffect(currentItem?.id, nextItem?.id, widthPx, heightPx) {
            val imageLoader = SingletonImageLoader.get(context)
            listOfNotNull(currentItem, nextItem).forEach { item ->
                val cached = enricher.cached(item.id)
                if (cached != null) detailsMap[item.id] = cached
                val fetched = if (cached == null || cached.logo == null || cached.imdbRating == null) {
                    enricher.details(item, withTag = false, topTenIds = emptySet())
                } else {
                    cached
                }
                if (fetched != null) detailsMap[item.id] = fetched

                if (item.id == nextItem?.id) {
                    val nextBackdrop = item.backdropUrl ?: fetched?.backdrop
                    val nextLogo = item.logo ?: fetched?.logo
                    nextBackdrop?.takeIf { it.isNotBlank() }?.let { url ->
                        imageLoader.enqueue(
                            ImageRequest.Builder(context)
                                .data(url)
                                .memoryCacheKey(url)
                                .size(widthPx, heightPx)
                                .crossfade(false)
                                .build()
                        )
                    }
                    nextLogo?.takeIf { it.isNotBlank() }?.let { url ->
                        imageLoader.enqueue(
                            ImageRequest.Builder(context)
                                .data(url)
                                .memoryCacheKey(url)
                                .crossfade(false)
                                .build()
                        )
                    }
                }
            }
        }

        if (currentItem != null) {
            AnimatedContent(
                targetState = slideIndex,
                transitionSpec = {
                    fadeIn(tween(durationMillis = 1400)) togetherWith fadeOut(tween(durationMillis = 1400))
                },
                label = "screensaverSlide"
            ) { idx ->
                val item = playlist[idx % playlist.size]
                val details = detailsMap[item.id]
                ScreensaverSlide(
                    item = item,
                    details = details,
                    slideIndex = idx,
                    intervalMs = intervalMs,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    showDetails = config.showDetails,
                    movieLabel = movieLabel,
                    showLabel = showLabel
                )
            }
        }

        // Sleek top-right clock + hairline divider + date with subtle OLED burn-in drift.
        if (clock != null) {
            val clockShiftX = ((slideIndex % 5) - 2) * 3
            val clockShiftY = ((slideIndex % 3) - 1) * 2
            Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 40.dp, end = 52.dp)
                    .offset(x = clockShiftX.dp, y = clockShiftY.dp)
                    .width(IntrinsicSize.Max)
            ) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        text = clock.time,
                        color = Color.White.copy(alpha = 0.92f),
                        fontSize = 56.sp,
                        fontWeight = FontWeight.Thin,
                        letterSpacing = (-1).sp,
                        maxLines = 1
                    )
                    if (clock.amPm != null) {
                        Text(
                            text = clock.amPm,
                            color = Color.White.copy(alpha = 0.72f),
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Light,
                            letterSpacing = 1.sp,
                            modifier = Modifier.padding(start = 6.dp, bottom = 9.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(Color.White.copy(alpha = 0.28f))
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = clock.date,
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Normal,
                    letterSpacing = 3.sp,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun ScreensaverSlide(
    item: MetaPreview,
    details: NewLookDetails?,
    slideIndex: Int,
    intervalMs: Long,
    widthPx: Int,
    heightPx: Int,
    showDetails: Boolean,
    movieLabel: String,
    showLabel: String
) {
    val context = LocalContext.current
    val backdropUrl = item.backdropUrl ?: details?.backdrop
    val logoUrl = item.logo ?: details?.logo
    var logoFailed by remember(logoUrl) { mutableStateOf(false) }

    // Continue moving during the outgoing 1400ms crossfade so motion never freezes mid-fade.
    val motion = remember(slideIndex) { Animatable(0f) }
    LaunchedEffect(slideIndex, intervalMs) {
        motion.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = (intervalMs + 1_600L).toInt(), easing = LinearEasing)
        )
    }

    // Drift metadata slightly per slide for OLED burn-in protection.
    val driftX = ((slideIndex % 5) - 2) * 3
    val driftY = ((slideIndex % 3) - 1) * 2
    val panMode = slideIndex % 4

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        if (!backdropUrl.isNullOrBlank()) {
            AsyncImage(
                model = remember(backdropUrl, widthPx, heightPx) {
                    ImageRequest.Builder(context)
                        .data(backdropUrl)
                        .memoryCacheKey(backdropUrl)
                        .size(widthPx, heightPx)
                        .crossfade(false)
                        .build()
                },
                contentDescription = item.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val p = motion.value
                        // Minimum scale 1.06 leaves 3% margin on each edge, so +-2% pan never reveals black bars.
                        val (scale, txFactor, tyFactor) = when (panMode) {
                            0 -> Triple(lerp(1.06f, 1.13f, p), lerp(-0.018f, 0.018f, p), 0f)
                            1 -> Triple(lerp(1.13f, 1.06f, p), lerp(0.018f, -0.018f, p), 0f)
                            2 -> Triple(lerp(1.06f, 1.12f, p), 0f, lerp(0.014f, -0.014f, p))
                            else -> Triple(lerp(1.12f, 1.06f, p), 0f, lerp(-0.014f, 0.014f, p))
                        }
                        scaleX = scale
                        scaleY = scale
                        translationX = txFactor * size.width
                        translationY = tyFactor * size.height
                    }
            )
        }

        // Top, bottom, and left vignette scrims keep clock, logos, and text crisp over bright frames.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.45f),
                        0.28f to Color.Transparent,
                        0.68f to Color.Transparent,
                        0.82f to Color.Black.copy(alpha = 0.45f),
                        1f to Color.Black.copy(alpha = 0.88f)
                    )
                )
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        0f to Color.Black.copy(alpha = 0.65f),
                        0.5f to Color.Transparent,
                        1f to Color.Black.copy(alpha = 0.15f)
                    )
                )
        )

        if (showDetails) {
            val isSeries = item.type == ContentType.SERIES || item.apiType.equals("series", true)
            val typeLabel = if (isSeries) showLabel else movieLabel
            val genre = item.genres.firstOrNull() ?: details?.genres?.firstOrNull()
            val year = extractYear(item.releaseInfo) ?: extractYear(item.released) ?: extractYear(details?.year)
            val (rating, isImdb) = resolveScreensaverRating(item, details)
            val description = item.description ?: details?.overview

            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 56.dp, bottom = 48.dp, end = 96.dp)
                    .offset(x = driftX.dp, y = driftY.dp)
                    .widthIn(max = 580.dp)
            ) {
                if (!logoUrl.isNullOrBlank() && !logoFailed) {
                    AsyncImage(
                        model = remember(logoUrl) {
                            ImageRequest.Builder(context)
                                .data(logoUrl)
                                .memoryCacheKey(logoUrl)
                                .crossfade(false)
                                .build()
                        },
                        contentDescription = item.name,
                        contentScale = ContentScale.Fit,
                        alignment = Alignment.BottomStart,
                        onError = { logoFailed = true },
                        modifier = Modifier
                            .heightIn(max = 96.dp)
                            .widthIn(max = 420.dp)
                    )
                } else {
                    Text(
                        text = item.name,
                        color = Color.White,
                        fontSize = 38.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = listOfNotNull(typeLabel, genre, year).joinToString("  •  "),
                        color = Color(0xFFDCDCDC),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium
                    )
                    if (rating != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = if (isImdb) "IMDb" else "TMDB",
                                color = if (isImdb) Color(0xFF000000) else Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .background(
                                        color = if (isImdb) Color(0xFFF5C518) else Color(0xFF0D7377),
                                        shape = RoundedCornerShape(4.dp)
                                    )
                                    .padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                            Text(
                                text = rating,
                                color = Color.White,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                if (!description.isNullOrBlank()) {
                    Text(
                        text = description,
                        color = Color(0xFFC8C8C8),
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.height(2.dp))
            }
        }
    }
}

private data class ClockDisplay(
    val time: String,
    val amPm: String?,
    val date: String
)

@Composable
private fun rememberClockDisplay(): ClockDisplay {
    val context = LocalContext.current
    fun formatNow(): ClockDisplay {
        val now = Date()
        val locale = Locale.getDefault()
        val is24h = DateFormat.is24HourFormat(context)
        val time = SimpleDateFormat(if (is24h) "HH:mm" else "h:mm", locale).format(now)
        val amPm = if (is24h) null else SimpleDateFormat("a", locale).format(now).uppercase(locale)
        val date = SimpleDateFormat("EEE, d MMM", locale).format(now).replace(".", "").uppercase(locale)
        return ClockDisplay(time = time, amPm = amPm, date = date)
    }
    var display by remember { mutableStateOf(formatNow()) }
    LaunchedEffect(context) {
        while (true) {
            display = formatNow()
            val msToNextMinute = 60_000L - (System.currentTimeMillis() % 60_000L) + 250L
            delay(msToNextMinute)
        }
    }
    return display
}

private fun lerp(start: Float, stop: Float, fraction: Float): Float =
    start + (stop - start) * fraction

private val ScreensaverYearRegex = Regex("""\b(19|20)\d{2}\b""")

private fun extractYear(text: String?): String? = text?.let { ScreensaverYearRegex.find(it)?.value }

private fun resolveScreensaverRating(meta: MetaPreview, details: NewLookDetails?): Pair<String?, Boolean> {
    val liveImdb = details?.imdbRating
        ?.takeIf { !it.isNaN() && !it.isInfinite() && it > 0.0 && it <= 10.0 }
        ?.let { String.format(Locale.US, "%.1f", it) }
    val metaHasRealImdb = meta.id.looksLikeImdbId() || meta.imdbId.looksLikeImdbId()
    val metaImdb = meta.imdbRating
        ?.takeIf { !it.isNaN() && !it.isInfinite() && it > 0f && it <= 10f && metaHasRealImdb }
        ?.let { String.format(Locale.US, "%.1f", it) }
    val imdb = liveImdb ?: metaImdb
    if (imdb != null) return imdb to true

    val fallback = details?.rating
        ?.takeIf { !it.isNaN() && !it.isInfinite() && it > 0.0 && it <= 10.0 }
        ?.let { String.format(Locale.US, "%.1f", it) }
        ?: meta.imdbRating
            ?.takeIf { !it.isNaN() && !it.isInfinite() && it > 0f && it <= 10f }
            ?.let { String.format(Locale.US, "%.1f", it) }
    return fallback to false
}

private fun String?.looksLikeImdbId(): Boolean {
    if (this.isNullOrBlank()) return false
    val cleaned = trim()
        .let { if (it.startsWith("imdb:", ignoreCase = true)) it.substring(5) else it }
        .substringBefore(':')
        .trim()
    return cleaned.startsWith("tt", ignoreCase = true) && cleaned.length > 2 && cleaned.drop(2).all { it.isDigit() }
}
