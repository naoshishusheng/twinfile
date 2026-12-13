package app.twinfile.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import android.view.HapticFeedbackConstants
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.twinfile.fs.FEntry
import app.twinfile.fs.SearchHit
import kotlin.math.abs

const val PARENT_KEY = "\u0000.."

/**
 * One file list. Gestures: tap opens (or toggles while selecting), long press opens the item
 * menu, and a sideways swipe on a row selects it — keep the finger down and move up or down
 * to paint more rows with the same state.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun PaneView(
    vm: MainViewModel,
    pane: PaneState,
    focused: Boolean,
    onLongPress: (FEntry) -> Unit,
    onOpenFile: (PaneState, FEntry) -> Unit,
    onSearchLongPress: (SearchHit) -> Unit = {},
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    val twin = LocalTwin.current
    val compact = vm.prefs.compact
    val rows = pane.visible
    val showParent = pane.path.isNotEmpty() && (vm.canGoUp(pane) || pane.filter.isNotEmpty())
    val shape = RoundedCornerShape(14.dp)
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val view = LocalView.current
    val enterPx = with(LocalDensity.current) { 56.dp.toPx() }

    Column(
        modifier
            .clip(shape)
            .background(if (focused) twin.paneFocused else twin.pane)
            .border(if (focused) 1.5.dp else 0.dp, if (focused) twin.paneBorder.copy(alpha = 0.55f) else twin.pane, shape)
            // Any touch inside a pane (rows, empty space, header, a scroll) makes it the active one.
            .pointerInput(pane.index) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    vm.focus = pane.index
                }
            }
    ) {
        if (showHeader) PaneHeader(vm.label(pane), pane, focused)
        PullToRefreshBox(isRefreshing = pane.manualRefreshing, onRefresh = { vm.refreshPane(pane) }, modifier = Modifier.fillMaxSize()) {
        if (pane.trashView) {
            TrashPaneContent(vm, pane, compact)
        } else if (pane.searchMode) {
            SearchPaneContent(vm, pane, focused, compact, onSearchLongPress, onOpenFile)
        } else {
        // Folder change: the new listing slides in from the side it came from and fades up.
        val slide = remember(pane) { Animatable(0f) }
        LaunchedEffect(pane.navTick) {
            if (pane.navTick == 0 || !vm.prefs.animateNav) return@LaunchedEffect
            slide.snapTo(pane.navDir.toFloat())
            slide.animateTo(0f, tween(240, easing = FastOutSlowInEasing))
        }
        val list = pane.listState
        val reserve = with(LocalDensity.current) { 56.dp.roundToPx() }
        LaunchedEffect(list, pane.pendingLocate) {
            val key = pane.pendingLocate ?: return@LaunchedEffect
            val info = snapshotFlow { list.layoutInfo }.first { layout -> layout.visibleItemsInfo.isNotEmpty() }
            val target = info.visibleItemsInfo.firstOrNull { it.key == key }
            if (target == null) { pane.pendingLocate = null; return@LaunchedEffect }
            val parentHeight = if (vm.prefs.stickyParent) info.visibleItemsInfo.firstOrNull { it.key == PARENT_KEY }?.size ?: 0 else 0
            val safeHeight = (info.viewportEndOffset - info.viewportStartOffset - parentHeight - reserve).coerceAtLeast(0)
            val count = safeHeight / target.size.coerceAtLeast(1)
            val before = when { count >= 5 -> 2; count >= 3 -> 1; else -> 0 }
            list.scrollToItem((target.index - before - if (parentHeight > 0) 1 else 0).coerceAtLeast(0))
            pane.pendingLocate = null
        }
        Box(Modifier.fillMaxSize()) {
            LazyColumn(
                state = pane.listState,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationX = slide.value * size.width * 0.18f
                        alpha = 1f - abs(slide.value) * 0.75f
                    }
                    .pointerInput(pane, rows, showParent) {
                        swipeSelect(pane.listState, touchSlop, enterPx,
                            selecting = { pane.selecting },
                            isSelected = { it in pane.selected },
                            onFocus = { vm.focus = pane.index },
                            onDrag = { key, dx -> pane.swipeKey = key; pane.swipeOffset = dx },
                            onEnter = { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) },
                            set = { key, on -> vm.select(pane, key, on) })
                    },
            ) {
                if (showParent) {
                    val parentContent: @Composable () -> Unit = {
                        Box(Modifier.fillMaxWidth().background(if (focused) twin.paneFocused else twin.pane)) {
                            ParentRow(compact) { vm.focus = pane.index; vm.up(pane) }
                        }
                    }
                    if (vm.prefs.stickyParent) stickyHeader(key = PARENT_KEY) { parentContent() }
                    else item(key = PARENT_KEY) { parentContent() }
                }
                items(rows, key = { it.pathName }) { e ->
                    FileRow(
                        vm, pane, e, compact,
                        selected = e.pathName in pane.selected,
                        swipeOffset = if (pane.swipeKey == e.pathName) pane.swipeOffset else 0f,
                        onClick = {
                            vm.focus = pane.index
                            when {
                                pane.selecting -> vm.toggle(pane, e.pathName)
                                e.isDir -> vm.enter(pane, e)
                                else -> onOpenFile(pane, e)
                            }
                        },
                        onLongClick = { vm.focus = pane.index; onLongPress(e) },
                    )
                }
                item(key = "\u0000end") { Spacer(Modifier.height(72.dp)) }
            }
            when {
                pane.loading && rows.isEmpty() -> CircularProgressIndicator(Modifier.align(Alignment.Center).padding(24.dp))
                pane.error != null -> Text(
                    pane.error!!, Modifier.align(Alignment.Center).padding(16.dp),
                    color = LocalTwin.current.error, textAlign = TextAlign.Center, fontSize = 13.sp,
                )
                rows.isEmpty() && !pane.loading -> PaneEmptyMessage(
                    if (pane.filter.isNotBlank()) "没有匹配「${pane.filter}」的文件或文件夹" else "空文件夹",
                    Modifier.align(Alignment.Center),
                )
            }
        }
        } // !pane.searchMode
        } // PullToRefreshBox
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SearchPaneContent(
    vm: MainViewModel,
    pane: PaneState,
    focused: Boolean,
    compact: Boolean,
    onLongPress: (SearchHit) -> Unit,
    onOpenFile: (PaneState, FEntry) -> Unit,
) {
    val twin = LocalTwin.current
    // Preserve the list's numeric scroll position (index + pixel offset), not the
    // identity of the first visible result. New matches may be inserted before the
    // viewport by sorting; following the same file would make the distance from the
    // top drift as those matches arrive.
    val listState = pane.searchListState

    val touchSlop = LocalViewConfiguration.current.touchSlop
    val view = LocalView.current
    val enterPx = with(LocalDensity.current) { 56.dp.toPx() }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().pointerInput(pane) {
                swipeSelect(
                    listState, touchSlop, enterPx,
                    selecting = { pane.searchSelected.isNotEmpty() },
                    isSelected = { indexKey ->
                        indexKey.toIntOrNull()?.let { pane.sortedSearchResults.getOrNull(it) }
                            ?.let { pane.searchKey(it) in pane.searchSelected } ?: false
                    },
                    onFocus = { vm.focus = pane.index },
                    onDrag = { indexKey, dx -> pane.swipeKey = indexKey; pane.swipeOffset = dx },
                    onEnter = { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) },
                    set = { indexKey, on ->
                        indexKey.toIntOrNull()?.let { pane.sortedSearchResults.getOrNull(it) }
                            ?.let { vm.selectSearchHit(pane, pane.searchKey(it), on) }
                    },
                )
            },
        ) {
            val parentContent: @Composable () -> Unit = {
                Box(Modifier.fillMaxWidth().background(if (focused) twin.paneFocused else twin.pane)) {
                    ParentRow(compact) { vm.focus = pane.index; vm.up(pane) }
                }
            }
            if (vm.prefs.stickyParent) stickyHeader(key = PARENT_KEY) { parentContent() }
            else item(key = PARENT_KEY) { parentContent() }
            if (pane.sortedSearchResults.isNotEmpty()) {
                // Positional keys deliberately preserve the list's absolute index/offset
                // when results are appended or re-sorted. Gesture selection resolves the
                // index to the current SearchHit, then stores its source-qualified identity.
                items(pane.sortedSearchResults.size, key = { it.toString() }) { index ->
                    val hit = pane.sortedSearchResults[index]
                    val hitKey = pane.searchKey(hit)
                    val gestureKey = index.toString()
                    SearchResultRow(
                        hit, compact = compact, selected = hitKey in pane.searchSelected,
                        swipeOffset = if (pane.swipeKey == gestureKey) pane.swipeOffset else 0f,
                        onClick = {
                            vm.focus = pane.index
                            if (pane.selecting) {
                                vm.selectSearchHit(pane, hitKey, hitKey !in pane.searchSelected)
                            } else if (hit.entry.isDir) {
                                vm.open(pane, hit.path, hit.source)
                            } else {
                                // Open the file using its real source/parent context without
                                // navigating the visible pane as a side effect.
                                val filePane = PaneState(pane.index, hit.source) { vm.prefs.showHidden }.apply {
                                    path = hit.parentPath
                                    raw = pane.sortedSearchResults
                                        .filter { it.source === hit.source && it.parentPath == hit.parentPath }
                                        .map { it.entry }
                                }
                                onOpenFile(filePane, hit.entry)
                            }
                        },
                        onLongClick = {
                            vm.focus = pane.index
                            onLongPress(hit)
                        },
                    )
                }
            }
            item(key = "\u0000search-end") { Spacer(Modifier.height(48.dp)) }
        }
        if (pane.sortedSearchResults.isEmpty() && !pane.searchLoading) {
            PaneEmptyMessage(
                when {
                    pane.recentView && pane.searchError != null -> "最近文件查询未能完成"
                    pane.searchError != null -> "搜索未能完成"
                    pane.searchFilter.isNotBlank() && pane.searchResults.isNotEmpty() -> "暂无匹配的文件或文件夹"
                    pane.recentView -> "最近文件记录为空"
                    pane.searchCancelled -> "搜索已中断，没有找到匹配的文件或文件夹"
                    else -> "没有找到匹配的文件或文件夹"
                },
                Modifier.align(Alignment.Center),
            )
        }
    }
}

@Composable
internal fun PaneEmptyMessage(message: String, modifier: Modifier = Modifier) {
    Text(message, modifier.padding(16.dp), color = LocalTwin.current.muted,
        fontSize = 13.sp, textAlign = TextAlign.Center)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SearchResultRow(
    hit: SearchHit,
    compact: Boolean,
    selected: Boolean,
    swipeOffset: Float,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    subtitle: String? = null,
    subtitlePrefixColor: Color? = null,
    subtitlePrefixLength: Int = 0,
) {
    val twin = LocalTwin.current
    val held = swipeOffset != 0f
    val shift by animateFloatAsState(
        if (held) swipeOffset else 0f,
        if (held) snap() else spring(
            dampingRatio = 0.6f,
            stiffness = 600f
        ),
        label = "swipe",
    )
    Row(
        Modifier.fillMaxWidth()
            .background(if (selected) twin.selection else androidx.compose.ui.graphics.Color.Transparent)
            .graphicsLayer { translationX = shift }
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 8.dp, vertical = if (compact) 4.dp else 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FileIcon(hit.source, hit.parentPath, hit.entry, if (compact) 30.dp else 38.dp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Text(
                hit.entry.name, fontSize = if (compact) 13.sp else 14.sp, lineHeight = 17.sp,
                maxLines = 2, overflow = TextOverflow.MiddleEllipsis,
                color = if (hit.hidden) twin.muted else MaterialTheme.colorScheme.onSurface,
            )
            val detail = subtitle ?: ((hit.recentTime?.let { Format.time(it, hit.source is app.twinfile.fs.LocalSource && !hit.entry.isLink) + " · " } ?: "") + hit.source.displayPath(hit.parentPath))
            Text(
                buildAnnotatedString {
                    val end = subtitlePrefixLength.coerceIn(0, detail.length)
                    if (subtitlePrefixColor != null && end > 0) {
                        withStyle(SpanStyle(color = subtitlePrefixColor)) { append(detail.substring(0, end)) }
                        append(detail.substring(end))
                    } else append(detail)
                }, fontSize = 11.sp, lineHeight = 14.sp,
                color = twin.muted, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        if (!hit.entry.isDir) {
            Text(Format.size(hit.entry.size), fontSize = 11.sp, color = twin.muted)
        }
    }
}

@Composable
private fun PaneHeader(label: String, pane: PaneState, focused: Boolean) {
    val twin = LocalTwin.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.width(3.dp).height(14.dp).clip(RoundedCornerShape(2.dp))
                .background(if (focused) twin.paneBorder else twin.muted.copy(alpha = 0.3f))
        )
        Spacer(Modifier.width(6.dp))
        Text(
            if (pane.trashView) "回收站" else if (pane.recentView) "最近文件" else label,
            fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (pane.recentView || pane.trashView) MaterialTheme.colorScheme.primary else if (focused) MaterialTheme.colorScheme.onSurface else twin.muted,
            modifier = Modifier.weight(1f),
        )
        when {
            pane.recentView || pane.trashView -> if (pane.searchFilter.isNotBlank()) Text("筛选", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
            pane.searchMode && pane.searchFilter.isNotBlank() -> Text("搜索筛选", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
            pane.searchMode -> Text("搜索", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
            pane.filter.isNotBlank() -> Text("筛选", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ParentRow(compact: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().combinedClickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = if (compact) 5.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ParentIcon(if (compact) 30.dp else 38.dp)
        Spacer(Modifier.width(8.dp))
        Text("..", fontSize = 15.sp)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileRow(
    vm: MainViewModel,
    pane: PaneState,
    e: FEntry,
    compact: Boolean,
    selected: Boolean,
    swipeOffset: Float,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val twin = LocalTwin.current
    // 用来驱动高亮刷新，必须保留
    val highlightTick = pane.highlightTick
    val isHighlighted = e.pathName in pane.highlightSet

    // Follows the finger while a sideways drag is about to start selection, then springs back.
    val held = pane.swipeKey == e.pathName
    val shift by animateFloatAsState(
        if (held) swipeOffset else 0f,
        if (held) snap() else spring(dampingRatio = 0.6f, stiffness = 600f),
        label = "swipe",
    )
    // A located entry glows once and fades back.
    val glow = remember(e.pathName) { Animatable(0f) }
    LaunchedEffect(highlightTick, isHighlighted) {
        if (isHighlighted) {
            glow.snapTo(1f)
            kotlinx.coroutines.delay(500)
            glow.animateTo(0f, tween(1200))
        } else glow.snapTo(0f)
    }
    if (!isHighlighted && pane.flash == e.pathName) LaunchedEffect(pane.flashTick) {
        glow.snapTo(1f)
        kotlinx.coroutines.delay(500)
        glow.animateTo(0f, tween(1200))
        if (pane.flash == e.pathName) pane.flash = null
    }

    val textColor = when {
        isHighlighted -> twin.success
        e.hidden -> twin.muted
        else -> MaterialTheme.colorScheme.onSurface
    }

    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) twin.selection else twin.paneBorder.copy(alpha = 0.22f * glow.value))
            .graphicsLayer { translationX = shift }
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 8.dp, vertical = if (compact) 4.dp else 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FileIcon(pane.source, pane.path, e, if (compact) 30.dp else 38.dp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Text(
                e.name, fontSize = if (compact) 13.sp else 14.sp, lineHeight = 17.sp,
                maxLines = 2, overflow = TextOverflow.MiddleEllipsis,
                color = textColor,
            )
            if (!compact || !e.isDir) {
                val meta = if (e.isDir) Format.time(e.mtime, pane.source is app.twinfile.fs.LocalSource && !e.isLink)
                else Format.time(e.mtime, pane.source is app.twinfile.fs.LocalSource && !e.isLink).replace(' ', Typography.nbsp) + "  " + Format.size(e.size).replace(' ', Typography.nbsp)
                Text(meta, fontSize = 11.sp, lineHeight = 14.sp, color = twin.muted, maxLines = 2)
            }
        }
    }
}

/**
 * Sideways drag on a row toggles it; moving vertically afterwards applies the same state to
 * every row the finger crosses. Vertical drags are left to the list's own scrolling.
 */
