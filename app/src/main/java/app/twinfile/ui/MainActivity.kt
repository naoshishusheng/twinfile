package app.twinfile.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.platform.LocalConfiguration
import app.twinfile.cloud.CloudAccount
import app.twinfile.cloud.CloudProvider
import app.twinfile.cloud.CloudLoginCancelled
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.twinfile.fs.FEntry
import app.twinfile.ops.Archive
import app.twinfile.ops.Ops
import app.twinfile.ops.ArchiveFormat
import java.io.File
import android.content.ComponentName

class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_LOCATE = "app.twinfile.LOCATE"
    }

    private val vm: MainViewModel by viewModels()
    /** SyncBoard's approval dialog; it needs a result-style launch to know who is asking. */
    private val syncBoardApproval = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        vm.syncBoardApproval?.invoke(r.resultCode == RESULT_OK)
        vm.syncBoardApproval = null
    }
    private var pendingLan: (() -> Unit)? = null
    private val lanPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val action = pendingLan
        pendingLan = null
        if (ok) action?.invoke()
        else Ops.warn("局域网权限", "未获得局域网访问权限，请在系统应用权限设置中允许附近设备访问后重试。")
    }

    private fun requireLan(host: String?, action: () -> Unit) {
        if (LocalNetworkPermission.granted(this)) { action(); return }
        lifecycleScope.launch {
            val local = host == null || withContext(Dispatchers.IO) { LocalNetworkPermission.localHost(host) }
            if (!local || LocalNetworkPermission.granted(this@MainActivity)) { action(); return@launch }
            if (pendingLan != null) return@launch
            pendingLan = action
            lanPermission.launch(LocalNetworkPermission.NAME)
        }
    }

    private var granted by mutableStateOf(false)
    private var showExtractConfirm by mutableStateOf(false)
    private var pendingExtractPane: PaneState? = null
    private var pendingExtractEntry: FEntry? = null
    private val googleAuthorization = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode != RESULT_OK) {
            vm.cloudBusy = false
            vm.cloudStatus = "已取消登录"
        } else {
            val token = runCatching { vm.app.cloud.auth.googleResult(result.data) }
            token.onSuccess(::finishGoogleLogin).onFailure { cloudLoginFailed() }
        }
    }

    private fun cloudLoginFailed(cause: Throwable? = null) {
        vm.cloudBusy = false
        vm.cloudStatus = if (cause is CloudLoginCancelled) "已取消登录" else "云盘登录失败，请检查网络、账号授权和应用配置后重试"
    }

    private fun finishGoogleLogin(token: String) {
        lifecycleScope.launch {
            try {
                val account = withContext(Dispatchers.IO) { vm.app.cloud.auth.identifyGoogle(token).also { vm.app.cloud.validate(it) } }
                vm.cloudConnected(account)
            } catch (_: Exception) { cloudLoginFailed() }
        }
    }

    private fun connectCloud(provider: CloudProvider) {
        if (vm.cloudBusy) return
        vm.cloudBusy = true
        vm.cloudStatus = null
        val auth = vm.app.cloud.auth
        if (provider == CloudProvider.GOOGLE) {
            auth.startGoogle(this, { pending ->
                try { googleAuthorization.launch(IntentSenderRequest.Builder(pending.intentSender).build()) }
                catch (_: Exception) { cloudLoginFailed() }
            }) { result -> result.onSuccess(::finishGoogleLogin).onFailure { cloudLoginFailed() } }
        } else lifecycleScope.launch {
            try {
                val client = withContext(Dispatchers.IO) { auth.microsoft() }
                auth.startMicrosoft(this@MainActivity, client) { result ->
                    lifecycleScope.launch {
                        try {
                            val account = result.getOrThrow()
                            withContext(Dispatchers.IO) { vm.app.cloud.validate(account) }
                            vm.cloudConnected(account)
                        } catch (e: Exception) { cloudLoginFailed(e) }
                    }
                }
            } catch (_: Exception) { cloudLoginFailed() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vm.lanGate = ::requireLan
        enableEdgeToEdge()
        preferHighRefreshRate()
        granted = hasStorage()
        handleLocate(intent)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        setContent {
            val prefs = vm.prefs
            val dark = isDark(DarkMode.of(prefs.darkMode))
            androidx.compose.runtime.LaunchedEffect(dark) {
                // Status/navigation bar icons follow the app's own light/dark choice.
                val style = if (dark) androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                else androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                enableEdgeToEdge(style, style)
            }
            TwinTheme(Palette.of(prefs.palette), DarkMode.of(prefs.darkMode)) {
                if (!granted) PermissionScreen(::requestStorage)
                else AppNav()
                vm.update?.let { UpdateDialog(vm, it) }
                val passwordRequest = Ops.jobs.firstNotNullOfOrNull { it.passwords.request }
                    ?: vm.archivePasswords.request
                passwordRequest?.let { ArchivePasswordDialog(it) }
                // 新增解压确认弹窗
                if (showExtractConfirm) {
                    ExtractConfirmDialog(
                        fileName = pendingExtractEntry?.name ?: "",
                        onDismiss = {
                            showExtractConfirm = false
                            pendingExtractPane = null
                            pendingExtractEntry = null
                        },
                        onConfirm = {
                            val p = pendingExtractPane
                            val entry = pendingExtractEntry
                            if (p != null && entry != null) {
                                actions.extract(p, entry, false)
                            }
                            showExtractConfirm = false
                            pendingExtractPane = null
                            pendingExtractEntry = null
                        }
                    )
                }

                androidx.compose.runtime.LaunchedEffect(vm.syncBoardApproval) {
                    if (vm.syncBoardApproval != null) {
                        try {
                            syncBoardApproval.launch(app.twinfile.pc.SyncBoardBridge.approvalIntent())
                        } catch (_: android.content.ActivityNotFoundException) {
                            vm.say("请先把 SyncBoard 更新到最新版本")
                            vm.syncBoardApproval = null
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLocate(intent)
    }

    /** From [LocateActivity]: show the file selected in the active pane. */
    private fun handleLocate(intent: Intent?) {
        val path = intent?.getStringExtra(EXTRA_LOCATE) ?: return
        intent.removeExtra(EXTRA_LOCATE)
        vm.viewer = null
        vm.locateTick++
        vm.openBookmark(vm.active, "local", path, isDir = File(path).isDirectory)
    }

    override fun onResume() {
        super.onResume()
        val now = hasStorage()
        if (now && !granted) vm.refreshAll()
        granted = now
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasStorage() && !granted) {
            granted = true
            vm.refreshAll()
        }
    }

    /**
     * Some ROMs (OriginOS among them) keep apps at 60 Hz unless the window asks for more.
     * Request the fastest mode that keeps the current resolution.
     */
    private fun preferHighRefreshRate() {
        @Suppress("DEPRECATION")
        val display = (if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay) ?: return
        val current = display.mode
        val best = display.supportedModes
            .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxByOrNull { it.refreshRate } ?: return
        if (best.refreshRate <= current.refreshRate + 1f && best.modeId == current.modeId) return
        window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
    }

    private fun hasStorage(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun requestStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
        }
    }

    @Composable
    fun PageSafeWrap(content: @Composable () -> Unit) {
        Column(
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .windowInsetsPadding(WindowInsets.safeDrawing)
        ) {
            content()
        }
    }

    @Composable
    private fun AppNav() {
        var screen by rememberSaveable { mutableStateOf(Screen.MAIN) }
        BackHandler(screen != Screen.MAIN) { screen = Screen.MAIN }
        androidx.compose.runtime.LaunchedEffect(vm.locateTick) { if (vm.locateTick > 0) screen = Screen.MAIN }
        val back = { screen = Screen.MAIN }
        when (screen) {
            Screen.MAIN -> {
                MainScreen(vm, { screen = it }, ::openFile, actions)
                when (val v = vm.viewer) {
                    is Viewer.Images -> ImageViewer(v, { vm.viewer = null },
                        share = { Opener.share(this, listOf(it)) }, openExternal = { openViewerFile(it) })
                    is Viewer.Text -> TextViewer(v, { vm.viewer = null },
                        openExternal = if (v.source === vm.app.local) ({ openViewerFile(File(v.path)) }) else null,
                        onSaved = { vm.refreshShowing(v.source, app.twinfile.fs.Paths.parent(v.path) ?: "/"); vm.say("已保存") })
                    null -> {}
                }
            }
            Screen.TRASH -> { androidx.compose.runtime.LaunchedEffect(Unit) { vm.showTrash(); screen = Screen.MAIN } }
            Screen.SETTINGS -> PageSafeWrap { SettingsScreen(vm, back) }
            Screen.APPS -> PageSafeWrap {
                AppsScreen(vm, back) { f ->
                    // Show the extracted file highlighted in the active pane.
                    screen = Screen.MAIN
                    vm.openBookmark(vm.active, "local", f.path, isDir = false)
                    vm.say("已提取到 ${f.parent}")
                }
            }
            Screen.NETWORK -> PageSafeWrap {
                NetworkScreen(vm, back) { c ->
                    screen = Screen.MAIN
                    vm.openSource(vm.active, c.sourceId)
                }
            }
            Screen.CLOUD -> PageSafeWrap {
                CloudScreen(vm, back, ::connectCloud) { account ->
                    screen = Screen.MAIN
                    vm.openSource(vm.active, account.sourceId)
                }
            }
            Screen.PC -> PageSafeWrap {
                PcScreen(vm, back) { pc ->
                    screen = Screen.MAIN
                    vm.openSource(vm.active, pc.sourceId)
                }
            }
        }
        vm.apkRequest?.let { req ->
            ApkInfoDialog(req, close = { vm.apkRequest = null },
                install = { vm.apkRequest = null; vm.openRequest = OpenRequest(req.file, Opener.mime(req.file.name), installOnly = true) },
                viewArchive = { vm.apkRequest = null; vm.openArchive(req.pane, req.file) },
                extractHere = if (req.pane.source === vm.app.local) ({
                    vm.apkRequest = null; pendingExtractPane = req.pane; pendingExtractEntry = req.entry; showExtractConfirm = true
                }) else null,
                extractOther = if (req.pane.source === vm.app.local && vm.prefs.dualPane && !vm.other.recentView && !vm.other.trashView && !vm.other.searchMode && vm.other.source === vm.app.local) ({
                    vm.apkRequest = null; actions.extract(req.pane, req.entry, true)
                }) else null)
        }
        vm.openRequest?.let { req ->
            OpenWithDialog(req, savedDefault = if (req.installOnly) null else vm.prefs.openers[Opener.defaultKey(req.file, req.mime)], setDefault = { k, c -> vm.prefs.update { if (c == null) openers.remove(k) else openers[k] = c.flattenToString() } },
                close = { vm.openRequest = null })
        }
    }

    override fun onDestroy() {
        vm.lanGate = null
        pendingLan = null
        super.onDestroy()
    }

    private fun openViewerFile(file: File) {
        val entry = vm.app.local.stat(file.path) ?: return
        val pane = PaneState(vm.focus, vm.app.local) { vm.prefs.showHidden }.apply { this.path = file.parent ?: "/" }
        requestOpen(pane, entry, true)
    }

    private fun openFile(pane: PaneState, e: FEntry) = requestOpen(pane, e, false)

    private fun requestOpen(pane: PaneState, e: FEntry, choose: Boolean) {
        vm.focus = pane.index
        if (pane.source === vm.app.local) vm.prefs.addRecent("local", app.twinfile.fs.Paths.join(pane.path, e.pathName), false)
        val source = pane.source
        val path = pane.path
        val origin = PaneState(pane.index, source) { vm.prefs.showHidden }.apply { this.path = path }
        vm.withLocalCopy(origin, e) { f ->
            val builtins = linkedMapOf<ComponentName, Pair<String, () -> Unit>>()
            fun add(id: String, label: String, action: () -> Unit) {
                builtins[ComponentName(packageName, "builtin.$id")] = label to action
            }
            val kind = Kinds.of(e)
            if (kind == Kind.IMAGE) add("image", "查看图片") {
                val images = if (pane.source === source && pane.path == path) pane.visible.filter { !it.isDir && Kinds.of(it) == Kind.IMAGE } else listOf(e)
                val items = if (images.any { it.pathName == e.pathName }) images else listOf(e)
                vm.viewer = Viewer.Images(source, path, items, items.indexOfFirst { it.pathName == e.pathName })
            }
            if (kind.textual || (e.size in 0..64 * 1024 && app.twinfile.fs.Paths.extension(e.name).isEmpty())) add("text", "查看文本内容") {
                vm.viewer = Viewer.Text(source, app.twinfile.fs.Paths.join(path, e.pathName), e)
            }
            if (app.twinfile.fs.Paths.extension(e.name) == "apk") add("apk", "APK 详细信息") { vm.viewer = null; vm.apkRequest = ApkRequest(origin, e, f) }
            if (app.twinfile.fs.Paths.extension(e.name) in setOf("zip", "apks", "xapk", "jar")) add("archive", "查看压缩包") { vm.viewer = null; vm.openArchive(origin, f) }
            if (source === vm.app.local && app.twinfile.fs.Paths.extension(e.name) != "apk" && Archive.format(e.name) != null) add("extract", "解压") {
                vm.viewer = null; pendingExtractPane = origin; pendingExtractEntry = e; showExtractConfirm = true
            }
            openExternal(f, choose, builtins)
        }
    }

    private fun openExternal(f: File, choose: Boolean, builtins: Map<ComponentName, Pair<String, () -> Unit>> = emptyMap()) {
        val mime = Opener.mime(f.name)
        if (vm.prefs.useSystemDefaultOpener) { Opener.launch(this, f, mime, null); return }
        val saved = vm.prefs.openers[Opener.defaultKey(f, mime)]?.let { ComponentName.unflattenFromString(it) }
        if (!choose && saved != null) {
            builtins[saved]?.let { it.second(); return }
            if (!saved.className.startsWith("builtin.") && Opener.launch(this, f, mime, saved)) return
        }
        vm.openRequest = OpenRequest(f, mime, builtins)
    }

    private val actions = object : FileActions {
        override fun openWith(pane: PaneState, e: FEntry) {
            requestOpen(pane, e, true)
        }

        override fun share(pane: PaneState, entries: List<FEntry>) {
            Opener.share(this@MainActivity, entries.map { localFile(pane, it) })
        }

        override fun compress(pane: PaneState, entries: List<FEntry>, name: String, format: ArchiveFormat, password: CharArray?) {
            val n = name.trim()
            if (n.isEmpty() || '/' in n || '\\' in n) {
                password?.fill('\u0000')
                return vm.say("名称无效")
            }
            val dir = pane.path
            val files = entries.map { localFile(pane, it) }
            pane.selected = emptySet()
            val createdNames = setOf(n)
            Ops.start("压缩为 $n", { job ->
                try {
                    Archive.compress(files, File(dir, n), job.stats, format, password)
                } finally {
                    password?.fill('\u0000')
                }
            }) {
                runOnUiThread {
                    vm.refreshShowing(vm.app.local, dir)
                    vm.onArchiveFinished(pane, createdNames)
                }
            }
        }

        override fun extract(pane: PaneState, e: FEntry, toOther: Boolean) {
            if (toOther && (vm.other.recentView || vm.other.trashView)) {
                vm.say("请先在目标栏打开文件夹")
                return
            }
            val zip = localFile(pane, e)
            val targetPane = if (toOther && vm.other.source === vm.app.local) vm.other else pane
            val targetPath = targetPane.path
            val destFile = File(targetPath)

            var topNames: Set<String> = emptySet()

            Ops.start("解压 ${e.name}", { job ->
                job.passwords.run(zip, { job.stats.cancelled }) { password ->
                    val res = Archive.extract(zip, destFile, job.stats, password)
                    topNames = res.topNames
                }
            }) {
                runOnUiThread {
                    vm.refreshShowing(targetPane.source, targetPath)
                    val visibleTarget = vm.panes[targetPane.index]
                    if (!visibleTarget.searchMode && !visibleTarget.recentView && !visibleTarget.trashView && visibleTarget.source === targetPane.source && visibleTarget.path == targetPath)
                        vm.onArchiveFinished(visibleTarget, topNames)
                }
            }
        }
    }
}

@Composable
private fun PermissionScreen(request: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("TwinFile", fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text(
            "文件管理器需要「所有文件访问权限」才能浏览和管理手机上的文件。\n文件只在本机处理，不会上传。",
            textAlign = TextAlign.Center, color = LocalTwin.current.muted,
        )
        Spacer(Modifier.height(24.dp))
        Button(request) { Text("授予权限") }
    }
}
