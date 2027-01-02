package com.nuvio.tv.ui.newlook.screensaver

import android.text.format.DateFormat
import android.view.KeyEvent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.nuvio.tv.R
import com.nuvio.tv.core.home.FeaturedTag
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

private const val DEFAULT_IDLE_TIMEOUT_MS = 3L * 60L * 1000L
private const val PREWARM_LEAD_MS = 25_000L
private const val SLIDE_ROTATION_MS = 20_000L
private const val DOTS_COUNT = 5

enum class ScreensaverKeyCommand {
    FOCUS_LEFT,
    FOCUS_RIGHT,
    PREV_SLIDE,
    NEXT_SLIDE,
    ACTIVATE_FOCUSED
}

class IdleScreensaverController(
    internal val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS
) {
    private val _isActive = MutableStateFlow(false)
    val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

    private val _isSuppressed = MutableStateFlow(false)
    val isSuppressed: StateFlow<Boolean> = _isSuppressed.asStateFlow()

    private val _isPlaybackActive = MutableStateFlow(false)
    val isPlaybackActive: StateFlow<Boolean> = _isPlaybackActive.asStateFlow()

    private val _isInBackground = MutableStateFlow(false)
    val isInBackground: StateFlow<Boolean> = _isInBackground.asStateFlow()

    private val _interactionEpoch = MutableStateFlow(0L)
    val interactionEpoch: StateFlow<Long> = _interactionEpoch.asStateFlow()

    private val _keyCommands = MutableSharedFlow<ScreensaverKeyCommand>(extraBufferCapacity = 16)
    val keyCommands: SharedFlow<ScreensaverKeyCommand> = _keyCommands.asSharedFlow()

    @Volatile
    private var hasVisibleSlide = false

    @Volatile
    private var backDownSeenWhileVisible = false

    @Volatile
    private var centerDownSeenWhileVisible = false

    var onOpenDetails: ((itemId: String, itemType: String) -> Unit)? = null

    fun setSuppressed(suppressed: Boolean) {
        _isSuppressed.value = suppressed
        if (suppressed) {
            dismiss()
        }
    }

    fun setPlaybackActive(active: Boolean) {
        _isPlaybackActive.value = active
        if (active) {
            dismiss()
        }
    }

    fun markInteraction() {
        _isInBackground.value = false
        _interactionEpoch.value += 1L
        // Intentionally does NOT dismiss when active: D-pad keys inside the screensaver trigger onUserInteraction().
    }

    fun onBackground() {
        _isInBackground.value = true
        dismiss()
    }

    fun activate() {
        if (_isSuppressed.value || _isPlaybackActive.value || _isInBackground.value) return
        backDownSeenWhileVisible = false
        centerDownSeenWhileVisible = false
        _isActive.value = true
    }

    fun dismiss() {
        _isActive.value = false
        hasVisibleSlide = false
        backDownSeenWhileVisible = false
        centerDownSeenWhileVisible = false
        _interactionEpoch.value += 1L
    }

    internal fun setHasVisibleSlide(visible: Boolean) {
        hasVisibleSlide = visible
    }

    internal fun requestOpenDetails(itemId: String, itemType: String) {
        dismiss()
        onOpenDetails?.invoke(itemId, itemType)
    }

    fun shouldConsumeKeyEvent(event: KeyEvent): Boolean {
        if (!_isActive.value || !hasVisibleSlide) return false

        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_SLEEP,
            KeyEvent.KEYCODE_WAKEUP -> return false

            KeyEvent.KEYCODE_BACK -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    backDownSeenWhileVisible = true
                } else if (event.action == KeyEvent.ACTION_UP && backDownSeenWhileVisible) {
                    backDownSeenWhileVisible = false
                    dismiss()
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    _keyCommands.tryEmit(ScreensaverKeyCommand.FOCUS_LEFT)
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    _keyCommands.tryEmit(ScreensaverKeyCommand.FOCUS_RIGHT)
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_CHANNEL_UP,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    _keyCommands.tryEmit(ScreensaverKeyCommand.PREV_SLIDE)
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_CHANNEL_DOWN,
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    _keyCommands.tryEmit(ScreensaverKeyCommand.NEXT_SLIDE)
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    centerDownSeenWhileVisible = true
                } else if (event.action == KeyEvent.ACTION_UP && centerDownSeenWhileVisible) {
                    centerDownSeenWhileVisible = false
                    _keyCommands.tryEmit(ScreensaverKeyCommand.ACTIVATE_FOCUSED)
                }
                return true
            }

            else -> return true
        }
    }
}

