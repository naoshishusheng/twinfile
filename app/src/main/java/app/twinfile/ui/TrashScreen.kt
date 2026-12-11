package app.twinfile.ui

import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Close
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.twinfile.fs.FEntry
import app.twinfile.fs.SearchHit
import app.twinfile.fs.Paths
import app.twinfile.fs.Volumes
import app.twinfile.ops.Ops
import app.twinfile.ops.Trash
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking

enum class TrashSort(val label: String) { DELETED("删除时间"), NAME("名称"), DATE("修改时间"), SIZE("大小"), TYPE("类型") }
internal fun Trash.Item.key() = trashDir.path + "/" + id

private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 86_400_000L

private fun Trash.Item.cleanAt(days: Int): Long = deletedAt + days * DAY_MS

private fun remainingLabel(ms: Long, detailed: Boolean): String = when {
    ms <= 0 -> "即将自动清理"
    ms >= DAY_MS -> if (detailed) "${ms / DAY_MS} 天 ${ms % DAY_MS / HOUR_MS} 小时" else "${ms / DAY_MS} 天后清理"
    ms >= HOUR_MS -> if (detailed) "${ms / HOUR_MS} 小时 ${ms % HOUR_MS / 60_000L} 分钟" else "${ms / HOUR_MS} 小时后清理"
    !detailed -> "不足 1 小时后清理"
    ms >= 60_000L -> "${ms / 60_000L} 分钟"
    else -> "不足 1 分钟"
}

private fun Trash.Item.timeDetails(days: Int, now: Long): String = buildString {
    append("删除时间：${Format.fullTime(deletedAt)}")
    if (days > 0) {
        val deadline = cleanAt(days)
        append("\n预计清理时间：${Format.fullTime(deadline)}")
        append("\n剩余时间：${remainingLabel(deadline - now, true)}")
    }
}

