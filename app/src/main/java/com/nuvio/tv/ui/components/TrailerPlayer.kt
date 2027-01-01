package com.nuvio.tv.ui.components

import android.util.Log
import android.view.LayoutInflater
import android.view.TextureView
import android.view.View
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.nuvio.tv.R
import com.nuvio.tv.core.player.LetterboxDetector
import com.nuvio.tv.core.player.LetterboxSampler
import com.nuvio.tv.core.player.LetterboxTracker
import com.nuvio.tv.core.player.LocalTrailerPlayerPool
import com.nuvio.tv.core.player.TrailerPlayerPool
import com.nuvio.tv.data.trailer.YoutubeChunkedDataSourceFactory
import kotlinx.coroutines.delay

private const val TAG = "TrailerPlayer"

/**
 * Caps automatic fill + burned-in letterbox zoom so 4:3 shows and 2.39:1 trailers aren't aggressively cropped:
 * - 1.20f fills 16:9, 1.85:1, 2.00:1, and 1.43:1–1.50:1 edge-to-edge and leaves thin pure-black bars on 4:3 / 2.39:1.
 * - Raise to 1.28f if you want 4:3 shows completely edge-to-edge (~10.6% trimmed top and bottom).
 * - Lower to 1.0f for zero zoom (original frame over solid black).
 */
private const val MAX_AUTO_FILL_ZOOM = 1.20f

/** How a trailer's URLs are loaded. */
internal enum class TrailerSourcePlan {
    /** One URL with everything in it (HLS or a progressive file): loaded as it is. */
    SINGLE_URL,
    /** Separate video and audio files, sound off: the video alone, read in chunks. */
    CHUNKED_VIDEO_ONLY,
    /** Separate video and audio files, sound on: both read in chunks and played together. */
    CHUNKED_VIDEO_AND_AUDIO
}

/**
 * Separate YouTube video and audio files always go through [YoutubeChunkedDataSourceFactory]: YouTube throttles or
 * drops a read of a whole adaptive file, so without the chunks the video never buffers enough to start. Losing
 * that for the video when Trailer sound was off (the default) once stopped muted trailers playing.
 */