@Composable
fun IdleScreensaverHost(
    controller: IdleScreensaverController,
    content: @Composable () -> Unit
) {
    val viewModel: IdleScreensaverViewModel = hiltViewModel()
    val uiState by viewModel.uiState.collectAsState()
    val isActive by controller.isActive.collectAsState()
    val isSuppressed by controller.isSuppressed.collectAsState()
    val isPlaybackActive by controller.isPlaybackActive.collectAsState()
    val isInBackground by controller.isInBackground.collectAsState()
    val interactionEpoch by controller.interactionEpoch.collectAsState()

    val currentSlide = uiState.currentSlide
    val showOverlay = isActive && currentSlide != null

    LaunchedEffect(showOverlay) {
        controller.setHasVisibleSlide(showOverlay)
    }

    // Prevent Google TV Ambient Mode from launching on top of Nuvio's active screensaver.
    val hostView = LocalView.current
    DisposableEffect(showOverlay, hostView) {
        if (showOverlay) {
            val previousKeepScreenOn = hostView.keepScreenOn
            hostView.keepScreenOn = true
            onDispose {
                hostView.keepScreenOn = previousKeepScreenOn
            }
        } else {
            onDispose {}
        }
    }

    // Idle timer: pre-warm and verify family-friendly slides just before activation.
    LaunchedEffect(interactionEpoch, isSuppressed, isPlaybackActive, isInBackground, isActive) {
        if (isActive || isSuppressed || isPlaybackActive || isInBackground) return@LaunchedEffect
        val prewarmDelay = (controller.idleTimeoutMs - PREWARM_LEAD_MS).coerceAtLeast(0L)
        delay(prewarmDelay)
        viewModel.prewarm()
        delay(controller.idleTimeoutMs - prewarmDelay)
        controller.activate()
    }

    LaunchedEffect(isActive) {
        if (isActive) {
            viewModel.onActivated()
        }
    }

    LaunchedEffect(controller, viewModel) {
        controller.keyCommands.collect { command ->
            val current = viewModel.uiState.value
            when (command) {
                ScreensaverKeyCommand.FOCUS_LEFT -> viewModel.focusLeft()
                ScreensaverKeyCommand.FOCUS_RIGHT -> viewModel.focusRight()
                ScreensaverKeyCommand.PREV_SLIDE -> viewModel.prevSlide()
                ScreensaverKeyCommand.NEXT_SLIDE -> viewModel.nextSlide(fromAutoTimer = false)
                ScreensaverKeyCommand.ACTIVATE_FOCUSED -> {
                    val slide = current.currentSlide ?: return@collect
                    when (current.focusedButton) {
                        ScreensaverButton.VIEW_DETAILS ->
                            controller.requestOpenDetails(slide.item.id, slide.item.apiType)
                        ScreensaverButton.WATCHLIST ->
                            viewModel.toggleWatchlist()
                    }
                }
            }
        }
    }

    // 20s auto-rotation, reset whenever the user navigates or clicks a button.
    LaunchedEffect(showOverlay, currentSlide?.key, uiState.interactionNonce) {
        if (!showOverlay) return@LaunchedEffect
        delay(SLIDE_ROTATION_MS)
        viewModel.nextSlide(fromAutoTimer = true)
    }

    // Preload upcoming slide artwork so transitions never flash black.
    val context = LocalContext.current
    val nextSlide = uiState.nextSlide
    LaunchedEffect(showOverlay, nextSlide?.key) {
        if (!showOverlay || nextSlide == null) return@LaunchedEffect
        val loader = SingletonImageLoader.get(context)
        loader.enqueue(ImageRequest.Builder(context).data(nextSlide.backdropUrl).build())
        nextSlide.logoUrl?.let { logo ->
            loader.enqueue(ImageRequest.Builder(context).data(logo).build())
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        content()

        AnimatedVisibility(
            visible = showOverlay,
            enter = fadeIn(tween(durationMillis = 700)),
            exit = fadeOut(tween(durationMillis = 350))
        ) {
            currentSlide?.let { slide ->
                ScreensaverOverlay(
                    slide = slide,
                    slideIndex = uiState.currentIndex,
                    totalSlides = uiState.slides.size,
                    focusedButton = uiState.focusedButton,
                    inWatchlist = uiState.inWatchlist,
                    watchlistPending = uiState.watchlistPending,
                    watchlistNotice = uiState.watchlistNotice
                )
            }
        }
    }
}

@Composable
private fun ScreensaverOverlay(
    slide: ScreensaverSlide,
    slideIndex: Int,
    totalSlides: Int,
    focusedButton: ScreensaverButton,
    inWatchlist: Boolean,
    watchlistPending: Boolean,
    watchlistNotice: String?
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // Crossfading full-bleed Ken Burns backdrop
        AnimatedContent(
            targetState = slide,
            transitionSpec = {
                fadeIn(tween(1_100)) togetherWith fadeOut(tween(1_100))
            },
            contentKey = { it.key },
            label = "screensaverBackdrop"
        ) { activeSlide ->
            KenBurnsBackdrop(
                imageUrl = activeSlide.backdropUrl,
                motionSeed = slideIndex,
                modifier = Modifier.fillMaxSize()
            )
        }

        // Smooth edge scrims for clock and lower-left readability
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.0f to Color.Black.copy(alpha = 0.42f),
                        0.22f to Color.Transparent,
                        0.52f to Color.Black.copy(alpha = 0.18f),
                        0.82f to Color.Black.copy(alpha = 0.78f),
                        1.0f to Color.Black.copy(alpha = 0.92f)
                    )
                )
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        0.0f to Color.Black.copy(alpha = 0.80f),
                        0.46f to Color.Black.copy(alpha = 0.34f),
                        0.72f to Color.Transparent
                    )
                )
        )

        // Top-right clock & date
        ScreensaverClock(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 36.dp, end = 48.dp)
        )

        // Lower-left featured info stack + action bar
        AnimatedContent(
            targetState = slide,
            transitionSpec = {
                fadeIn(tween(650)) togetherWith fadeOut(tween(350))
            },
            contentKey = { it.key },
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 52.dp, bottom = 46.dp, end = 180.dp),
            label = "screensaverInfo"
        ) { activeSlide ->
            Column(
                modifier = Modifier.widthIn(max = 640.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                activeSlide.tag?.let { tag ->
                    FeaturedTagPill(tag = tag, season = activeSlide.tagSeason)
                }

                TitleOrClearlogo(
                    title = activeSlide.item.name,
                    logoUrl = activeSlide.logoUrl,
                    slideKey = activeSlide.key
                )

                MetadataRow(slide = activeSlide)

                activeSlide.synopsis?.let { synopsis ->
                    Text(
                        text = synopsis,
                        color = Color.White.copy(alpha = 0.80f),
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 560.dp)
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))

                ActionBar(
                    focusedButton = focusedButton,
                    inWatchlist = inWatchlist,
                    watchlistPending = watchlistPending,
                    watchlistNotice = watchlistNotice
                )
            }
        }

        // Bottom-right pagination dots (capped cleanly to 5 visible dots)
        if (totalSlides > 1) {
            PaginationDots(
                activeDot = slideIndex % DOTS_COUNT,
                dotCount = minOf(totalSlides, DOTS_COUNT),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 52.dp, bottom = 58.dp)
            )
        }
    }
}

