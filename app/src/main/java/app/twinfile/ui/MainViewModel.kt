package app.twinfile.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.compose.foundation.lazy.LazyListState
import androidx.lifecycle.viewModelScope
import app.twinfile.Bookmark
import app.twinfile.TwinApp
import app.twinfile.fs.FEntry
import app.twinfile.fs.FileSource
import app.twinfile.fs.FsException
import app.twinfile.fs.Paths
import app.twinfile.fs.FileSearch
import app.twinfile.fs.SearchProgress
import app.twinfile.fs.SortSpec
import app.twinfile.fs.Volumes
import app.twinfile.ops.Ops
import app.twinfile.ops.ArchivePasswords
import app.twinfile.cloud.CloudSource
import app.twinfile.cloud.CloudAccount
import app.twinfile.cloud.belongsToCloud
import app.twinfile.ops.Transfer
import app.twinfile.ops.Conflict
import app.twinfile.ops.Resolution
import app.twinfile.util.FileLog
import app.twinfile.update.Updater
import app.twinfile.priv.RootShell
import app.twinfile.pc.SyncBoardBridge
import app.twinfile.priv.ShellSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import app.twinfile.fs.RecentFiles
import app.twinfile.fs.RecentFileIndex
import app.twinfile.fs.RecentFile
import app.twinfile.fs.SearchHit
import app.twinfile.fs.SortBy
import kotlinx.coroutines.withContext
import app.twinfile.fs.ZipSource
import java.io.File
import java.util.Calendar

class MainViewModel(application: Application) : AndroidViewModel(application) {
    internal var lanGate: ((String?, () -> Unit) -> Unit)? = null
    internal fun requireLan(host: String?, action: () -> Unit) {
        val gate = lanGate
        if (gate != null) gate(host, action) else action()
    }

    private fun gateSource(id: String, action: () -> Unit) {
        when {
            id.startsWith("net:") -> {
                val config = app.net.locations.firstOrNull { it.sourceId == id }
                if (config != null) requireLan(config.host, action) else action()
            }
            id.startsWith("pc:") && !id.startsWith("pc:sb:") -> requireLan(null, action)
            else -> action()
        }
    }

    val archivePasswords = ArchivePasswords()
    var cloudBusy by mutableStateOf(false)
    var cloudStatus by mutableStateOf<String?>(null)

    fun disconnectCloud(account: CloudAccount) {
        if (cloudBusy) return
        cloudBusy = true
        cloudStatus = null
        val source = app.sources[account.sourceId]
        val cache = app.cloud.cacheDirectory(account)
        panes.filter { it.source.belongsToCloud(account, cache) }.forEach { open(it, app.local.home(), app.local) }
        if (clip?.source?.belongsToCloud(account, cache) == true) clip = null
        if (source != null) viewer = null
        app.cloud.remove(account)
        viewModelScope.launch {
            val revoked = withContext(Dispatchers.IO) { runCatching { app.cloud.auth.signOut(account) }.isSuccess }
            cloudStatus = if (revoked) "已移除此云盘" else "已在本机断开；撤销授权未完成，可在服务商的账号权限页面移除 TwinFile"
            cloudBusy = false
        }
    }

    override fun onCleared() {
        searchJobs.values.forEach { it.cancel() }
        searchJobs.clear()
        archivePasswords.close()
        super.onCleared()
    }
    val app = application as TwinApp
    val prefs = app.prefs
    val panes = listOf(
        PaneState(0, app.local) { prefs.showHidden },
        PaneState(1, app.local) { prefs.showHidden },
    )
    private val searchJobs = mutableMapOf<Int, Job>()
    var focus by mutableIntStateOf(0)
    /** One-line message shown at the bottom (snackbar). */
    var toast by mutableStateOf<String?>(null)
    /** Full-screen image/text viewer, if open. */
    var viewer by mutableStateOf<Viewer?>(null)
    /** File waiting in the 打开方式 dialog. */
    var apkRequest by mutableStateOf<ApkRequest?>(null)
    var openRequest by mutableStateOf<OpenRequest?>(null)
    /** Bumped when something outside asks to show a file; the main screen comes to the front. */
    var locateTick by mutableIntStateOf(0)
    /** Bumped when storage usage should be re-read for the title line. */
    var storageVersion by mutableIntStateOf(0)

    val active get() = panes[focus]
    val other get() = panes[1 - focus]