internal class TrashUiState {
    var now by mutableStateOf(System.currentTimeMillis())
    var records by mutableStateOf(emptyList<Trash.Item>())
    var menu by mutableStateOf(emptyList<Trash.Item>())
    var restore by mutableStateOf<List<Trash.Item>?>(null)
    var picked by mutableStateOf(emptyList<Trash.Item>())
    var properties by mutableStateOf(emptyList<Trash.Item>())
    var purge by mutableStateOf<List<Trash.Item>?>(null)
    var busy by mutableStateOf(false)
    var loading by mutableStateOf(false)
}
internal val LocalTrashUi = staticCompositionLocalOf<TrashUiState> { error("Trash UI missing") }
internal fun trashVisible(pane: PaneState, records: List<Trash.Item>): List<Trash.Item> {
    val filtered = records.filter { it.name.contains(pane.searchFilter.trim(), ignoreCase = !pane.searchFilterMatchCase) }
    val ordered = when (pane.trashSort) {
        TrashSort.DELETED -> filtered.sortedByDescending { it.deletedAt }
        TrashSort.NAME -> filtered.sortedBy { it.name.lowercase() }
        TrashSort.DATE -> filtered.sortedByDescending { it.file.lastModified() }
        TrashSort.SIZE -> filtered.sortedByDescending { it.size }
        TrashSort.TYPE -> filtered.sortedBy { if (it.isDir) "" else it.name.substringAfterLast('.', "").lowercase() }
    }
    return if (pane.trashReverse) ordered.reversed() else ordered
}
@Composable
internal fun TrashHost(vm: MainViewModel, content: @Composable () -> Unit) {
    val state = remember { TrashUiState() }
    val context = LocalContext.current
    val open = vm.panes.any { it.trashView }
    val days = vm.prefs.trashAutoCleanDays
    LaunchedEffect(open, days) {
        state.now = System.currentTimeMillis()
        if (open && days > 0) {
            while (true) {
                delay(60_000L)
                state.now = System.currentTimeMillis()
            }
        }
    }
    LaunchedEffect(open, vm.storageVersion) {
        if (open) {
            state.loading = true
            try {
                state.records = withContext(Dispatchers.IO) { vm.app.trash.items(Volumes.list(context).map { it.path }) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { vm.say(e.message ?: "无法读取回收站") } finally { state.loading = false }
            val keys = state.records.map { it.key() }.toSet()
            vm.panes.filter { it.trashView }.forEach { it.searchSelected = it.searchSelected.intersect(keys) }
        }
    }
    CompositionLocalProvider(LocalTrashUi provides state) { content() }
    fun act(items: List<Trash.Item>, restore: Boolean) {
        if (state.busy || items.isEmpty()) return
        state.busy = true
        state.picked = emptyList(); state.menu = emptyList(); state.restore = null; state.purge = null; vm.panes.filter { it.trashView }.forEach { it.searchSelected = it.searchSelected - items.map { item -> item.key() }.toSet() }
        Ops.start(if (restore) "恢复" else "彻底删除", work = { job ->
            job.stats.totalFiles = items.size
            val errors = mutableListOf<String>()
            for (item in items) {
                if (job.stats.cancelled) break
                job.stats.current = item.name
                try {
                    if (restore) vm.app.trash.restore(item) else vm.app.trash.purge(item)
                    job.stats.doneFiles++
                } catch (e: Exception) { errors += "${item.name}：${e.message ?: "操作失败"}" }
            }
            if (errors.isNotEmpty()) throw IllegalStateException(errors.joinToString("\n"))
        }, done = { runBlocking(Dispatchers.Main) { state.busy = false; vm.refreshAll() } })
    }
    if (state.picked.isNotEmpty()) AlertDialog(onDismissRequest = { state.picked = emptyList() }, title = { Text(if (state.picked.size == 1) state.picked.first().name else "${state.picked.size} 项") }, text = { Column { if (state.picked.size == 1) Text("原位置：${state.picked.first().originalPath}"); if (state.picked.size == 1) Text(state.picked.first().timeDetails(days, state.now)) } }, confirmButton = { TextButton({ act(state.picked, true) }) { Text("恢复") } }, dismissButton = { TextButton({ state.purge = state.picked; state.picked = emptyList() }) { Text("彻底删除", color = LocalTwin.current.error) } })
    if (state.menu.isNotEmpty()) {
        val items = state.menu
        ItemMenu(if (items.size == 1) items.first().name else "已选 ${items.size} 项", listOf(
            MenuAction("彻底删除", Icons.Filled.Delete) { state.purge = items },
            MenuAction("恢复", Icons.Filled.Restore) { state.restore = items },
            MenuAction("属性", Icons.Filled.Info) { state.properties = items },
        ), { state.menu = emptyList() })
    }
    state.restore?.let { items -> AlertDialog(onDismissRequest = { state.restore = null }, title = { Text("恢复") }, text = { Text("将 ${items.size} 项恢复到原位置？") }, confirmButton = { TextButton({ act(items, true) }) { Text("恢复") } }, dismissButton = { TextButton({ state.restore = null }) { Text("取消") } }) }
    state.purge?.let { items -> AlertDialog(onDismissRequest = { state.purge = null }, title = { Text("彻底删除") }, text = { Text("${items.size} 项将被永久删除。") }, confirmButton = { TextButton({ act(items, false) }) { Text("删除", color = LocalTwin.current.error) } }, dismissButton = { TextButton({ state.purge = null }) { Text("取消") } }) }
    if (state.properties.isNotEmpty()) AlertDialog(onDismissRequest = { state.properties = emptyList() }, title = { Text("属性") }, text = { Text(if (state.properties.size == 1) state.properties.first().let { "名称：${it.name}\n原位置：${it.originalPath}\n${it.timeDetails(days, state.now)}\n大小：${Format.size(it.size)}" } else "${state.properties.size} 项 · ${Format.size(state.properties.filter { !it.isDir }.sumOf { it.size.coerceAtLeast(0) })}") }, confirmButton = { TextButton({ state.properties = emptyList() }) { Text("确定") } })
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TrashPaneContent(vm: MainViewModel, pane: PaneState, compact: Boolean) {
    val state = LocalTrashUi.current
    val visible = trashVisible(pane, state.records)
    val twin = LocalTwin.current
    val focused = vm.focus == pane.index
    val list = pane.trashList
    val view = LocalView.current
    val slop = LocalViewConfiguration.current.touchSlop
    val threshold = with(LocalDensity.current) { 56.dp.toPx() }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(state = list, modifier = Modifier.fillMaxSize().pointerInput(list, slop, threshold) {
            swipeSelect(list, slop, threshold, selecting = { pane.searchSelected.isNotEmpty() }, isSelected = { it in pane.searchSelected }, onFocus = { vm.focus = pane.index }, onDrag = { key, offset -> pane.swipeKey = key; pane.swipeOffset = offset }, onEnter = { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }, set = { key, on -> pane.searchSelected = if (on) pane.searchSelected + key else pane.searchSelected - key })
        }) {
            val parentContent: @Composable () -> Unit = {
                Box(Modifier.fillMaxWidth().background(if (focused) twin.paneFocused else twin.pane)) {
                    ParentRow(compact) { vm.focus = pane.index; vm.up(pane) }
                }
            }
            if (vm.prefs.stickyParent) stickyHeader(key = PARENT_KEY) { parentContent() }
            else item(key = PARENT_KEY) { parentContent() }
            items(visible, key = { it.key() }) { item ->
                val key = item.key()
                val hit = SearchHit(vm.app.local, item.file.parent ?: "/", FEntry(item.name, item.isDir, item.size, item.deletedAt), recentTime = item.deletedAt)
                val remaining = item.cleanAt(vm.prefs.trashAutoCleanDays) - state.now
                val urgent = vm.prefs.trashAutoCleanDays > 0 && remaining <= 3 * DAY_MS
                val timeLabel = if (urgent) remainingLabel(remaining, false) else Format.time(item.deletedAt)
                val timeColor = if (urgent) {
                    if (remaining < DAY_MS) twin.error else if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color(0xFFFFB74D) else Color(0xFF9A5B00)
                } else null
                SearchResultRow(hit, compact, key in pane.searchSelected, if (pane.swipeKey == key) pane.swipeOffset else 0f,
                    onClick = { vm.focus = pane.index; if (pane.searchSelected.isNotEmpty()) pane.searchSelected = if (key in pane.searchSelected) pane.searchSelected - key else pane.searchSelected + key else if (!state.busy) state.picked = listOf(item) },
                    onLongClick = { vm.focus = pane.index; if (!state.busy) state.menu = if (key in pane.searchSelected) visible.filter { it.key() in pane.searchSelected } else listOf(item) },
                    subtitle = timeLabel + " · " + vm.app.local.displayPath(Paths.parent(item.originalPath) ?: "/"),
                    subtitlePrefixColor = timeColor, subtitlePrefixLength = timeLabel.length)
            }
        }
        if (visible.isEmpty()) {
            if (state.loading) {
                CircularProgressIndicator(Modifier.align(Alignment.Center).padding(24.dp))
            } else {
                PaneEmptyMessage(
                    if (state.records.isEmpty()) "回收站为空" else "暂无匹配的项目",
                    Modifier.align(Alignment.Center),
                )
            }
        }
    }
}
@Composable
internal fun TrashSelectionBar(vm: MainViewModel, pane: PaneState) {
    val state = LocalTrashUi.current
    val visible = trashVisible(pane, state.records)
    val selected = visible.filter { it.key() in pane.searchSelected }
    var more by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        BarButton(Icons.Filled.Delete, "彻底删除", !state.busy && selected.isNotEmpty()) { state.purge = selected }
        BarButton(Icons.Filled.Restore, "恢复", !state.busy && selected.isNotEmpty()) { state.restore = selected }
        BarButton(Icons.Filled.Info, "属性", selected.isNotEmpty()) { state.properties = selected }
        Box {
            BarButton(Icons.Filled.SelectAll, "选择") { more = true }
            DropdownMenu(more, { more = false }) {
                DropdownMenuItem({ Text("全选") }, { more = false; pane.searchSelected = visible.map { it.key() }.toSet() })
                DropdownMenuItem({ Text("反选") }, { more = false; pane.searchSelected = visible.map { it.key() }.toSet() - pane.searchSelected })
                DropdownMenuItem({ Text("选中两项之间的全部") }, {
                    more = false
                    val indices = visible.indices.filter { visible[it].key() in pane.searchSelected }
                    if (indices.size >= 2) pane.searchSelected = pane.searchSelected + visible.subList(indices.first(), indices.last() + 1).map { it.key() }
                })
            }
        }
        BarButton(Icons.Filled.Close, "取消") { vm.clearSelection(pane) }
    }
}