@Composable
private fun KenBurnsBackdrop(
    imageUrl: String,
    motionSeed: Int,
    modifier: Modifier = Modifier
) {
    val progress = remember(imageUrl) { Animatable(0f) }
    LaunchedEffect(imageUrl) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = SLIDE_ROTATION_MS.toInt() + 1_500, easing = LinearEasing)
        )
    }

    val zoomIn = motionSeed % 2 == 0
    val driftRight = (motionSeed / 2) % 2 == 0

    AsyncImage(
        model = ImageRequest.Builder(LocalContext.current)
            .data(imageUrl)
            .build(),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier.graphicsLayer {
            val t = progress.value
            val scale = if (zoomIn) 1.0f + 0.08f * t else 1.08f - 0.08f * t
            val driftX = (if (driftRight) 1f else -1f) * (t - 0.5f) * 34f
            val driftY = (if (zoomIn) -1f else 1f) * (t - 0.5f) * 14f
            scaleX = scale
            scaleY = scale
            translationX = driftX
            translationY = driftY
        }
    )
}

@Composable
private fun ScreensaverClock(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var now by remember { mutableStateOf(LocalDateTime.now()) }

    LaunchedEffect(Unit) {
        while (true) {
            now = LocalDateTime.now()
            val millisUntilNextMinute = ((60 - now.second) * 1000L - now.nano / 1_000_000L).coerceAtLeast(250L)
            delay(millisUntilNextMinute)
        }
    }

    val is24Hour = remember(context) { DateFormat.is24HourFormat(context) }
    val timeText = remember(now, is24Hour) {
        val pattern = if (is24Hour) "HH:mm" else "h:mm"
        now.format(DateTimeFormatter.ofPattern(pattern, Locale.getDefault()))
    }
    val dateText = remember(now) {
        now.format(DateTimeFormatter.ofPattern("EEE, d MMM", Locale.getDefault()))
            .uppercase(Locale.getDefault())
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.End
    ) {
        Text(
            text = timeText,
            color = Color.White.copy(alpha = 0.96f),
            fontSize = 46.sp,
            fontWeight = FontWeight.Light,
            letterSpacing = (-1).sp
        )
        Box(
            modifier = Modifier
                .padding(vertical = 4.dp)
                .width(72.dp)
                .height(1.dp)
                .background(Color.White.copy(alpha = 0.28f))
        )
        Text(
            text = dateText,
            color = Color.White.copy(alpha = 0.72f),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 1.6.sp
        )
    }
}

