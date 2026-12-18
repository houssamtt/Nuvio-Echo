package com.nuvio.tv.ui.screens.collection

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.nuvio.tv.R
import com.nuvio.tv.core.player.BetaFeatures
import com.nuvio.tv.domain.model.CollectionFolder
import com.nuvio.tv.domain.model.FolderViewMode
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.newlook.glassSurface
import com.nuvio.tv.ui.newlook.home.AmbientPageWash
import com.nuvio.tv.ui.newlook.home.Artwork
import com.nuvio.tv.ui.newlook.home.DetailsLine
import com.nuvio.tv.ui.newlook.home.LocalNewLookCardRadius
import com.nuvio.tv.ui.newlook.home.NewLookCard
import com.nuvio.tv.ui.newlook.home.NewLookDimens
import com.nuvio.tv.ui.newlook.home.PinToStart
import com.nuvio.tv.ui.newlook.home.PosterCard
import com.nuvio.tv.ui.newlook.home.SkeletonCard
import com.nuvio.tv.ui.newlook.home.WatchedMark
import com.nuvio.tv.ui.screens.browse.BrowseInfoPanel
import com.nuvio.tv.ui.screens.browse.BrowsePill
import com.nuvio.tv.ui.screens.home.HeroBackdropState
import com.nuvio.tv.ui.screens.home.key
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.contentTextDirection
import com.nuvio.tv.ui.util.localizedContentType
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The folder's sides: rows start here, as Home's do beside its sidebar, and the header lines up with them. */
private val FolderStart = 48.dp
private val FolderEnd = 40.dp
private val FolderTop = 20.dp
/** Fixed top Follow-Layout panel height (folder title, focused logo/title, details, and synopsis). */
private val FolderHeaderHeight = 236.dp
/** Load the next page once focus is this close to a row's end. */
private const val LOAD_MORE_AHEAD = 6

/**
 * A collection folder in the new look: rows mode shows a pinned Follow-Layout synopsis header for the focused
 * title above scrollable rows (with explicit D-pad row stepping), while tabs mode shows a tab per source over a
 * poster grid with the focused title's details beside it.
 */
@Composable
fun FolderDetailScreen(
    viewModel: FolderDetailViewModel = hiltViewModel(),
    onNavigateToDetail: (String, String, String) -> Unit,
    onWatchNow: (String, String, String) -> Unit = onNavigateToDetail,
    onBack: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val folder = uiState.folder

    if (uiState.isLoading) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }
        return
    }
    if (folder == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.folder_detail_not_found), color = NuvioTheme.colors.TextSecondary)
        }
        return
    }

    val isItemWatched: (MetaPreview) -> Boolean = remember(uiState.movieWatchedStatus) {
        { item -> uiState.movieWatchedStatus[com.nuvio.tv.ui.screens.home.homeItemStatusKey(item.id, item.apiType)] == true }
    }
    val dims = remember(uiState.posterCardCornerRadiusDp) {
        NewLookDimens.of(cornerRadiusDp = uiState.posterCardCornerRadiusDp)
    }
    val open: (MetaPreview, String) -> Unit = { item, addon ->
        HeroBackdropState.update(item.backdropUrl)
        onNavigateToDetail(item.id, item.apiType, addon)
    }

    var washUrl by remember { mutableStateOf<String?>(null) }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(NuvioTheme.colors.Background)
    ) {
        AmbientPageWash(url = washUrl, modifier = Modifier.fillMaxSize())
        CompositionLocalProvider(LocalNewLookCardRadius provides dims.cardRadius) {
            if (uiState.viewMode == FolderViewMode.TABBED_GRID) {
                FolderTabs(
                    uiState = uiState,
                    folder = folder,
                    viewModel = viewModel,
                    dims = dims,
                    isItemWatched = isItemWatched,
                    onWash = { washUrl = it },
                    onOpen = open
                )
            } else {
                FolderRows(
                    uiState = uiState,
                    folder = folder,
                    viewModel = viewModel,
                    dims = dims,
                    isItemWatched = isItemWatched,
                    onWash = { washUrl = it },
                    onOpen = open
                )
            }
        }
    }

    val posterOptionsState by viewModel.posterOptions.state.collectAsStateWithLifecycle()
    com.nuvio.tv.ui.components.posteroptions.PosterOptionsHost(
        state = posterOptionsState,
        controller = viewModel.posterOptions,
        onNavigateToDetail = { id, type, addonBaseUrl -> onNavigateToDetail(id, type, addonBaseUrl) }
    )
}