internal suspend fun androidx.compose.ui.input.pointer.PointerInputScope.swipeSelect(
    list: LazyListState,
    slop: Float,
    enterPx: Float,
    selecting: () -> Boolean,
    isSelected: (String) -> Boolean,
    onFocus: () -> Unit,
    onDrag: (String?, Float) -> Unit,
    onEnter: () -> Unit,
    set: (String, Boolean) -> Unit,
) {
    fun keyAt(y: Float): Pair<Int, String>? {
        val layout = list.layoutInfo
        val contentY = y + layout.viewportStartOffset
        val hits = layout.visibleItemsInfo.filter { contentY >= it.offset && contentY < it.offset + it.size }
        // A pinned parent can overlap a scrolling row; never select through it.
        if (hits.any { (it.key as? String)?.startsWith("\u0000") == true }) return null
        val item = hits.firstOrNull() ?: return null
        val key = when (val raw = item.key) {
            is String -> raw
            is Int -> raw.toString()
            else -> return null
        }
        if (key.startsWith("\u0000")) return null
        return item.index to key
    }
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val start = keyAt(down.position.y) ?: return@awaitEachGesture
        var dx = 0f
        var dy = 0f
        var dragging = false // row follows the finger before selection mode starts
        var painting = false
        var mode = true
        var lastIndex = start.first
        try {
            while (true) {
                val ev = awaitPointerEvent(PointerEventPass.Initial)
                val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                if (!ch.pressed) break
                if (!dragging && !painting && ch.isConsumed) break
                if (!painting) {
                    val d = ch.positionChange()
                    dx += d.x
                    dy += d.y
                    if (!dragging) {
                        if (abs(dy) > slop && abs(dy) > abs(dx)) break // a scroll: not ours
                        if (abs(dx) > slop * 1.5f && abs(dx) > abs(dy) * 1.5f) {
                            if (selecting()) {
                                // Already selecting: toggle right away, no transition.
                                painting = true
                                onFocus()
                                mode = !isSelected(start.second)
                                set(start.second, mode)
                            } else dragging = true
                        }
                    }
                    if (dragging && !painting) {
                        ch.consume()
                        // Rubber band past the threshold.
                        val over = (abs(dx) - enterPx).coerceAtLeast(0f)
                        val shown = (abs(dx).coerceAtMost(enterPx) + over * 0.3f) * kotlin.math.sign(dx)
                        onDrag(start.second, shown)
                        if (abs(dx) >= enterPx) {
                            onEnter()
                            painting = true
                            onFocus()
                            mode = true
                            set(start.second, true)
                            onDrag(null, 0f)
                        }
                    }
                }
                if (painting) {
                    ch.consume()
                    val hit = keyAt(ch.position.y)
                    if (hit != null && hit.first != lastIndex) {
                        // Fill rows skipped by a fast move.
                        val range = if (hit.first > lastIndex) (lastIndex + 1)..hit.first else hit.first until lastIndex
                        for (info in list.layoutInfo.visibleItemsInfo) {
                            val k = info.key as? String ?: continue
                            if (info.index in range && !k.startsWith("\u0000")) set(k, mode)
                        }
                        lastIndex = hit.first
                    }
                }
            }
        } finally {
            onDrag(null, 0f)
        }
    }
}