@Composable
private fun FeaturedTagPill(
    tag: FeaturedTag,
    season: Int?
) {
    val (label, dotColor) = when (tag) {
        FeaturedTag.COMING_SOON -> (season?.let { "COMING SOON · S$it" } ?: "COMING SOON") to Color(0xFF818CF8)
        FeaturedTag.NEW_EPISODES -> "NEW EPISODES" to Color(0xFF22D3EE)
        FeaturedTag.NEW_RELEASE -> "NEW RELEASE" to Color(0xFF34D399)
        FeaturedTag.TOP_10 -> "TOP 10" to Color(0xFFFBBF24)
        FeaturedTag.AIRING_NOW -> "AIRING NOW" to Color(0xFF38BDF8)
        FeaturedTag.HIGHLY_RATED -> "HIGHLY RATED" to Color(0xFFF5C518)
        FeaturedTag.TRENDING -> "TRENDING" to Color(0xFFE2E8F0)
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0xFF0E1116).copy(alpha = 0.72f))
            .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(50))
            .padding(horizontal = 13.dp, vertical = 6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.94f),
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.3.sp
        )
    }
}

@Composable
private fun TitleOrClearlogo(
    title: String,
    logoUrl: String?,
    slideKey: String
) {
    var logoFailed by remember(slideKey) { mutableStateOf(false) }

    if (!logoUrl.isNullOrBlank() && !logoFailed) {
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current)
                .data(logoUrl)
                .build(),
            contentDescription = title,
            contentScale = ContentScale.Fit,
            alignment = Alignment.CenterStart,
            onError = { logoFailed = true },
            modifier = Modifier
                .heightIn(max = 88.dp)
                .widthIn(max = 460.dp)
        )
    } else {
        Text(
            text = title,
            color = Color.White,
            fontSize = 40.sp,
            lineHeight = 44.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = (-0.6).sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun MetadataRow(slide: ScreensaverSlide) {
    val typeLabel = if (
        slide.item.apiType.equals("series", ignoreCase = true) ||
        slide.item.apiType.equals("tv", ignoreCase = true)
    ) "Show" else "Movie"

    val parts = buildList {
        add(typeLabel)
        slide.genres.forEach { add(it) }
        slide.year?.let { add(it) }
        slide.runtimeOrSeasons?.let { add(it) }
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        slide.rating?.let { rating ->
            RatingBadge(rating = rating)
            Text(
                text = "•",
                color = Color.White.copy(alpha = 0.45f),
                fontSize = 13.sp
            )
        }
        Text(
            text = parts.joinToString("  •  "),
            color = Color.White.copy(alpha = 0.86f),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun RatingBadge(rating: ScreensaverRating) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val (rawRes, widthDp, heightDp) = when (rating.source) {
        RatingSource.IMDB -> Triple(R.raw.imdb_logo_2016, 36.dp, 18.dp)
        RatingSource.TMDB -> Triple(R.raw.mdblist_tmdb, 24.dp, 19.dp)
    }
    val widthPx = with(density) { widthDp.roundToPx() }
    val heightPx = with(density) { heightDp.roundToPx() }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context)
                .data(rawRes)
                .size(widthPx, heightPx)
                .build(),
            contentDescription = if (rating.source == RatingSource.IMDB) "IMDb" else "TMDB",
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(width = widthDp, height = heightDp)
        )
        Text(
            text = rating.scoreText,
            color = Color.White,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun ActionBar(
    focusedButton: ScreensaverButton,
    inWatchlist: Boolean,
    watchlistPending: Boolean,
    watchlistNotice: String?
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            ScreensaverPillButton(
                label = "View Details",
                icon = Icons.Default.PlayArrow,
                focused = focusedButton == ScreensaverButton.VIEW_DETAILS
            )

            val watchlistLabel = when {
                watchlistPending -> "Updating…"
                inWatchlist -> "In watchlist"
                else -> "Watchlist"
            }
            ScreensaverPillButton(
                label = watchlistLabel,
                icon = if (inWatchlist) Icons.Default.Check else Icons.Default.Add,
                focused = focusedButton == ScreensaverButton.WATCHLIST
            )

            if (!watchlistNotice.isNullOrBlank()) {
                Text(
                    text = watchlistNotice,
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Text(
            text = "◄ ► Switch  •  ▲ ▼ Browse  •  OK Select  •  Back Close",
            color = Color.White.copy(alpha = 0.44f),
            fontSize = 11.sp,
            letterSpacing = 0.4.sp
        )
    }
}

@Composable
private fun ScreensaverPillButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    focused: Boolean
) {
    val bgColor by animateColorAsState(
        targetValue = if (focused) Color.White else Color(0xFF14181F).copy(alpha = 0.74f),
        animationSpec = tween(160),
        label = "pillBg"
    )
    val contentColor by animateColorAsState(
        targetValue = if (focused) Color(0xFF0D0F12) else Color.White.copy(alpha = 0.92f),
        animationSpec = tween(160),
        label = "pillFg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (focused) Color.White else Color.White.copy(alpha = 0.24f),
        animationSpec = tween(160),
        label = "pillBorder"
    )

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(bgColor)
            .border(1.2.dp, borderColor, RoundedCornerShape(50))
            .padding(horizontal = 22.dp, vertical = 11.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(18.dp)
        )
        Text(
            text = label,
            color = contentColor,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun PaginationDots(
    activeDot: Int,
    dotCount: Int,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        repeat(dotCount) { index ->
            val selected = index == activeDot
            Box(
                modifier = Modifier
                    .height(6.dp)
                    .width(if (selected) 22.dp else 6.dp)
                    .clip(CircleShape)
                    .background(if (selected) Color.White else Color.White.copy(alpha = 0.34f))
            )
        }
    }
}