internal fun trailerSourcePlan(audioUrl: String?, muted: Boolean): TrailerSourcePlan = when {
    audioUrl.isNullOrBlank() -> TrailerSourcePlan.SINGLE_URL
    muted -> TrailerSourcePlan.CHUNKED_VIDEO_ONLY
    else -> TrailerSourcePlan.CHUNKED_VIDEO_AND_AUDIO
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun ExoPlayer.loadTrailer(videoUrl: String, audioUrl: String?, muted: Boolean) {
    val plan = trailerSourcePlan(audioUrl, muted)
    if (plan == TrailerSourcePlan.SINGLE_URL) {
        setMediaItem(MediaItem.fromUri(videoUrl))
        return
    }
    val factory = DefaultMediaSourceFactory(YoutubeChunkedDataSourceFactory())
    val video = factory.createMediaSource(MediaItem.fromUri(videoUrl))
    setMediaSource(
        if (plan == TrailerSourcePlan.CHUNKED_VIDEO_ONLY) video
        else MergingMediaSource(video, factory.createMediaSource(MediaItem.fromUri(audioUrl!!)))
    )
}

/** The new look's "Trailers on a video layer" switch, for the callers that pass it as [TrailerPlayer]'s surfaceView. */
val LocalTrailerVideoLayer = androidx.compose.runtime.staticCompositionLocalOf { false }

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun TrailerPlayer(
    trailerUrl: String?,
    trailerAudioUrl: String? = null,
    isPlaying: Boolean,
    isPaused: Boolean = false,
    onEnded: () -> Unit,
    onFirstFrameRendered: () -> Unit = {},
    muted: Boolean = false,
    seekRequestToken: Int = 0,
    seekDeltaMs: Long = 0L,
    onProgressChanged: (positionMs: Long, durationMs: Long) -> Unit = { _, _ -> },
    onRemoteKey: (keyCode: Int, action: Int, repeatCount: Int) -> Boolean = { _, _, _ -> false },
    cropToFill: Boolean = false,
    overscanZoom: Float = 1f,
    autoCropLetterbox: Boolean = false,
    modifier: Modifier = Modifier,
    enter: EnterTransition = fadeIn(animationSpec = tween(800)),
    exit: ExitTransition = fadeOut(animationSpec = tween(500)),
    trailerPlayerPool: TrailerPlayerPool? = null,
    /** False keeps the video view out of D-pad focus (the new look's hero and cards keep focus themselves). */
    focusable: Boolean = true,
    /**
     * Video on its own layer (SurfaceView) instead of a TextureView, so a playing trailer doesn't make the app redraw
     * the window on every video frame. It can't fade (alpha would turn the hole it punches into a black box) or be
     * sampled for letterboxing, so it shows at once and the caller covers it with its backdrop until
     * [onFirstFrameRendered]. Corners still follow the parent's clip, as the hole is drawn through it.
     */
    surfaceView: Boolean = false
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val activityLifecycleOwner = remember(context) { context as? androidx.lifecycle.LifecycleOwner ?: lifecycleOwner }
    val currentIsPlaying by rememberUpdatedState(isPlaying)
    val currentTrailerUrl by rememberUpdatedState(trailerUrl)
    val currentTrailerAudioUrl by rememberUpdatedState(trailerAudioUrl)
    val currentOnEnded by rememberUpdatedState(onEnded)
    val currentOnFirstFrameRendered by rememberUpdatedState(onFirstFrameRendered)
    val currentOnProgressChanged by rememberUpdatedState(onProgressChanged)
    val currentOnRemoteKey by rememberUpdatedState(onRemoteKey)
    val currentMuted by rememberUpdatedState(muted)
    // autoCropLetterbox already removes burned-in black bars dynamically on TextureView;
    // skipping the legacy 1.35f overscanZoom stops normal 16:9 trailers from losing ~26% of the frame.
    val zoomScale = if (cropToFill && !autoCropLetterbox) overscanZoom.coerceAtLeast(1f) else 1f
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    // Keep these unkeyed so the listener inside DisposableEffect never writes to a stale state delegate
    // when the pooled ExoPlayer instance is reused across trailerUrl changes.
    var videoAspectRatio by remember { mutableFloatStateOf(0f) }
    var hasRenderedFirstFrame by remember { mutableStateOf(false) }
    val containerAspectRatio = if (containerSize.width > 0 && containerSize.height > 0) {
        containerSize.width.toFloat() / containerSize.height.toFloat()
    } else {
        0f
    }
    val fillScale = if (cropToFill && !surfaceView && videoAspectRatio > 0f && containerAspectRatio > 0f) {
        maxOf(videoAspectRatio / containerAspectRatio, containerAspectRatio / videoAspectRatio)
    } else {
        1f
    }
    val playerAlphaState = animateFloatAsState(
        targetValue = if (isPlaying && hasRenderedFirstFrame) 1f else 0f,
        animationSpec = tween(durationMillis = 300),
        label = "trailerFirstFrameAlpha"
    )
    val playerViewRef = remember { mutableStateOf<PlayerView?>(null) }
    var letterboxZoom by remember(trailerUrl) { mutableFloatStateOf(1f) }
    val letterboxZoomState = animateFloatAsState(
        targetValue = if (autoCropLetterbox) letterboxZoom else 1f,
        animationSpec = tween(durationMillis = 400),
        label = "trailerLetterboxZoom"
    )
    val totalScale = when {
        surfaceView || !cropToFill -> 1f
        autoCropLetterbox -> (fillScale * letterboxZoomState.value).coerceIn(1f, MAX_AUTO_FILL_ZOOM)
        else -> (fillScale * zoomScale).coerceAtLeast(1f)
    }
    val currentTotalScale by rememberUpdatedState(totalScale)

    // Resolve pool: explicit parameter > CompositionLocal
    val resolvedPool = trailerPlayerPool ?: LocalTrailerPlayerPool.current

    // Use the shared pool instance instead of creating a new ExoPlayer per focus.
    // The pool keeps one ExoPlayer alive across poster focus changes, eliminating
    // the expensive create/teardown cycle that was the app-launch bottleneck.
    val trailerPlayer = remember(trailerUrl, resolvedPool) {
        if (trailerUrl != null) {
            resolvedPool?.acquire()
        } else {
            null
        }
    }

    // Configure player settings when acquired
    LaunchedEffect(trailerPlayer, muted) {
        val player = trailerPlayer ?: return@LaunchedEffect
        player.volume = if (muted) 0f else 1f
        player.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
    }

    LaunchedEffect(isPlaying, trailerUrl, trailerAudioUrl, muted, trailerPlayer) {
        val player = trailerPlayer ?: return@LaunchedEffect
        player.volume = if (muted) 0f else 1f
        // Muted means no audio at all: the audio renderer stays off, so no AudioTrack is opened, and a separate
        // audio stream isn't fetched. The pool's player is shared, so this is set again on every start.
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, muted)
            .build()
        if (isPlaying && trailerUrl != null) {
            hasRenderedFirstFrame = false
            videoAspectRatio = 0f
            player.loadTrailer(trailerUrl, trailerAudioUrl, muted)
            player.prepare()
            player.playWhenReady = true
        } else {
            hasRenderedFirstFrame = false
            videoAspectRatio = 0f
            player.playWhenReady = false
            // Defer heavy stop and clear until focus settling/collapse has finished
            delay(150)
            if (!isPlaying) {
                player.stop()
                player.clearMediaItems()
            }
        }
    }

    LaunchedEffect(autoCropLetterbox, hasRenderedFirstFrame, trailerPlayer, trailerUrl) {
        letterboxZoom = 1f
        if (!autoCropLetterbox || !hasRenderedFirstFrame || surfaceView) return@LaunchedEffect
        val player = trailerPlayer ?: return@LaunchedEffect
        val tracker = LetterboxTracker()
        val sampler = LetterboxSampler()
        try {
            while (true) {
                delay(LetterboxDetector.SAMPLE_INTERVAL_MS)
                if (LetterboxDetector.isSampleWindowOver(player.currentPosition, player.duration)) break
                if (!player.isPlaying) continue
                val textureView = playerViewRef.value?.videoSurfaceView as? TextureView ?: continue
                val bar = sampler.sample(textureView) ?: continue
                letterboxZoom = tracker.onSample(bar) ?: continue
                break
            }
        } finally {
            sampler.release()
        }
    }

    LaunchedEffect(isPaused, trailerPlayer) {
        val player = trailerPlayer ?: return@LaunchedEffect
        if (!isPlaying) return@LaunchedEffect
        player.playWhenReady = !isPaused
    }

    LaunchedEffect(seekRequestToken, seekDeltaMs, trailerPlayer) {
        val player = trailerPlayer ?: return@LaunchedEffect
        if (seekRequestToken <= 0) return@LaunchedEffect
        val duration = player.duration.takeIf { it > 0 } ?: 0L
        val current = player.currentPosition
        val target = (current + seekDeltaMs).coerceIn(0L, duration.coerceAtLeast(0L))
        player.seekTo(target)
    }

    LaunchedEffect(trailerPlayer, isPlaying) {
        val player = trailerPlayer ?: return@LaunchedEffect
        while (isPlaying) {
            val position = player.currentPosition.coerceAtLeast(0L)
            val duration = player.duration.takeIf { it > 0 } ?: 0L
            currentOnProgressChanged(position, duration)
            delay(250)
        }
        currentOnProgressChanged(0L, 0L)
    }

    DisposableEffect(activityLifecycleOwner, trailerPlayer) {
        val player = trailerPlayer ?: return@DisposableEffect onDispose {}
        fun applyVideoSize(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                val ratio = (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                if (ratio.isFinite() && ratio > 0f) {
                    videoAspectRatio = ratio
                }
            }
        }
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    currentOnEnded()
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                applyVideoSize(videoSize)
            }

            override fun onRenderedFirstFrame() {
                applyVideoSize(player.videoSize)
                hasRenderedFirstFrame = true
                currentOnFirstFrameRendered()
            }

            // Without this a trailer that fails just never shows; the code says why (no URL is logged).
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                Log.w(TAG, "Trailer playback failed: ${error.errorCodeName} (videoLayer=$surfaceView, muted=$currentMuted)")
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    if (currentIsPlaying && !currentTrailerUrl.isNullOrBlank()) {
                        if (player.currentMediaItem == null) {
                            player.loadTrailer(currentTrailerUrl!!, currentTrailerAudioUrl, currentMuted)
                            player.prepare()
                        }
                        player.playWhenReady = true
                    }
                }
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP -> {
                    player.playWhenReady = false
                    player.pause()
                    player.stop()
                    player.clearMediaItems()
                }
                // Do NOT release on destroy — the pool owns the lifecycle.
                else -> Unit
            }
        }
        player.addListener(listener)
        activityLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            runCatching { activityLifecycleOwner.lifecycle.removeObserver(observer) }
            runCatching { player.removeListener(listener) }
            // Only stop — never release. The pool manages the ExoPlayer lifecycle.
            resolvedPool?.stop()
        }
    }

    if (trailerPlayer != null) {
        val videoView: @Composable () -> Unit = {
            // Keep exo_content_frame fitted inside PlayerView so neither TextureView nor SurfaceView
            // overflows past card bounds (which causes horizontal shifting on narrower Highlight cards).
            // Solid black fills any pillarbox/letterbox margins so the card thumbnail never peeks through.
            val targetResizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            AndroidView(
                factory = { ctx ->
                    (LayoutInflater.from(ctx).inflate(if (surfaceView) R.layout.trailer_player_surface_view else R.layout.trailer_player_view, null) as PlayerView).apply {
                        playerViewRef.value = this
                        player = trailerPlayer
                        isFocusable = focusable
                        isFocusableInTouchMode = focusable
                        setBackgroundColor(android.graphics.Color.BLACK)
                        setShutterBackgroundColor(android.graphics.Color.BLACK)
                        setOnKeyListener { _, keyCode, event ->
                            currentOnRemoteKey(keyCode, event.action, event.repeatCount)
                        }
                        keepScreenOn = true
                        resizeMode = targetResizeMode
                        if (surfaceView) {
                            setEnableComposeSurfaceSyncWorkaround(true)
                        }
                    }
                },
                update = { view ->
                    // Re-attach player in case it was reclaimed after yield
                    if (view.player !== trailerPlayer) {
                        view.player = trailerPlayer
                    }
                    view.resizeMode = targetResizeMode
                    val contentFrame = view.videoSurfaceView?.parent as? AspectRatioFrameLayout
                    // Apply uniform center zoom natively on AspectRatioFrameLayout rather than Compose
                    // graphicsLayer so it scales reliably on TextureView across Android TV GPUs.
                    val scale = totalScale
                    if (contentFrame != null) {
                        if (contentFrame.width > 0 && contentFrame.height > 0) {
                            contentFrame.pivotX = contentFrame.width / 2f
                            contentFrame.pivotY = contentFrame.height / 2f
                        }
                        contentFrame.scaleX = scale
                        contentFrame.scaleY = scale
                    }
                    val layoutKey = Pair(videoAspectRatio, containerSize)
                    if (videoAspectRatio > 0f && view.tag != layoutKey) {
                        view.tag = layoutKey
                        contentFrame?.setAspectRatio(videoAspectRatio)
                        // Force an immediate re-measure/layout so Compose's AndroidView doesn't swallow
                        // AspectRatioFrameLayout's requestLayout() after the video dimensions arrive.
                        view.post {
                            if (view.isAttachedToWindow && view.width > 0 && view.height > 0) {
                                view.measure(
                                    View.MeasureSpec.makeMeasureSpec(view.width, View.MeasureSpec.EXACTLY),
                                    View.MeasureSpec.makeMeasureSpec(view.height, View.MeasureSpec.EXACTLY)
                                )
                                view.layout(view.left, view.top, view.right, view.bottom)
                                val postFrame = view.videoSurfaceView?.parent as? AspectRatioFrameLayout
                                if (postFrame != null && postFrame.width > 0 && postFrame.height > 0) {
                                    postFrame.pivotX = postFrame.width / 2f
                                    postFrame.pivotY = postFrame.height / 2f
                                    postFrame.scaleX = currentTotalScale
                                    postFrame.scaleY = currentTotalScale
                                }
                            }
                        }
                    } else if (videoAspectRatio == 0f) {
                        view.tag = null
                    }
                },
                onRelease = { view ->
                    playerViewRef.value = null
                    (view.videoSurfaceView?.parent as? AspectRatioFrameLayout)?.apply {
                        scaleX = 1f
                        scaleY = 1f
                    }
                    view.tag = null
                    view.player = null
                    view.keepScreenOn = false
                },
                modifier = modifier
                    .onSizeChanged { containerSize = it }
                    .clipToBounds()
                    .graphicsLayer {
                        if (!surfaceView) alpha = playerAlphaState.value
                    }
            )
        }
        // Keyed on the layer: the view type is fixed when it's inflated, so a change of setting (or the settings
        // loading after the first frame) builds a new view instead of leaving a SurfaceView treated as a TextureView.
        androidx.compose.runtime.key(surfaceView) {
            if (surfaceView) {
                if (isPlaying) videoView()
            } else {
                AnimatedVisibility(
                    visible = isPlaying,
                    enter = enter,
                    exit = exit
                ) {
                    videoView()
                }
            }
        }
    }
}