    init {
        val internal = Volumes.internalPath()
        open(panes[0], prefs.homeLeft.ifEmpty { internal }, push = false)
        open(panes[1], prefs.homeRight.ifEmpty { internal }, push = false)
        if (prefs.autoUpdate) viewModelScope.launch {
            kotlinx.coroutines.delay(2500) // let the first listing settle
            checkUpdate(manual = false)
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                app.trash.autoClean(Volumes.list(app).map { it.path }, prefs.trashAutoCleanDays)
            } catch (e: Exception) {
                FileLog.w("trash auto-clean", e)
            }
        }
    }

    fun say(msg: String) {
        toast = msg
    }

    // ---- updates ----

    /** A newer release to offer; non-null shows the update dialog. */
    var update by mutableStateOf<Updater.Release?>(null)
    /** Download progress 0..1 while fetching the APK. */
    var updateProgress by mutableStateOf<Float?>(null)
    /** Why the last download or install attempt stopped; shown inside the dialog. */
    var updateError by mutableStateOf<String?>(null)
    private var updateJob: kotlinx.coroutines.Job? = null

    /** Silent at startup; [manual] also reports "up to date" and errors. */
    fun checkUpdate(manual: Boolean) {
        viewModelScope.launch {
            if (manual) say("正在检查更新…")
            try {
                val r = withContext(Dispatchers.IO) { Updater.check() }
                if (r != null) update = r else if (manual) say("已是最新版本 v${Updater.current}")
            } catch (e: Exception) {
                FileLog.w("update check", e)
                if (manual) say("检查更新失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    fun downloadUpdate(r: Updater.Release) {
        if (updateJob?.isActive == true) return
        updateProgress = 0f
        updateError = null
        updateJob = viewModelScope.launch {
            try {
                val apk = withContext(Dispatchers.IO) {
                    Updater.download(app, r) { done, total ->
                        if (total > 0) updateProgress = (done.toFloat() / total).coerceIn(0f, 1f)
                        updateJob?.isActive != false
                    }
                }
                updateProgress = null
                if (!Updater.install(app, apk)) updateError = "请在打开的设置里允许 TwinFile 安装应用，然后再点「更新」"
            } catch (e: Exception) {
                updateProgress = null
                if (e !is java.util.concurrent.CancellationException) {
                    FileLog.w("update download", e)
                    updateError = when (e) {
                        is java.net.SocketException, is java.net.SocketTimeoutException, is java.net.UnknownHostException ->
                            "连接 GitHub 下载失败（${e.message ?: e.javaClass.simpleName}）。可以重试，或在浏览器中下载"
                        else -> e.message ?: "下载失败"
                    }
                }
            }
        }
    }

    fun cancelUpdate() {
        updateJob?.cancel()
        updateProgress = null
        updateError = null
        update = null
    }

    // ---- recursive search ----

    /** Opens the search UI without starting a scan; the user submits the query explicitly. */
    fun openSearch(pane: PaneState) {
        if (pane.recentView || pane.trashView) return say("请先打开一个文件夹")
        if (pane.searchLoading) cancelSearch(pane)
        // Opening the dialog does not replace the directory listing. Search mode begins
        // only after the user submits a keyword.
        pane.searchResults.clear()
        pane.searchRootSource = pane.source
        pane.searchRootPath = pane.path
        pane.searchProgress = null
        pane.searchSummary = null
        pane.searchError = null
        pane.searchCancelled = false
    }

    /** Starts a name search below the pane's current directory. The user explicitly submits it. */
    fun startSearch(pane: PaneState, keyword: String = pane.searchQuery, maxDepth: Int? = pane.searchMaxDepth, matchCase: Boolean = pane.searchMatchCase, preserve: Boolean = false) {
        val query = keyword.trim()
        if (query.isEmpty()) return say("请输入搜索关键词")
        if (pane.recentView || pane.trashView) return say("请先打开一个文件夹")

        stopSearchJob(pane)
        val source = pane.source
        val rootPath = pane.path
        val generation = pane.searchGeneration

        pane.searchMode = true
        if (!preserve) pane.searchSelected = emptySet()
        if (!preserve) pane.searchSort = pane.sort
        pane.searchQuery = query
        pane.searchMaxDepth = maxDepth
        pane.searchMatchCase = matchCase
        pane.searchRootSource = source
        pane.searchRootPath = rootPath
        val refreshedHits = mutableListOf<SearchHit>()
        if (!preserve) pane.searchResults.clear()
        // A newly submitted search always begins at the top. Subsequent result arrivals
        // keep the user's numeric scroll position through positional item keys.
        if (!preserve) pane.searchListState = LazyListState()
        pane.searchLoading = true
        pane.searchCancelled = false
        pane.searchProgress = SearchProgress(0, 0L, 0, 0)
        pane.searchSummary = null
        pane.searchError = null
        // Keep hidden entries in the scan snapshot. Visibility is applied client-side so
        // changing the global preference never restarts an in-progress search.
        val includeHidden = true

        val job = viewModelScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    FileSearch.search(
                        source = source,
                        rootPath = rootPath,
                        keyword = query,
                        includeHidden = includeHidden,
                        maxDepth = maxDepth,
                        matchCase = matchCase,
                        onResult = { hit ->
                            withContext(Dispatchers.Main.immediate) {
                                if (pane.searchGeneration == generation) {
                                    if (preserve) refreshedHits.add(hit) else pane.searchResults.add(hit)
                                }
                            }
                        },
                        onProgress = { progress ->
                            withContext(Dispatchers.Main.immediate) {
                                if (pane.searchGeneration == generation) pane.searchProgress = progress
                            }
                        },
                    )
                }
                if (pane.searchGeneration == generation) {
                    if (preserve) {
                        pane.searchResults.clear(); pane.searchResults.addAll(refreshedHits)
                        pane.searchSelected = pane.searchSelected.intersect(refreshedHits.map { pane.searchKey(it) }.toSet())
                    }
                    pane.searchSummary = summary
                    pane.searchProgress = SearchProgress(
                        summary.directoriesVisited,
                        summary.entriesVisited,
                        summary.matchesFound,
                        summary.directoriesSkipped,
                    )
                    pane.searchLoading = false
                    pane.searchCancelled = false
                }
            } catch (e: CancellationException) {
                if (pane.searchGeneration == generation) {
                    pane.searchLoading = false
                    pane.searchCancelled = true
                }
            } catch (e: Exception) {
                if (pane.searchGeneration == generation) {
                    pane.searchLoading = false
                    pane.searchError = e.message ?: "搜索失败：${e.javaClass.simpleName}"
                    FileLog.w("search $rootPath", e)
                }
            } finally {
                if (pane.searchGeneration == generation) { searchJobs.remove(pane.index); pane.manualRefreshing = false }
            }
        }
        searchJobs[pane.index] = job
    }

    /** Stops the active search but keeps the partial results visible. */
    fun cancelSearch(pane: PaneState) {
        if (!pane.searchLoading) return
        stopSearchJob(pane)
        pane.searchLoading = false
        pane.searchCancelled = true
        pane.manualRefreshing = false
    }

    /** Leaves search mode and discards its transient results. */
    fun showTrash(pane: PaneState = active) {
        closeSearch(pane)
        clearSelection(pane)
        pane.trashView = true
        pane.searchMode = true
        pane.searchFilter = ""; pane.searchFilterMatchCase = false
        pane.trashSort = TrashSort.DELETED
        pane.trashReverse = false
        pane.trashList = LazyListState()
        pane.trashRefreshTick++
    }

    fun closeSearch(pane: PaneState) {
        pane.manualRefreshing = false
        pane.pendingLocate = null
        if (pane.trashView) { pane.swipeKey = null; pane.swipeOffset = 0f }
        pane.trashView = false
        stopSearchJob(pane)
        pane.searchMode = false
        pane.searchMaxDepth = null
        pane.searchMatchCase = false
        pane.searchFilter = ""
        pane.searchFilterMatchCase = false
        pane.recentView = false
        pane.searchSelected = emptySet()
        // Keep the last keyword so the next search dialog can reuse it.
        pane.searchResults.clear()
        pane.searchRootPath = null
        pane.searchRootSource = null
        pane.searchLoading = false
        pane.searchCancelled = false
        pane.searchProgress = null
        pane.searchSummary = null
        pane.searchError = null
    }

    private fun stopSearchJob(pane: PaneState) {
        pane.searchGeneration++
        searchJobs.remove(pane.index)?.cancel()
    }

    // ---- navigation ----

    fun open(pane: PaneState, path: String, requested: FileSource = pane.source, push: Boolean = true, afterLoad: (() -> Unit)? = null) {
        if (pane.archiveReturn?.archiveId != requested.id) pane.archiveReturn = null
        closeSearch(pane)
        pane.highlightSet = emptySet()
        pane.recentView = false
        val source = route(requested, path)
        val target = Loc(source.id, path)
        if (pane.path.isNotEmpty()) {
            val state = pane.listState
            pane.scrollMemory.save(pane.loc, ScrollPosition(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset,
                state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == state.firstVisibleItemIndex }?.key as? String))
            if (push && target != pane.loc) {
                pane.back.addLast(pane.loc)
                pane.forward.clear()
                pane.historyVersion++
            }
        }
        val sameFolder = target == pane.loc
        pane.pendingDir = if (pane.path.isNotEmpty() && target.source == pane.source.id && Paths.isInside(path, pane.path)) 1 else -1
        if (push && !sameFolder && source.container == null) prefs.addRecent(source.id, path, true)
        pane.source = source
        pane.path = path
        pane.selected = emptySet()
        if (!sameFolder) { pane.filter = ""; pane.filterMatchCase = false; pane.raw = emptyList(); pane.error = null }
        pane.sort = sortFor(pane)
        load(pane, keepScroll = sameFolder, afterLoad = afterLoad)
    }

    /**
     * Android/data and obb go through root/Shizuku when enabled; once back in ordinary folders
     * the local source takes over again (faster, with thumbnails and trash).
     */
    private fun route(source: FileSource, path: String): FileSource {
        val priv = app.priv ?: return source
        val restricted = isRestricted(path)
        return when {
            source === app.local && restricted -> priv
            source === priv && !restricted && VOLUME.matches(path) -> app.local
            else -> source
        }
    }

    private fun isRestricted(path: String) = Volumes.isRestricted(path)

    fun setPrivMode(mode: String) {
        fun apply() {
            prefs.update { privMode = mode }
            app.applyPrivMode()
            // Panes showing the old privileged source move to the new one (or back to local).
            panes.forEach { p -> if (p.source.id == ShellSource.ID) open(p, p.path, app.local, push = false) else refresh(p) }
            say(when (mode) { "ROOT" -> "已开启 Root 访问"; "SHIZUKU" -> "已开启 Shizuku 访问"; else -> "已关闭高级访问" })
        }
        when (mode) {
            "ROOT" -> viewModelScope.launch {
                say("正在请求 Root 权限…")
                if (withContext(Dispatchers.IO) { RootShell.available() }) apply() else say("没有获得 Root 权限")
            }
            "SHIZUKU" -> {
                if (!rikka.shizuku.Shizuku.pingBinder()) return say("Shizuku 未运行：请先安装 Shizuku 并启动服务")
                if (rikka.shizuku.Shizuku.isPreV11()) return say("Shizuku 版本过旧，请更新")
                if (rikka.shizuku.Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED) return apply()
                val listener = object : rikka.shizuku.Shizuku.OnRequestPermissionResultListener {
                    override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                        rikka.shizuku.Shizuku.removeRequestPermissionResultListener(this)
                        if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) apply() else say("没有获得 Shizuku 授权")
                    }
                }
                rikka.shizuku.Shizuku.addRequestPermissionResultListener(listener)
                rikka.shizuku.Shizuku.requestPermission(SHIZUKU_REQUEST)
            }
            "SYNCBOARD" -> viewModelScope.launch {
                when (withContext(Dispatchers.IO) { SyncBoardBridge.state(app) }) {
                    SyncBoardBridge.State.READY -> apply()
                    SyncBoardBridge.State.NOT_APPROVED -> askSyncBoard { ok -> if (ok) setPrivMode(mode) }
                    SyncBoardBridge.State.NOT_RUNNING -> say("SyncBoard 手机服务没有运行，请先打开 SyncBoard 启动")
                    SyncBoardBridge.State.NOT_INSTALLED -> say("没有安装 SyncBoard")
                    SyncBoardBridge.State.OUTDATED -> say("请先把 SyncBoard 更新到 0.4.1 或更新版本")
                }
            }
            else -> apply()
        }
    }

    fun jump(pane: PaneState, path: String) {
        val source = pane.source
        io("无法打开路径") {
            val resolved = source.resolvePath(path)
            withContext(Dispatchers.Main) { open(pane, resolved, source) }
        }
    }

    fun cloudConnected(account: CloudAccount) {
        app.cloud.upsert(account)
        val source = app.sources.getValue(account.sourceId)
        panes.filter { it.source.id == account.sourceId }.forEach { open(it, it.path, source, push = false) }
        cloudBusy = false
        cloudStatus = "已连接 ${account.provider.label} · ${account.display}"
    }

    /** Set while SyncBoard's approval dialog should be shown; the activity launches it. */
    var syncBoardApproval by mutableStateOf<((Boolean) -> Unit)?>(null)

    fun askSyncBoard(then: (Boolean) -> Unit = {}) {
        syncBoardApproval = { ok ->
            if (ok) say("已获得 SyncBoard 授权")
            app.pc.refreshSyncBoard()
            then(ok)
        }
    }

    private fun load(pane: PaneState, keepScroll: Boolean, afterLoad: (() -> Unit)? = null) {
        val gen = ++pane.loadGen
        val source = pane.source
        val path = pane.path
        pane.loading = true
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    Result.success(source.list(path))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            if (gen != pane.loadGen) return@launch
            pane.loading = false
            result.onSuccess {
                pane.raw = it
                pane.selected = pane.selected.intersect(it.map { e -> e.pathName }.toSet())
                pane.error = if (it.size <= 1 && source === app.local && isRestricted(path))
                    "Android 11 起，系统不允许应用直接访问 Android/data 和 obb。\n在「设置 → 高级访问」开启 Shizuku 或 Root 后即可浏览。"
                else null
                val reveal = pane.reveal?.let { n -> pane.visible.indexOfFirst { e -> e.pathName == n } }?.takeIf { i -> i >= 0 }
                pane.reveal = null
                if (!keepScroll || reveal != null) {
                    val keys = buildList {
                        if (canGoUp(pane) || pane.filter.isNotEmpty()) add(PARENT_KEY)
                        addAll(pane.visible.map { e -> e.pathName })
                    }
                    val position = if (reveal != null) ScrollPosition(maxOf(0, reveal + (if (canGoUp(pane) || pane.filter.isNotEmpty()) 1 else 0)))
                        else pane.scrollMemory.restore(pane.loc, keys, prefs.restoreScroll)
                    // A fresh state is attached with the new listing. Reusing the old list can
                    // let Compose's previous row-key anchor undo an imperative scrollToItem.
                    pane.listState = androidx.compose.foundation.lazy.LazyListState(position.index, position.offset)
                    pane.pendingLocate = if (reveal != null) pane.visible[reveal].pathName else null
                }
                if (!keepScroll) { pane.navDir = pane.pendingDir; pane.navTick++ }
                afterLoad?.invoke()
            }.onFailure {
                if (!keepScroll) { pane.navDir = pane.pendingDir; pane.navTick++ }
                FileLog.w("list $path", it)
                if (!keepScroll) pane.raw = emptyList()
                pane.error = it.message ?: "无法打开"
            }
            if (!pane.searchMode) pane.manualRefreshing = false
        }
    }

    fun refresh(pane: PaneState) = load(pane, keepScroll = true)

    fun refreshPane(pane: PaneState) {
        if (pane.manualRefreshing || (pane.searchMode && pane.searchLoading) ||
            (pane.trashView && pane.trashLoading) || (!pane.searchMode && pane.loading)) return
        clearHighlight(pane)
        pane.manualRefreshing = true
        when {
            pane.trashView -> pane.trashRefreshTick++
            pane.recentView -> startRecent(pane, preserve = true)
            pane.searchMode -> startSearch(pane, preserve = true)
            else -> refresh(pane)
        }
    }

    /** Reloads every pane that shows [dir] (after an operation changed it). */
    fun refreshShowing(source: FileSource, vararg dirs: String) {
        storageVersion++
        for (p in panes) if (p.source === source && dirs.any { it == p.path }) refresh(p)
    }

    /** Explicit metadata editing, independent of the best-effort copy timestamp option. */
    fun editModificationTime(hits: List<SearchHit>, time: java.time.Instant, done: () -> Unit) {
        if (!prefs.allowEditMtime || !canEditMtime(hits)) { done(); return }
        val targets = hits.distinctBy { it.source.id to it.path }
        viewModelScope.launch {
            val (actual, failures, rounded) = withContext(Dispatchers.IO) {
                val changed = mutableMapOf<Pair<String, String>, FEntry>()
                val errors = mutableListOf<String>()
                val rounded = mutableListOf<String>()
                for (hit in targets) {
                    try {
                        val file = File(hit.path)
                        if (!file.exists() || java.nio.file.Files.isSymbolicLink(file.toPath()))
                            throw FsException("项目不存在或为符号链接")
                        val saved = changeMtime(file.toPath(), time)
                        if (saved != time) rounded += "${hit.entry.name}：${mtimePreview(saved)}"
                    } catch (e: Exception) {
                        errors += "${hit.entry.name}：${e.message ?: "修改失败"}"
                    } finally {
                        runCatching { hit.source.stat(hit.path) }.getOrNull()?.let {
                            changed[hit.source.id to hit.path] = it
                        }
                    }
                }
                Triple(changed, errors, rounded)
            }
            storageVersion++
            for (p in panes) {
                if (p.trashView) continue
                for (i in p.searchResults.indices) {
                    val hit = p.searchResults[i]
                    val entry = actual[hit.source.id to hit.path] ?: continue
                    p.searchResults[i] = hit.copy(entry = entry,
                        recentTime = if (p.recentView && !p.recentOpened) entry.mtime else hit.recentTime)
                }
                if (!p.searchMode && !p.recentView && targets.any { it.source.id == p.source.id && it.parentPath == p.path }) refresh(p)
            }
            done()
            if (failures.isNotEmpty()) Ops.startFailureOnly("变更修改时间") {
                val summary = "成功 ${targets.size - failures.size} 项，失败 ${failures.size} 项" +
                    if (rounded.isNotEmpty()) "，其中 ${rounded.size} 项成功但保存精度降低" else ""
                throw FsException(summary + "\n" + failures.take(10).joinToString("\n"))
            } else if (rounded.isNotEmpty()) {
                Ops.warn("修改时间精度警告", if (targets.size == 1)
                    "修改时间已变更，但文件系统未能保留完整的时间精度。\n实际保存：${rounded.first()}"
                else "已修改 ${targets.size} 个项目，其中 ${rounded.size} 个项目的时间精度降低。")
            }
        }
    }

    fun refreshAll() {
        storageVersion++
        panes.forEach { refresh(it) }
    }

    fun canGoUp(pane: PaneState) = Paths.parent(pane.path) != null || pane.source.container != null

    fun up(pane: PaneState) {
        if (pane.searchMode) {
            if (pane.searchFilter.isNotEmpty()) { pane.searchFilter = ""; pane.searchFilterMatchCase = false } else closeSearch(pane)
            return
        }
        if (pane.filter.isNotEmpty()) { pane.filter = ""; pane.filterMatchCase = false; return }
        if (pane.path == "/" && restoreArchiveReturn(pane)) return
        val container = pane.source.container
        if (pane.path == "/" && container != null) {
            // Leave the archive to the folder that holds it.
            pane.reveal = null
            open(pane, Paths.parent(container) ?: "/", app.local)
            pane.flash = Paths.name(container)
            pane.flashTick++
            return
        }
        val parent = Paths.parent(pane.path) ?: return
        val from = Paths.name(pane.path)
        // Land on the folder we came from.
        pane.reveal = null
        open(pane, parent)
        if (prefs.restoreScroll) { pane.flash = from; pane.flashTick++ }
    }

    private fun restoreArchiveReturn(pane: PaneState): Boolean {
        val saved = pane.archiveReturn ?: return false
        if (pane.source.id != saved.archiveId) return false
        closeSearch(pane)
        pane.loadGen++
        saved.restore(pane)
        return true
    }

    fun back(pane: PaneState) {
        if (pane.recentView || pane.trashView) { up(pane); return }
        if (pane.path == "/" && restoreArchiveReturn(pane)) return
        val loc = pane.back.removeLastOrNull() ?: return
        pane.forward.addLast(pane.loc)
        pane.historyVersion++
        go(pane, loc)
    }

    fun forward(pane: PaneState) {
        val loc = pane.forward.removeLastOrNull() ?: return
        pane.back.addLast(pane.loc)
        pane.historyVersion++
        go(pane, loc)
    }

    private fun go(pane: PaneState, loc: Loc) {
        val src = app.source(loc.source) ?: return
        open(pane, loc.path, src, push = false)
    }

    /** The other pane jumps to this pane's folder. */
    fun showRecent(pane: PaneState = active, opened: Boolean = true) {
        closeSearch(pane)
        pane.selected = emptySet()
        pane.recentView = true
        pane.recentOpened = opened
        pane.searchMode = true
        pane.searchFilter = ""; pane.searchFilterMatchCase = false
        pane.searchSort = SortSpec(SortBy.DATE)
        startRecent(pane)
        if (!prefs.recentHintShown) {
            prefs.update { recentHintShown = true }
            say("仅聚合可读取的本地公共文件，不包含受限目录和回收站")
        }
    }

    fun switchRecent(pane: PaneState, opened: Boolean) {
        if (!pane.recentView || pane.recentOpened == opened) return
        pane.recentOpened = opened
        pane.searchFilter = ""; pane.searchFilterMatchCase = false
        startRecent(pane)
    }

    fun startRecent(pane: PaneState, preserve: Boolean = false) {
        if (!pane.recentView) return
        stopSearchJob(pane)
        val generation = pane.searchGeneration
        val opened = pane.recentOpened
        val hidden = prefs.showHidden
        val history = prefs.openedFiles.toList()
        pane.searchListState = if (opened) pane.recentOpenedList else pane.recentModifiedList
        if (!preserve) { pane.searchSelected = emptySet(); pane.searchResults.clear() }
        pane.searchLoading = true
        pane.searchCancelled = false
        pane.searchError = null
        pane.searchSummary = null
        pane.searchProgress = null
        fun publish(records: List<RecentFile>, count: Int) {
            if (pane.searchGeneration != generation) return
            pane.searchResults.clear()
            pane.searchResults.addAll(records.map { r ->
                SearchHit(app.local, Paths.parent(r.path) ?: "/", r.entry,
                    hiddenAncestor = r.path.split('/').any { it.startsWith('.') }, recentTime = r.changedAt)
            })
            pane.searchProgress = SearchProgress(0, count.toLong(), records.size, 0)
        }
        searchJobs[pane.index] = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val task = coroutineContext
                    if (opened) history.mapNotNull { h ->
                        task.ensureActive()
                        val file = File(h.path)
                        val entry = runCatching { app.local.stat(h.path) }.getOrNull()
                        if (entry == null || entry.isDir || !file.canRead() || (!hidden && h.path.split('/').any { it.startsWith('.') })) null
                        else RecentFile(h.path, entry, h.time)
                    } else {
                        val roots = Volumes.list(app).map { File(it.path).canonicalFile }.distinct()
                        val index = RecentFileIndex(RecentFiles.LIMIT)
                        val available = RecentFiles.indexed(app, roots, hidden, index) { task.ensureActive() }
                        if (!preserve) withContext(Dispatchers.Main) { publish(index.snapshot(), 0) }
                        var last = 0L
                        var finalCount = 0
                        index.scan(roots, hidden, { task.ensureActive() }) { count ->
                            finalCount = count
                            val now = System.nanoTime()
                            if (now - last > 350_000_000L) {
                                last = now
                                val snapshot = index.snapshot()
                                viewModelScope.launch { if (pane.searchGeneration == generation && pane.searchLoading) {
                                    if (!preserve) publish(snapshot, count)
                                    else pane.searchProgress = SearchProgress(0, count.toLong(), snapshot.size, 0)
                                } }
                            }
                        }
                        if (!available) withContext(Dispatchers.Main) {
                            if (pane.searchGeneration == generation) Ops.warn("最近文件查询警告", "系统索引不可用，当前按文件修改时间收集")
                        }
                        val finalSnapshot = index.snapshot()
                        if (!preserve) withContext(Dispatchers.Main) { publish(finalSnapshot, finalCount) }
                        finalSnapshot
                    }
                }
                publish(result, pane.searchProgress?.entriesVisited?.toInt() ?: result.size)
                if (preserve && pane.searchGeneration == generation) pane.searchSelected = pane.searchSelected.intersect(pane.searchResults.map { pane.searchKey(it) }.toSet())
            } catch (e: CancellationException) {
                if (pane.searchGeneration == generation) pane.searchCancelled = true
            } catch (e: Exception) {
                if (pane.searchGeneration == generation) {
                    pane.searchError = e.message ?: "最近文件查询失败"
                    Ops.startFailureOnly("查询最近文件") { throw e }
                }
            } finally {
                if (pane.searchGeneration == generation) {
                    pane.searchLoading = false
                    searchJobs.remove(pane.index)
                    pane.manualRefreshing = false
                }
            }
        }
    }

    fun syncOther() {
        if (active.trashView) { showTrash(other); return }
        if (active.recentView) { showRecent(other, active.recentOpened); return }
        open(other, active.path, active.source)
    }

    fun swapPanes() {
        val a = panes[0]
        val b = panes[1]
        // A running search is tied to its original pane object. Stop both jobs but retain
        // their partial results; the swapped pane will continue to display that snapshot.
        val aWasSearching = a.searchLoading
        val bWasSearching = b.searchLoading
        val aWasCancelled = a.searchCancelled
        val bWasCancelled = b.searchCancelled
        if (a.loading || b.loading || a.trashLoading || b.trashLoading) return
        stopSearchJob(a)
        stopSearchJob(b)
        a.manualRefreshing = false; b.manualRefreshing = false
        a.pendingLocate = null; b.pendingLocate = null

        fun <T> swap(getA: () -> T, setA: (T) -> Unit, getB: () -> T, setB: (T) -> Unit) {
            val av = getA(); val bv = getB(); setA(bv); setB(av)
        }
        swap({ a.archiveReturn }, { a.archiveReturn = it }, { b.archiveReturn }, { b.archiveReturn = it })
        swap({ a.source }, { a.source = it }, { b.source }, { b.source = it })
        swap({ a.path }, { a.path = it }, { b.path }, { b.path = it })
        swap({ a.raw }, { a.raw = it }, { b.raw }, { b.raw = it })
        swap({ a.loading }, { a.loading = it }, { b.loading }, { b.loading = it })
        swap({ a.error }, { a.error = it }, { b.error }, { b.error = it })
        swap({ a.sort }, { a.sort = it }, { b.sort }, { b.sort = it })
        swap({ a.filter }, { a.filter = it }, { b.filter }, { b.filter = it })
        swap({ a.listState }, { a.listState = it }, { b.listState }, { b.listState = it })
        swap({ a.searchListState }, { a.searchListState = it }, { b.searchListState }, { b.searchListState = it })
        swap({ a.trashView }, { a.trashView = it }, { b.trashView }, { b.trashView = it })
        swap({ a.trashSort }, { a.trashSort = it }, { b.trashSort }, { b.trashSort = it })
        swap({ a.trashReverse }, { a.trashReverse = it }, { b.trashReverse }, { b.trashReverse = it })
        swap({ a.trashRecords }, { a.trashRecords = it }, { b.trashRecords }, { b.trashRecords = it })
        swap({ a.trashList }, { a.trashList = it }, { b.trashList }, { b.trashList = it })
        swap({ a.recentView }, { a.recentView = it }, { b.recentView }, { b.recentView = it })
        swap({ a.recentOpened }, { a.recentOpened = it }, { b.recentOpened }, { b.recentOpened = it })
        swap({ a.recentModifiedList }, { a.recentModifiedList = it }, { b.recentModifiedList }, { b.recentModifiedList = it })
        swap({ a.recentOpenedList }, { a.recentOpenedList = it }, { b.recentOpenedList }, { b.recentOpenedList = it })
        swap({ a.selected }, { a.selected = it }, { b.selected }, { b.selected = it })

        swap({ a.searchMode }, { a.searchMode = it }, { b.searchMode }, { b.searchMode = it })
        swap({ a.filterMatchCase }, { a.filterMatchCase = it }, { b.filterMatchCase }, { b.filterMatchCase = it })
        swap({ a.searchFilterMatchCase }, { a.searchFilterMatchCase = it }, { b.searchFilterMatchCase }, { b.searchFilterMatchCase = it })
        swap({ a.searchMatchCase }, { a.searchMatchCase = it }, { b.searchMatchCase }, { b.searchMatchCase = it })
        swap({ a.searchMaxDepth }, { a.searchMaxDepth = it }, { b.searchMaxDepth }, { b.searchMaxDepth = it })
        swap({ a.searchQuery }, { a.searchQuery = it }, { b.searchQuery }, { b.searchQuery = it })
        swap({ a.searchFilter }, { a.searchFilter = it }, { b.searchFilter }, { b.searchFilter = it })
        swap({ a.searchSort }, { a.searchSort = it }, { b.searchSort }, { b.searchSort = it })
        val aHits = a.searchResults.toList(); val bHits = b.searchResults.toList()
        a.searchResults.clear(); a.searchResults.addAll(bHits)
        b.searchResults.clear(); b.searchResults.addAll(aHits)
        swap({ a.searchSelected }, { a.searchSelected = it }, { b.searchSelected }, { b.searchSelected = it })
        swap({ a.searchRootPath }, { a.searchRootPath = it }, { b.searchRootPath }, { b.searchRootPath = it })
        swap({ a.searchRootSource }, { a.searchRootSource = it }, { b.searchRootSource }, { b.searchRootSource = it })
        swap({ a.searchProgress }, { a.searchProgress = it }, { b.searchProgress }, { b.searchProgress = it })
        swap({ a.searchSummary }, { a.searchSummary = it }, { b.searchSummary }, { b.searchSummary = it })
        swap({ a.searchError }, { a.searchError = it }, { b.searchError }, { b.searchError = it })
        a.searchLoading = false
        b.searchLoading = false
        a.swipeKey = null; a.swipeOffset = 0f
        b.swipeKey = null; b.swipeOffset = 0f
        // Cancellation status follows the corresponding search snapshot.
        a.searchCancelled = bWasCancelled || bWasSearching
        b.searchCancelled = aWasCancelled || aWasSearching
    }

    fun enter(pane: PaneState, e: FEntry) {
        focus = pane.index
        if (e.isDir) {
            open(pane, Paths.join(pane.path, e.pathName))
        }
    }

    /** 强制内置查看，无视 useSystemDefaultOpener、无视 openers 默认 App，给长按「查看」菜单调用 */
    fun openFileInternalOnly(pane: PaneState, e: FEntry) {
        focus = pane.index
        val path = Paths.join(pane.path, e.pathName)
        val local = pane.source === app.local
        if (local) prefs.addRecent("local", path, false)

        val isImage = Kinds.of(e) == Kind.IMAGE
        val isText = Kinds.of(e).textual || (e.size in 0..64 * 1024 && Paths.extension(e.name).isEmpty())
        val isArchive = Paths.extension(e.name) in ARCHIVES

        when {
            isImage -> {
                val images = pane.visible.filter { !it.isDir && Kinds.of(it) == Kind.IMAGE }
                viewer = Viewer.Images(pane.source, pane.path, images, images.indexOfFirst { it.pathName == e.pathName }.coerceAtLeast(0))
            }
            isText -> {
                viewer = Viewer.Text(pane.source, path, e)
            }
            Paths.extension(e.name) == "apk" -> {
                val origin = PaneState(pane.index, pane.source) { prefs.showHidden }.apply { this.path = pane.path }
                withLocalCopy(origin, e) { apkRequest = ApkRequest(origin, e, it) }
            }
            isArchive -> {
                withLocalCopy(pane, e) { openArchive(pane, it) }
            }
        }
    }


    /** Runs [block] with a local file for [e], downloading remote files to the cache first. */
    fun withLocalCopy(pane: PaneState, e: FEntry, block: (File) -> Unit) {
        if (pane.source === app.local) return block(File(Paths.join(pane.path, e.pathName)))
        val source = pane.source
        val path = Paths.join(pane.path, e.pathName)
        say("正在读取 ${e.name}…")
        io("读取失败") {
            val root = if (source is CloudSource) source.cacheDir else app.cacheDir
            val dir = File(root, "open/${(source.id + path).hashCode().toUInt()}").apply { mkdirs() }
            if (e.name in setOf(".", "..") || '/' in e.name || '\u0000' in e.name) throw FsException("此文件名无法保存到本机，请先在云盘中重命名")
            val f = File(dir, e.name)
            if (!(f.isFile && f.length() == e.size && f.lastModified() == e.mtime)) {
                source.openRead(path).use { input -> f.outputStream().use { input.copyTo(it, 256 * 1024) } }
                if (e.mtime > 0) f.setLastModified(e.mtime)
            }
            withContext(Dispatchers.Main) { block(f) }
        }
    }

    fun openArchive(pane: PaneState, file: File) {
        Ops.startFailureOnly("查看压缩包 ${file.name}", { job ->
            val src = job.passwords.run(file, { job.stats.cancelled }) { password ->
                if (!net.lingala.zip4j.ZipFile(file).use { it.isValidZipFile }) throw FsException("无法查看此压缩包")
                ZipSource(file, password)
            }

            kotlinx.coroutines.runBlocking(Dispatchers.Main) {
                if (job.stats.cancelled) { src.close(); return@runBlocking }
                app.sources[src.id] = src
                val targetPane = panes[pane.index]
                val saved = ArchiveReturn(src.id, targetPane)
                open(targetPane, "/", src)
                targetPane.archiveReturn = saved
            }
        })
    }

    /** Short label for a pane: volume names instead of "0", archive names at their root. */
    fun label(pane: PaneState): String {
        val p = pane.path
        if (p == "/") return pane.source.container?.let { Paths.name(it) } ?: if (pane.source === app.local) "根目录" else pane.source.title
        if (pane.source === app.local && p == Volumes.internalPath()) return "内部存储"
        return pane.source.label(p)
    }

    /** Breadcrumb segments for the title bar: (label, path), root first. */
    fun crumbs(pane: PaneState): List<Pair<String, String>> {
        val p = pane.path
        val src = pane.source
        val internal = Volumes.internalPath()
        val (rootLabel, rootPath) = when {
            src.container != null -> Paths.name(src.container!!) to "/"
            src.phonePaths && Paths.isInside(p, internal) -> "内部存储" to internal
            src.phonePaths -> "根目录" to "/"
            else -> src.title to "/"
        }
        val out = mutableListOf(rootLabel to rootPath)
        var cur = rootPath
        p.removePrefix(rootPath).split('/').filter { it.isNotEmpty() }.forEach { seg ->
            cur = Paths.join(cur, seg)
            out += src.label(cur) to cur
        }
        return out
    }

    /** Recent-file actions use the real directory and source, never a virtual mixed path. */
    fun openRecentFile(path: String, pane: PaneState = active, then: ((PaneState, FEntry) -> Unit)? = null) {
        io("文件不可用") {
            val entry = app.local.stat(path)?.takeUnless { it.isDir } ?: throw FsException("文件已移动或删除")
            withContext(Dispatchers.Main) {
                focus = pane.index
                pane.reveal = Paths.name(path)
                open(pane, Paths.parent(path) ?: "/", app.local, afterLoad = { then?.invoke(pane, entry) })
                applyHighlight(pane, setOf(entry.pathName))
                locateTick++
            }
        }
    }

    /**
     * Opens the real parent directory of a search hit, then reuses the existing
     * reveal/highlight behavior. [afterOpen] is used when a file tap should open
     * the file after its containing directory has loaded.
     */
    fun openSearchHit(
        pane: PaneState,
        hit: app.twinfile.fs.SearchHit,
        afterOpen: (() -> Unit)? = null,
    ) {
        val name = hit.entry.pathName
        pane.reveal = name
        open(pane, hit.parentPath, hit.source, afterLoad = {
            applyHighlight(pane, setOf(name))
            afterOpen?.invoke()
        })
    }

    fun locateSearchHit(fromPane: PaneState, hit: app.twinfile.fs.SearchHit, inOtherPane: Boolean) {
        val target = if (inOtherPane) other else fromPane
        focus = target.index
        openSearchHit(target, hit)
    }

    // ---- sorting ----

    private fun sortKey(pane: PaneState) = "${pane.source.id}:${pane.path}"

    private fun sortFor(pane: PaneState): SortSpec =
        prefs.folderSort[sortKey(pane)] ?: if (pane.index == 0) prefs.sortLeft else prefs.sortRight

    fun hasFolderSort(pane: PaneState) = prefs.folderSort.containsKey(sortKey(pane))

    fun setSearchSort(pane: PaneState, spec: SortSpec) {
        pane.searchSort = spec
    }

    fun setSort(pane: PaneState, spec: SortSpec, folderOnly: Boolean) {
        prefs.update {
            if (folderOnly) folderSort[sortKey(pane)] = spec
            else {
                folderSort.remove(sortKey(pane))
                if (pane.index == 0) sortLeft = spec else sortRight = spec
            }
        }
        pane.sort = spec
    }

    // ---- selection ----

    fun toggle(pane: PaneState, name: String) {
        focus = pane.index
        pane.selected = if (name in pane.selected) pane.selected - name else pane.selected + name
    }

    fun select(pane: PaneState, name: String, on: Boolean) {
        pane.selected = if (on) pane.selected + name else pane.selected - name
    }

    fun selectAll(pane: PaneState) {
        if (pane.searchMode) pane.searchSelected = pane.sortedSearchResults.map { pane.searchKey(it) }.toSet()
        else pane.selected = pane.visible.map { it.pathName }.toSet()
    }

    fun invert(pane: PaneState) {
        if (pane.searchMode) pane.searchSelected = pane.sortedSearchResults.map { pane.searchKey(it) }.toSet() - pane.searchSelected
        else pane.selected = pane.visible.map { it.pathName }.toSet() - pane.selected
    }

    fun clearSelection(pane: PaneState) {
        pane.selected = emptySet()
        pane.searchSelected = emptySet()
    }

    fun selectSearchHit(pane: PaneState, key: String, on: Boolean) {
        pane.searchSelected = if (on) pane.searchSelected + key else pane.searchSelected - key
    }

    /** Batch operations over heterogeneous search results retain each hit's real source and parent. */
    fun transferSearchHits(pane: PaneState, hits: List<app.twinfile.fs.SearchHit>, move: Boolean) {
        transferSearchHitsTo(pane, hits, other, move)
    }

    private fun transferSearchHitsTo(
        pane: PaneState,
        hits: List<app.twinfile.fs.SearchHit>,
        target: PaneState,
        move: Boolean,
    ) {
        val selectedHits = hits.distinctBy { it.source.id to it.path }
        if (selectedHits.isEmpty()) return
        if (target.recentView || target.trashView) return say("请先在目标栏打开文件夹")
        if (selectedHits.any { hit ->
                hit.source === target.source && (
                    (move && hit.parentPath == target.path) ||
                    (hit.entry.isDir && Paths.isInside(target.path, hit.path))
                )
            }) return say("不能将项目移动到自身或其子目录")
        pane.searchSelected = emptySet()
        // A single Transfer handles every selected path from the same source, even when
        // those paths have different parents. Keep the conflict choice across source groups.
        val groups = selectedHits.groupBy { it.source }
        val verb = if (move) "移动" else "复制"
        val created = linkedSetOf<String>()
        Ops.start("$verb ${selectedHits.size} 项到: ${target.source.label(target.path)}", { job ->
            var rememberedResolution: Resolution? = null
            for ((source, group) in groups) {
                if (job.stats.cancelled) break
                val paths = group.map { it.path }
                val ask: (Conflict) -> Pair<Resolution, Boolean>? = { conflict ->
                    rememberedResolution?.let { it to true } ?: job.ask(conflict)?.also { (resolution, applyToAll) ->
                        if (applyToAll) rememberedResolution = resolution
                    }
                }
                created += Transfer(source, paths, target.source, target.path, move, prefs.keepMtime, job.stats, ask).run()
            }
        }) {
            viewModelScope.launch {
                groups.forEach { (source, group) ->
                    group.map { it.parentPath }.distinct().forEach { refreshShowing(source, it) }
                }
                refreshShowing(target.source, target.path)
                applyHighlight(target, created)
                if (move) searchClip = null
            }
        }
    }

    fun canTrashSearchHits(hits: List<SearchHit>): Boolean =
        prefs.trashEnabled && hits.isNotEmpty() && hits.all {
            it.source === app.local && app.trash.supports(it.path)
        }

    fun deleteSearchHits(pane: PaneState, hits: List<SearchHit>, toTrash: Boolean) {
        val unique = hits.distinctBy { it.source.id to it.path }
        if (unique.isEmpty()) return
        // Never silently fall back to permanent deletion.
        if (toTrash && !canTrashSearchHits(unique)) {
            Ops.startFailureOnly("移到回收站") { throw FsException("部分项目不支持回收站，未执行删除") }
            return
        }
        val targets = unique.filter { hit -> unique.none { parent ->
            parent.source.id == hit.source.id && parent.path != hit.path &&
                parent.entry.isDir && !parent.entry.isLink && Paths.isInside(hit.path, parent.path)
        } }
        val completed = mutableListOf<SearchHit>()
        val attempted = mutableListOf<SearchHit>()
        val title = if (toTrash) "移到回收站" else "删除"
        Ops.start("$title ${targets.size} 项", { job ->
            job.stats.totalFiles = targets.size
            for (hit in targets) {
                if (job.stats.cancelled) break
                attempted += hit
                job.stats.current = hit.source.label(hit.path)
                if (toTrash) app.trash.moveToTrash(hit.path)
                else hit.source.delete(hit.path) { _, name ->
                    job.stats.current = name; !job.stats.cancelled
                }
                completed += hit
                job.stats.doneFiles++
            }
        }) { viewModelScope.launch {
            // Stop affected in-flight scans before removing results, so queued snapshots
            // cannot reintroduce a successfully deleted item.
            for (p in panes) {
                if (p.searchLoading && attempted.any { hit ->
                    (p.recentView && hit.source === app.local) || p.source.id == hit.source.id
                }) cancelSearch(p)
                fun removed(hit: SearchHit): Boolean = completed.any { target ->
                    target.source.id == hit.source.id && (target.path == hit.path ||
                        (target.entry.isDir && !target.entry.isLink && Paths.isInside(hit.path, target.path)))
                }
                val removedKeys = p.searchResults.filter(::removed).map { p.searchKey(it) }.toSet()
                p.searchResults.removeAll { removed(it) }
                p.searchSelected = p.searchSelected - removedKeys
                if (!p.searchMode && !p.trashView && !p.recentView && attempted.any { hit ->
                    hit.source.id == p.source.id && (hit.parentPath == p.path ||
                        (hit.entry.isDir && Paths.isInside(p.path, hit.path)))
                }) refresh(p)
            }
            if (attempted.isNotEmpty()) storageVersion++
        } }
    }

    /** Selects everything between the first and last selected items. */
    fun selectRange(pane: PaneState) {
        if (pane.searchMode) {
            val idx = pane.sortedSearchResults.withIndex().filter { pane.searchKey(it.value) in pane.searchSelected }.map { it.index }
            if (idx.size < 2) { say("先选中两个项目，再选择它们之间的全部"); return }
            pane.searchSelected = pane.sortedSearchResults.subList(idx.first(), idx.last() + 1).map { pane.searchKey(it) }.toSet()
            return
        }
        val idx = pane.visible.withIndex().filter { it.value.pathName in pane.selected }.map { it.index }
        if (idx.size < 2) {
            say("先选中两个文件，再选择它们之间的全部")
            return
        }
        pane.selected = pane.visible.subList(idx.first(), idx.last() + 1).map { it.pathName }.toSet()
    }

    enum class Period { DAY, WEEK, MONTH, YEAR }

    /** Selects files modified in the same day/week/... as the already selected ones. */
    fun selectSamePeriod(pane: PaneState, period: Period) {
        if (pane.searchMode) {
            val ref = pane.selectedSearchHits().ifEmpty { say("先选中一个项目作为参照"); return }
            fun periodKey(t: Long): Int {
                val c = DateCalendar.calendar(locale = java.util.Locale.getDefault()).apply { timeInMillis = t }
                val y = c.get(Calendar.YEAR)
                return when (period) {
                    Period.DAY -> y * 1000 + c.get(Calendar.DAY_OF_YEAR)
                    Period.WEEK -> c.get(Calendar.YEAR) * 100 + c.get(Calendar.WEEK_OF_YEAR)
                    Period.MONTH -> y * 100 + c.get(Calendar.MONTH)
                    Period.YEAR -> y
                }
            }
            val keys = ref.map { periodKey(it.entry.mtime) }.toSet()
            pane.searchSelected = pane.searchSelected + pane.sortedSearchResults.filter { periodKey(it.entry.mtime) in keys }.map { pane.searchKey(it) }
            return
        }
        val ref = pane.selectedEntries().ifEmpty {
            say("先选中一个文件作为参照")
            return
        }
        fun key(t: Long): Int {
            val c = DateCalendar.calendar(locale = java.util.Locale.getDefault()).apply { timeInMillis = t }
            val y = c.get(Calendar.YEAR)
            return when (period) {
                Period.DAY -> y * 1000 + c.get(Calendar.DAY_OF_YEAR)
                Period.WEEK -> c.get(Calendar.YEAR) * 100 + c.get(Calendar.WEEK_OF_YEAR)
                Period.MONTH -> y * 100 + c.get(Calendar.MONTH)
                Period.YEAR -> y
            }
        }
        val keys = ref.map { key(it.mtime) }.toSet()
        pane.selected = pane.selected + pane.visible.filter { key(it.mtime) in keys }.map { it.pathName }
    }

    fun selectByKeyword(pane: PaneState, keyword: String) {
        if (keyword.isBlank()) return
        if (pane.searchMode) pane.searchSelected = pane.searchSelected + pane.sortedSearchResults.filter { it.entry.name.contains(keyword, true) }.map { pane.searchKey(it) }
        else pane.selected = pane.selected + pane.visible.filter { it.name.contains(keyword, true) }.map { it.pathName }
    }

    // ---- file operations ----

    private fun io(errorPrefix: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Exception) {
                FileLog.w(errorPrefix, e)
                say(if (e is FsException) e.message!! else "$errorPrefix：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun applyHighlight(pane: PaneState, names: Set<String>) {
        if (names.isEmpty()) return
        viewModelScope.launch {
            pane.highlightSet = names
            pane.highlightTick++
            pane.reveal = names.first()
        }
    }

    fun clearHighlight(pane: PaneState) {
        viewModelScope.launch {
            pane.highlightSet = emptySet()
            pane.reveal = null
            // 可选：highlightTick 可以更新，通知 UI 变化
            pane.highlightTick++
        }
    }

    fun onArchiveFinished(targetPane: PaneState, topNames: Set<String>) {
        if (topNames.isNotEmpty()) {
            applyHighlight(targetPane, topNames)
        }
    }

    private fun warnWindowsName(name: String) {
        if (Paths.windowsNameRisk(name)) {
            Ops.warn("文件名兼容性警告", "名称「$name」不符合 Windows 文件命名规范，跨平台使用时可能出现问题。")
        }
    }

    fun create(
        pane: PaneState,
        name: String,
        folder: Boolean,
        onSuccess: () -> Unit = {},
        onError: (String) -> Unit = { say(it) },
    ) {
        val n = name.trim()
        if (n.isEmpty() || '/' in n) {
            onError("名称无效")
            return
        }
        val path = pane.source.newPath(pane.path, n)
        io(if (folder) "新建文件夹失败" else "新建文件失败") {
            try {
                if (pane.source.exists(path)) {
                    throw FsException("已存在同名文件或文件夹：$n")
                }
                if (folder) pane.source.mkdir(path) else pane.source.createFile(path)
            } catch (e: Exception) {
                val rawMsg = e.message.orEmpty()
                val errText = when {
                    "Operation not permitted" in rawMsg -> "操作不被允许"
                    "Read-only" in rawMsg -> "目标位置只读"
                    "No such file or directory" in rawMsg -> "上级目录不存在"
                    "File name too long" in rawMsg -> "文件名过长"
                    "Permission denied" in rawMsg -> "没有权限"
                    else -> rawMsg
                }
                withContext(Dispatchers.Main) {
                    onError(errText)
                }
                return@io
            }
            val created = try { pane.source.stat(path) } catch (e: Exception) {
                FileLog.w("新建成功后读取属性失败", e)
                null
            }
            withContext(Dispatchers.Main) {
                refreshShowing(pane.source, pane.path)
                val entryName = created?.pathName ?: n
                applyHighlight(pane, setOf(entryName))
                onSuccess()
                warnWindowsName(created?.name ?: n)
            }
        }
    }

    fun rename(
        pane: PaneState,
        e: FEntry,
        newName: String,
        onSuccess: () -> Unit = {},
        onError: (String) -> Unit = { say(it) },
    ) {
        val n = newName.trim()
        if (n.isEmpty() || '/' in n) {
            onError("名称无效")
            return
        }
        if (n == e.name) {
            onSuccess()
            return
        }

        val oldPath = Paths.join(pane.path, e.pathName)
        val newPath = pane.source.newPath(pane.path, n)
        io("重命名失败") {
            val renamed = try {
                // Check first so backends whose rename operation replaces an existing
                // destination cannot silently overwrite another item.
                // LocalSource handles case-only renames itself (e.g. name.txt -> NAME.txt).
                val isLocalCaseOnlyRename = pane.source === app.local &&
                    newPath.equals(oldPath, ignoreCase = true)
                if (!isLocalCaseOnlyRename && pane.source.exists(newPath)) {
                    throw FsException("已存在同名文件或文件夹：$n")
                }
                pane.source.rename(oldPath, n)
            } catch (e: Exception) {
                val rawMsg = e.message.orEmpty()
                val errText = when {
                    "Operation not permitted" in rawMsg -> "操作不被允许"
                    "Read-only" in rawMsg -> "目标位置只读"
                    "No such file or directory" in rawMsg -> "上级目录不存在"
                    "File name too long" in rawMsg -> "文件名过长"
                    "Permission denied" in rawMsg -> "没有权限"
                    else -> rawMsg
                }
                withContext(Dispatchers.Main) {
                    onError(errText)
                }
                return@io
            }
            val actualName = try { pane.source.stat(renamed)?.name ?: n } catch (e: Exception) {
                FileLog.w("重命名成功后读取属性失败", e)
                n
            }
            withContext(Dispatchers.Main) {
                refreshShowing(pane.source, pane.path)
                val entryName = Paths.name(renamed)
                applyHighlight(pane, setOf(entryName))
                onSuccess()
                warnWindowsName(actualName)
            }
        }
    }

    /** Swaps the names of two selected entries. */
    fun swapNames(pane: PaneState, a: FEntry, b: FEntry) {
        io("交换文件名失败") {
            val s = pane.source
            val tmp = Paths.freeName(".twinfile-swap", false) { s.exists(s.newPath(pane.path, it)) }
            val temporary = s.rename(Paths.join(pane.path, a.pathName), tmp)
            s.rename(Paths.join(pane.path, b.pathName), a.name)
            s.rename(temporary, b.name)
            withContext(Dispatchers.Main) {
                refreshShowing(s, pane.path)
                val newA = b.name
                val newB = a.name
                applyHighlight(pane, setOf(newA, newB))
            }
        }
    }

    fun canTrash(pane: PaneState): Boolean =
        prefs.trashEnabled && pane.source === app.local && app.trash.supports(pane.path + "/x")

    fun delete(pane: PaneState, entries: List<FEntry>, toTrash: Boolean) {
        val source = pane.source
        val dir = pane.path
        val paths = entries.map { Paths.join(dir, it.pathName) }
        pane.selected = emptySet()
        val title = if (toTrash) "移到回收站" else "删除"
        Ops.start("$title ${entries.size} 项", { job ->
            job.stats.totalFiles = paths.size
            for (p in paths) {
                if (job.stats.cancelled) break
                job.stats.current = source.label(p)
                if (toTrash) app.trash.moveToTrash(p)
                else source.delete(p) { _, name -> job.stats.current = name; !job.stats.cancelled }
                job.stats.doneFiles++
            }
        }) { viewModelScope.launch { refreshShowing(source, dir) } }
    }

    /** Copies or moves [entries] of [from] into the other pane's folder. */
    fun transfer(from: PaneState, entries: List<FEntry>, move: Boolean, toSamePane: Boolean = false) {
        val to = if (toSamePane) from else panes[1 - from.index]
        if (to.recentView || to.trashView) return say("请先在目标栏打开文件夹")
        if (!toSamePane && from.source === to.source && from.path == to.path && move) return say("两个窗口是同一个文件夹")
        from.selected = emptySet()

        runTransfer(from.source, from.path, entries, to.source, to.path, move) { createdNames ->
            applyHighlight(to, createdNames)
        }
    }
    private fun runTransfer(
        src: FileSource,
        srcDir: String,
        entries: List<FEntry>,
        dst: FileSource,
        dstDir: String,
        move: Boolean,
        onResult: (Set<String>) -> Unit
    ) {
        val paths = entries.map { Paths.join(srcDir, it.pathName) }
        val verb = if (move) "移动" else "复制"
        val clipToClear = if (move) clip else null

        Ops.start("$verb ${entries.size} 项到: ${dst.label(dstDir)}", { job ->
            val createdNames = Transfer(src, paths, dst, dstDir, move, prefs.keepMtime, job.stats) { job.ask(it) }.run()
            onResult(createdNames)
        }) {
            viewModelScope.launch {
                refreshShowing(src, srcDir)
                refreshShowing(dst, dstDir)
                if (clipToClear != null) {
                    clip = null
                }
            }
        }
    }

    // ---- clipboard (single-pane mode) ----

    /** Files picked with 复制/剪切, waiting to be pasted into some folder. */
    data class Clip(val source: FileSource, val dir: String, val entries: List<FEntry>, val move: Boolean)

    var clip by mutableStateOf<Clip?>(null)
    data class SearchClip(val hits: List<app.twinfile.fs.SearchHit>, val move: Boolean)
    var searchClip by mutableStateOf<SearchClip?>(null)

    fun toSearchClip(pane: PaneState, hits: List<app.twinfile.fs.SearchHit>, move: Boolean) {
        if (hits.isEmpty()) return
        clip = null
        searchClip = SearchClip(hits.toList(), move)
        pane.searchSelected = emptySet()
    }

    fun toClip(pane: PaneState, entries: List<FEntry>, move: Boolean) {
        searchClip = null
        clip = Clip(pane.source, pane.path, entries, move)
        pane.selected = emptySet()
    }

    fun paste(pane: PaneState) {
        if (pane.recentView || pane.trashView) return say("请先打开目标文件夹")
        searchClip?.let { pending ->
            transferSearchHitsTo(pane, pending.hits, pane, pending.move)
            return
        }
        val c = clip ?: return
        val sameDir = (c.source === pane.source && c.dir == pane.path)

        if (sameDir) {
            if (c.move) return say("文件已在这个文件夹")
        } else if (c.source === pane.source && c.entries.any {
                Paths.isInside(pane.path, Paths.join(c.dir, it.pathName)) && it.isDir
            }) {
            return say("不能粘贴到它自己里面")
        }

        // 统一一条路：同目录副本、跨目录复制/移动，全部走 runTransfer + 高亮回调
        runTransfer(
            src = c.source,
            srcDir = c.dir,
            entries = c.entries,
            dst = pane.source,
            dstDir = pane.path,
            move = c.move
        ) { createdNames ->
            applyHighlight(pane, createdNames)
        }
    }


    // ---- bookmarks & home ----

    fun addBookmark(pane: PaneState, entry: FEntry? = null) {
        if (entry != null && !entry.isDir) return say("只能为文件夹添加书签")
        val path = if (entry != null) Paths.join(pane.path, entry.pathName) else pane.path
        if (prefs.bookmarks.any { it.source == pane.source.id && it.path == path }) return say("已在书签中")
        prefs.update { bookmarks.add(0, Bookmark(pane.source.label(path), pane.source.id, path)) }
        say("已添加书签")
    }

    fun setHome(pane: PaneState) {
        if (!pane.source.phonePaths) return say("此位置请添加书签后访问")
        prefs.update { if (pane.index == 0) homeLeft = pane.path else homeRight = pane.path }
        say("已设为${if (pane.index == 0) "左" else "右"}窗口首页")
    }

    /** Shows a source's home folder in [pane]. */
    fun openSource(pane: PaneState, sourceId: String) = gateSource(sourceId) {
        val src = app.source(sourceId) ?: return@gateSource say("位置不可用")
        focus = pane.index
        open(pane, src.home(), src)
    }

    fun openBookmark(pane: PaneState, sourceId: String, path: String, isDir: Boolean = true) = gateSource(sourceId) {
        val src = app.source(sourceId) ?: return@gateSource say("位置不可用")
        focus = pane.index
        if (isDir) open(pane, path, src)
        else {
            pane.reveal = Paths.name(path)
            open(pane, Paths.parent(path) ?: "/", src)
            // Light it up instead of selecting, so a tap still opens it.
            applyHighlight(pane, setOf(Paths.name(path)))
        }
    }

    private companion object {
        val ARCHIVES = setOf("zip", "apk", "apks", "xapk", "jar")
        val VOLUME = Regex("""^/storage/(emulated/\d+|[^/]+)(/.*)?$""")
        const val SHIZUKU_REQUEST = 7
    }
}