// ---------------------------------------------------------------------------------------------
// Rows (Follow Layout: pinned top synopsis header + scrollable rows with deterministic D-pad)
// ---------------------------------------------------------------------------------------------

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderRows(
    uiState: FolderDetailUiState,
    folder: CollectionFolder,
    viewModel: FolderDetailViewModel,
    dims: NewLookDimens,
    isItemWatched: (MetaPreview) -> Boolean,
    onWash: (String?) -> Unit,
    onOpen: (MetaPreview, String) -> Unit
) {
    val context = LocalContext.current
    val focusState by viewModel.rowsFocus.collectAsStateWithLifecycle()
    val openDelayMs = remember { BetaFeatures.settings(context).posterOpenDelayMs.toLong() }
    val scope = rememberCoroutineScope()

    // One row per source; a source that came back empty is left out.
    val rows = uiState.tabs.filter { tab ->
        !tab.isAllTab && (tab.isLoading || tab.error != null || tab.catalogRow?.items?.isNotEmpty() == true)
    }

    fun rowKeyFor(index: Int, tab: FolderTab): String =
        tab.catalogRow?.key() ?: "row_${index}_${tab.label}"

    fun isRowFocusable(tab: FolderTab): Boolean =
        (tab.catalogRow?.items?.isNotEmpty() == true) || tab.isLoading

    var focusedItem by remember { mutableStateOf<MetaPreview?>(null) }
    val activeItem = focusedItem ?: rows.firstNotNullOfOrNull { it.catalogRow?.items?.firstOrNull() }
    LaunchedEffect(activeItem?.backdropUrl) { onWash(activeItem?.backdropUrl) }

    val itemRequesters = remember { HashMap<String, FocusRequester>() }
    fun requester(rowKey: String, index: Int) = itemRequesters.getOrPut("$rowKey#$index") { FocusRequester() }

    val columnState = rememberLazyListState(
        initialFirstVisibleItemIndex = focusState.pageIndex.coerceAtLeast(0),
        initialFirstVisibleItemScrollOffset = 0
    )
    val rowStates = remember { HashMap<String, LazyListState>() }
    var currentRowIndex by remember { mutableIntStateOf(0) }
    var navJob by remember { mutableStateOf<Job?>(null) }

    fun findReachableRow(from: Int, step: Int): Int? {
        var idx = from + step
        while (idx in rows.indices) {
            if (isRowFocusable(rows[idx])) return idx
            idx += step
        }
        return null
    }

    fun moveToRow(step: Int) {
        val targetRowIndex = findReachableRow(currentRowIndex, step) ?: return
        val targetTab = rows[targetRowIndex]
        val targetRowKey = rowKeyFor(targetRowIndex, targetTab)
        val targetItems = targetTab.catalogRow?.items.orEmpty()
        val targetListState = rowStates[targetRowKey]
        val targetItemIndex = if (targetItems.isEmpty()) {
            0
        } else {
            val candidate = targetListState?.firstVisibleItemIndex ?: focusState.rowStarts[targetRowKey] ?: 0
            candidate.coerceIn(0, targetItems.lastIndex)
        }

        currentRowIndex = targetRowIndex
        targetItems.getOrNull(targetItemIndex)?.let { focusedItem = it }

        navJob?.cancel()
        navJob = scope.launch {
            columnState.animateScrollToItem(targetRowIndex)
            repeat(20) {
                withFrameNanos { }
                if (runCatching { requester(targetRowKey, targetItemIndex).requestFocus() }.getOrDefault(false)) {
                    return@launch
                }
            }
            if (targetItemIndex != 0) {
                targetListState?.scrollToItem(0)
                repeat(10) {
                    withFrameNanos { }
                    if (runCatching { requester(targetRowKey, 0).requestFocus() }.getOrDefault(false)) {
                        return@launch
                    }
                }
            }
        }
    }

    // Opening: focus the first card (or the saved card when returning from a title's details page).
    val savedRowKey = focusState.rowKey
    val firstFocusableIdx = rows.indexOfFirst { isRowFocusable(it) }
    val firstRowKey = if (firstFocusableIdx >= 0) rowKeyFor(firstFocusableIdx, rows[firstFocusableIdx]) else null
    var didInitialFocus by remember { mutableStateOf(false) }

    LaunchedEffect(rows.size, firstRowKey, savedRowKey) {
        if (didInitialFocus || rows.isEmpty()) return@LaunchedEffect
        if (savedRowKey != null) {
            val savedRowIdx = rows.indices.firstOrNull { idx -> rowKeyFor(idx, rows[idx]) == savedRowKey }
            if (savedRowIdx != null) {
                currentRowIndex = savedRowIdx
                columnState.scrollToItem(savedRowIdx)
            }
        } else if (firstFocusableIdx >= 0) {
            currentRowIndex = firstFocusableIdx
        }
        repeat(40) {
            withFrameNanos { }
            val target = when {
                savedRowKey != null -> requester(savedRowKey, focusState.itemIndex.coerceAtLeast(0))
                firstRowKey != null -> requester(firstRowKey, 0)
                else -> null
            }
            if (target != null && runCatching { target.requestFocus() }.getOrDefault(false)) {
                didInitialFocus = true
                return@LaunchedEffect
            }
        }
        if (firstRowKey != null && runCatching { requester(firstRowKey, 0).requestFocus() }.getOrDefault(false)) {
            didInitialFocus = true
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        FolderFocusHeader(
            folder = folder,
            collectionTitle = uiState.collectionTitle,
            item = activeItem,
            modifier = Modifier.fillMaxWidth().height(FolderHeaderHeight)
        )
        CompositionLocalProvider(LocalBringIntoViewSpec provides NoBringIntoView) {
            LazyColumn(
                state = columnState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(top = 4.dp, bottom = 180.dp)
            ) {
                rows.forEachIndexed { rowIndex, tab ->
                    val catalogRow = tab.catalogRow
                    val rowKey = rowKeyFor(rowIndex, tab)
                    item(key = "row_$rowKey", contentType = "row") {
                        val listState = rowStates.getOrPut(rowKey) {
                            val start = if (focusState.rowKey == rowKey) focusState.itemIndex else focusState.rowStarts[rowKey] ?: 0
                            LazyListState(firstVisibleItemIndex = start.coerceAtLeast(0))
                        }
                        FolderRow(
                            title = rowTitle(tab, uiState.catalogTypeSuffixEnabled, context),
                            tab = tab,
                            rowKey = rowKey,
                            dims = dims,
                            openDelayMs = openDelayMs,
                            listState = listState,
                            requester = ::requester,
                            isItemWatched = isItemWatched,
                            onRowFocused = { currentRowIndex = rowIndex },
                            onMoveRow = ::moveToRow,
                            onFocused = { index, item ->
                                currentRowIndex = rowIndex
                                focusedItem = item
                                scope.launch {
                                    if (columnState.firstVisibleItemIndex != rowIndex || columnState.firstVisibleItemScrollOffset != 0) {
                                        columnState.animateScrollToItem(rowIndex)
                                    }
                                }
                                viewModel.onItemFocused(item)
                                viewModel.saveRowsFocus(
                                    FolderRowsFocus(
                                        rowKey = rowKey,
                                        itemIndex = index,
                                        pageIndex = rowIndex,
                                        pageOffset = 0,
                                        rowStarts = rowStates.mapValues { it.value.firstVisibleItemIndex }
                                    )
                                )
                                val row = tab.catalogRow
                                if (row != null && row.hasMore && !row.isLoading && index >= row.items.size - LOAD_MORE_AHEAD) {
                                    viewModel.loadMoreForCatalog(row.catalogId, row.addonId, row.apiType)
                                }
                            },
                            onClick = { item -> onOpen(item, catalogRow?.addonBaseUrl.orEmpty()) },
                            onLongClick = { item -> viewModel.posterOptions.show(item, catalogRow?.addonBaseUrl.orEmpty()) }
                        )
                    }
                }
            }
        }
    }
}

/** Fixed top panel displaying the focused title's backdrop, logo/name, details, and synopsis. */
@Composable
private fun FolderFocusHeader(
    folder: CollectionFolder,
    collectionTitle: String,
    item: MetaPreview?,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    Box(modifier = modifier) {
        val backdrop = item?.backdropUrl
        if (!backdrop.isNullOrBlank()) {
            AsyncImage(
                model = backdrop,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .fillMaxWidth(0.68f)
                    .fillMaxHeight()
                    .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                    .drawWithContent {
                        drawContent()
                        drawRect(
                            brush = Brush.horizontalGradient(
                                0f to Color.Transparent,
                                0.42f to Color.Black.copy(alpha = 0.58f),
                                1f to Color.Black.copy(alpha = 0.68f)
                            ),
                            blendMode = BlendMode.DstIn
                        )
                        drawRect(
                            brush = Brush.verticalGradient(
                                0f to Color.Black,
                                0.65f to Color.Black,
                                1f to Color.Transparent
                            ),
                            blendMode = BlendMode.DstIn
                        )
                    }
            )
        }

        Column(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth(0.64f)
                .fillMaxHeight()
                .padding(start = FolderStart, end = 24.dp, top = FolderTop, bottom = 12.dp)
        ) {
            FolderTitle(folder = folder, collectionTitle = collectionTitle)
            if (item != null) {
                Spacer(modifier = Modifier.height(10.dp))
                var logoFailed by remember(item.logo) { mutableStateOf(false) }
                if (!item.logo.isNullOrBlank() && !logoFailed) {
                    AsyncImage(
                        model = item.logo,
                        contentDescription = item.name,
                        contentScale = ContentScale.Fit,
                        alignment = Alignment.CenterStart,
                        onError = { logoFailed = true },
                        modifier = Modifier
                            .height(46.dp)
                            .widthIn(max = 300.dp)
                    )
                } else {
                    Text(
                        text = item.name,
                        style = androidx.compose.ui.text.TextStyle(textDirection = item.name.contentTextDirection()),
                        color = Color.White,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                DetailsLine(
                    type = localizedContentType(context, item.apiType),
                    genres = item.genres,
                    year = item.releaseInfo,
                    runtime = item.runtime,
                    rating = item.imdbRating?.takeIf { it > 0f }?.let { String.format(java.util.Locale.US, "%.1f", it) },
                    ratingIsImdb = true
                )
                val synopsis = item.description?.trim().orEmpty()
                if (synopsis.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = synopsis,
                        style = androidx.compose.ui.text.TextStyle(textDirection = synopsis.contentTextDirection()),
                        color = Color.White.copy(alpha = 0.84f),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/** Vertical scrolling is driven explicitly by row navigation; horizontal focus moves never drag the column. */
@OptIn(ExperimentalFoundationApi::class)
private val NoBringIntoView = object : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = 0f
}

/**
 * One source row: its name, then posters that open out after the expand delay while focused.
 * Vertical D-pad presses delegate to [onMoveRow] so every row is reachable even when off-screen.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderRow(
    title: String,
    tab: FolderTab,
    rowKey: String,
    dims: NewLookDimens,
    openDelayMs: Long,
    listState: LazyListState,
    requester: (String, Int) -> FocusRequester,
    isItemWatched: (MetaPreview) -> Boolean,
    onRowFocused: () -> Unit,
    onMoveRow: (Int) -> Unit,
    onFocused: (Int, MetaPreview) -> Unit,
    onClick: (MetaPreview) -> Unit,
    onLongClick: (MetaPreview) -> Unit
) {
    var focusedIndex by remember { mutableStateOf<Int?>(null) }
    var openIndex by remember { mutableStateOf<Int?>(null) }
    var focusedSkeleton by remember { mutableStateOf(false) }

    LaunchedEffect(focusedIndex) {
        openIndex = null
        val index = focusedIndex ?: return@LaunchedEffect
        if (openDelayMs < 0) return@LaunchedEffect
        if (openDelayMs > 0) delay(openDelayMs)
        openIndex = index
    }

    val titles = tab.catalogRow?.items.orEmpty()
    LaunchedEffect(titles.isNotEmpty()) {
        if (focusedSkeleton && titles.isNotEmpty()) {
            repeat(8) {
                withFrameNanos { }
                if (runCatching { requester(rowKey, 0).requestFocus() }.getOrDefault(false)) {
                    focusedSkeleton = false
                    return@LaunchedEffect
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 18.dp)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionDown -> {
                        onMoveRow(1)
                        true
                    }
                    Key.DirectionUp -> {
                        onMoveRow(-1)
                        true
                    }
                    else -> false
                }
            }
    ) {
        Text(
            text = title,
            color = Color.White,
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = FolderStart, end = FolderEnd, bottom = 10.dp)
        )
        val startPx = with(LocalDensity.current) { FolderStart.toPx() }
        val stepPx = with(LocalDensity.current) { (dims.posterWidth + dims.gap).toPx() }
        CompositionLocalProvider(LocalBringIntoViewSpec provides remember(startPx, stepPx) { PinToStart(startPx, stepPx) }) {
            LazyRow(
                state = listState,
                modifier = Modifier.fillMaxWidth().height(dims.posterHeight),
                contentPadding = PaddingValues(start = FolderStart, end = FolderEnd),
                horizontalArrangement = Arrangement.spacedBy(dims.gap)
            ) {
                when {
                    tab.isLoading && titles.isEmpty() -> items(6) { index ->
                        SkeletonCard(
                            width = dims.posterWidth,
                            height = dims.posterHeight,
                            onFocusChanged = { focused ->
                                if (focused) {
                                    focusedSkeleton = true
                                    onRowFocused()
                                }
                            },
                            modifier = if (index == 0) Modifier.focusRequester(requester(rowKey, 0)) else Modifier
                        )
                    }
                    tab.error != null && titles.isEmpty() -> item {
                        Box(modifier = Modifier.height(dims.posterHeight), contentAlignment = Alignment.CenterStart) {
                            Text(text = tab.error, color = NuvioTheme.colors.TextSecondary, fontSize = 14.sp)
                        }
                    }
                    else -> itemsIndexed(titles, key = { index, item -> "${item.id}_$index" }) { index, item ->
                        PosterCard(
                            poster = item.poster,
                            posterFallback = item.rawPosterUrl,
                            backdrop = item.background ?: item.landscapePoster,
                            logo = item.logo,
                            title = item.name,
                            watched = isItemWatched(item),
                            open = openIndex == index && focusedIndex == index,
                            dims = dims,
                            onClick = { onClick(item) },
                            onLongClick = { onLongClick(item) },
                            onFocusChanged = { focused ->
                                if (focused) {
                                    focusedSkeleton = false
                                    focusedIndex = index
                                    onFocused(index, item)
                                } else if (focusedIndex == index) {
                                    focusedIndex = null
                                }
                            },
                            modifier = Modifier.focusRequester(requester(rowKey, index))
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Tabs
// ---------------------------------------------------------------------------------------------

/**
 * Tabbed: the folder's name over the focused title's details on the left; on the right a tab per source (and All,
 * when the collection has it) in a glass capsule, over a grid of that source's posters in Home's cards.
 */
@Composable
private fun FolderTabs(
    uiState: FolderDetailUiState,
    folder: CollectionFolder,
    viewModel: FolderDetailViewModel,
    dims: NewLookDimens,
    isItemWatched: (MetaPreview) -> Boolean,
    onWash: (String?) -> Unit,
    onOpen: (MetaPreview, String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tabs = uiState.tabs
    val selected = uiState.selectedTabIndex.coerceIn(0, (tabs.size - 1).coerceAtLeast(0))
    val tab = tabs.getOrNull(selected)
    val titles = tab?.catalogRow?.items.orEmpty()

    val tabRequesters = remember(tabs.size) { List(tabs.size) { FocusRequester() } }
    val itemRequesters = remember(selected) { HashMap<Int, FocusRequester>() }
    fun requester(index: Int) = itemRequesters.getOrPut(index) { FocusRequester() }
    val restoreIndex = viewModel.tabFocusIndex[selected] ?: 0
    val gridState = rememberLazyGridState(initialFirstVisibleItemIndex = restoreIndex)
    var gridHasFocus by remember { mutableStateOf(false) }
    var focusedArt by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(focusedArt, titles.firstOrNull()?.id) { onWash(focusedArt ?: titles.firstOrNull()?.backdropUrl) }

    // Another tab: its grid starts where it was left (the top for one not visited yet).
    var shownTab by remember { mutableIntStateOf(selected) }
    LaunchedEffect(selected) {
        if (shownTab != selected) {
            shownTab = selected
            gridState.scrollToItem(viewModel.tabFocusIndex[selected] ?: 0)
        }
    }

    // Opening, or back from a title: the poster last focused in this tab (the tab itself while it loads).
    LaunchedEffect(Unit) {
        repeat(40) {
            withFrameNanos { }
            val target = itemRequesters[restoreIndex] ?: tabRequesters.getOrNull(selected)
            if (target != null && runCatching { target.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }

    // Back from the grid goes to the tabs first, then leaves.
    BackHandler(enabled = gridHasFocus && tabs.size > 1) {
        runCatching { tabRequesters.getOrNull(selected)?.requestFocus() }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val panelWidth = 230.dp
        val gap = 24.dp
        val gridWidth = maxWidth - FolderStart - panelWidth - gap - FolderEnd
        val columns = ((gridWidth + dims.gap) / (dims.posterWidth + dims.gap)).toInt().coerceAtLeast(3)
        val cardWidth = (gridWidth - dims.gap * (columns - 1)) / columns
        Row(modifier = Modifier.fillMaxSize().padding(start = FolderStart, end = FolderEnd, top = FolderTop)) {
            Column(modifier = Modifier.width(panelWidth).fillMaxHeight()) {
                FolderTitle(folder = folder, collectionTitle = uiState.collectionTitle, modifier = Modifier.padding(bottom = 4.dp))
                BrowseInfoPanel(
                    details = viewModel.focusedDetails.details,
                    modifier = Modifier.padding(bottom = 24.dp).fillMaxHeight()
                )
            }
            Spacer(modifier = Modifier.width(gap))
            Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                if (tabs.size > 1) {
                    Row(
                        modifier = Modifier
                            .widthIn(max = gridWidth)
                            .glassSurface(RoundedCornerShape(18.dp), glints = false, shadow = false)
                            .padding(3.dp)
                            .horizontalScroll(rememberScrollState())
                            .focusRestorer(tabRequesters.getOrNull(selected) ?: FocusRequester.Default),
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        tabs.forEachIndexed { index, t ->
                            BrowsePill(
                                text = if (t.isAllTab) stringResource(R.string.collections_tab_all) else rowTitle(t, uiState.catalogTypeSuffixEnabled, context),
                                selected = index == selected,
                                outlined = false,
                                modifier = Modifier.focusRequester(tabRequesters[index]),
                                // Resting on a tab shows it, as a TV tab row does.
                                onFocused = {
                                    focusedArt = null
                                    viewModel.selectTab(index)
                                },
                                onClick = {
                                    viewModel.tabFocusIndex[index] = 0
                                    scope.launch {
                                        gridState.scrollToItem(0)
                                        withFrameNanos { }
                                        runCatching { requester(0).requestFocus() }
                                    }
                                }
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(14.dp))
                }
                when {
                    tab == null -> Unit
                    tab.isLoading && titles.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }
                    tab.error != null && titles.isEmpty() -> Text(text = tab.error, color = NuvioTheme.colors.TextSecondary, fontSize = 14.sp)
                    else -> LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Fixed(columns),
                        modifier = Modifier
                            .fillMaxSize()
                            .onFocusChanged { gridHasFocus = it.hasFocus }
                            .focusRestorer(requester(viewModel.tabFocusIndex[selected] ?: 0)),
                        contentPadding = PaddingValues(top = 4.dp, bottom = 48.dp),
                        horizontalArrangement = Arrangement.spacedBy(dims.gap),
                        verticalArrangement = Arrangement.spacedBy(dims.gap + 4.dp)
                    ) {
                        items(titles.size, key = { index -> "${titles[index].id}_$index" }) { index ->
                            val item = titles[index]
                            FolderGridCard(
                                item = item,
                                width = cardWidth,
                                watched = isItemWatched(item),
                                modifier = Modifier.focusRequester(requester(index)),
                                onClick = { onOpen(item, tab.catalogRow?.addonBaseUrl.orEmpty()) },
                                onLongClick = { viewModel.posterOptions.show(item, tab.catalogRow?.addonBaseUrl.orEmpty()) },
                                onFocused = {
                                    viewModel.tabFocusIndex[selected] = index
                                    focusedArt = item.backdropUrl
                                    viewModel.focusedDetails.onFocused(item)
                                    viewModel.onItemFocused(item)
                                    val row = tab.catalogRow
                                    if (row != null && row.hasMore && !row.isLoading && index >= titles.size - columns * 2) {
                                        viewModel.loadMoreItems(selected)
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

/** A poster in the tabbed grid: Home's card, without opening out (a grid has no room for it). */
@Composable
private fun FolderGridCard(
    item: MetaPreview,
    width: Dp,
    watched: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onFocused: () -> Unit
) {
    NewLookCard(
        width = width,
        height = width * 1.5f,
        onClick = onClick,
        onLongClick = onLongClick,
        onFocusChanged = { if (it) onFocused() },
        modifier = modifier,
        depth = com.nuvio.tv.domain.model.CardDepthSurface.POSTERS
    ) {
        Artwork(item.poster ?: item.backdropUrl, Modifier.fillMaxSize(), fallbackTitle = item.name, fallbackUrl = item.rawPosterUrl)
        if (watched) WatchedMark(Modifier.align(Alignment.TopEnd).padding(8.dp))
    }
}

// ---------------------------------------------------------------------------------------------
// Shared
// ---------------------------------------------------------------------------------------------

/** The folder's cover (image or emoji) and name, with the collection it belongs to above it. */
@Composable
private fun FolderTitle(folder: CollectionFolder, collectionTitle: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (!folder.coverImageUrl.isNullOrBlank()) {
            AsyncImage(
                model = folder.coverImageUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(34.dp).clip(RoundedCornerShape(8.dp))
            )
            Spacer(modifier = Modifier.width(12.dp))
        } else if (!folder.coverEmoji.isNullOrBlank()) {
            Text(text = folder.coverEmoji, fontSize = 26.sp)
            Spacer(modifier = Modifier.width(12.dp))
        }
        Column {
            if (collectionTitle.isNotBlank()) {
                Text(
                    text = collectionTitle.uppercase(),
                    color = Color.White.copy(alpha = 0.55f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.6.sp,
                    maxLines = 1
                )
            }
            Text(
                text = folder.title,
                style = androidx.compose.ui.text.TextStyle(textDirection = folder.title.contentTextDirection()),
                color = Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** A source's name, with its type when the collection shows types. */
private fun rowTitle(tab: FolderTab, typeSuffix: Boolean, context: android.content.Context): String {
    val type = localizedContentType(context, tab.rawType)
    return if (typeSuffix && tab.label != tab.typeLabel && type.isNotEmpty()) "${tab.label} · $type" else tab.label
}
