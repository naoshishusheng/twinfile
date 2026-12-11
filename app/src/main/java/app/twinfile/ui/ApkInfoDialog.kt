package app.twinfile.ui

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import app.twinfile.fs.FEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

data class ApkRequest(val pane: PaneState, val entry: FEntry, val file: File)
private data class ApkDetails(val pkg: PackageInfo, val label: String, val icon: ImageBitmap?, val status: String, val subjects: String?, val hashes: String?)
@Suppress("DEPRECATION")
private fun version(p: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()
@Suppress("DEPRECATION")
private fun readApk(context: Context, file: File): ApkDetails {
    val pm = context.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val p = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: error("无法解析安装包信息")
    val ai = p.applicationInfo ?: error("无法解析应用信息")
    ai.sourceDir = file.absolutePath
    ai.publicSourceDir = file.absolutePath
    val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(p.packageName)
    val icon = runCatching { val px = (48 * context.resources.displayMetrics.density).toInt(); ai.loadIcon(pm).toBitmap(px, px).asImageBitmap() }.getOrNull()
    val installed = try { pm.getPackageInfo(p.packageName, 0) } catch (_: PackageManager.NameNotFoundException) { null }
    val status = when {
        installed == null -> "未安装"
        version(p) > version(installed) -> "已安装 · 安装包版本较新"
        version(p) < version(installed) -> "已安装 · 安装包版本较旧"
        else -> "已安装 · 相同版本"
    }
    val sigs = if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else p.signatures
    val bytes = sigs.orEmpty().map { it.toByteArray() }
    val subjects = bytes.mapNotNull { runCatching { (CertificateFactory.getInstance("X.509").generateCertificate(it.inputStream()) as X509Certificate).subjectX500Principal.name }.getOrNull() }
    val hashes = bytes.map { MessageDigest.getInstance("SHA-256").digest(it).joinToString(":") { b -> "%02X".format(b) } }
    return ApkDetails(p, label, icon, status, subjects.joinToString("\n"), hashes.joinToString("\n"))
}

@Composable
fun ApkInfoDialog(req: ApkRequest, close: () -> Unit, install: () -> Unit, viewArchive: () -> Unit, extractHere: (() -> Unit)?, extractOther: (() -> Unit)?) {
    val context = LocalContext.current
    var menu by remember(req) { mutableStateOf(false) }
    val result by produceState<Result<ApkDetails>?>(null, req) {
        value = withContext(Dispatchers.IO) { runCatching { readApk(context, req.file) } }
    }
    val d = result?.getOrNull()
    AlertDialog(onDismissRequest = close,
        icon = { val icon = d?.icon; if (icon != null) Image(icon, null, Modifier.size(48.dp)) else Icon(Icons.Filled.Android, null, Modifier.size(48.dp), tint = LocalTwin.current.apk) },
        title = { Text(d?.label ?: req.entry.name, maxLines = 2) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (result == null) Text("正在解析安装包…")
                else if (d == null) Text("无法解析安装包信息")
                if (d != null) {
                    AppDetailRow("包名", d.pkg.packageName)
                    AppDetailRow("版本", "${d.pkg.versionName ?: ""} (${version(d.pkg)})")
                }
                AppDetailRow("安装包", Format.size(req.file.length()))
                d?.pkg?.applicationInfo?.let { ai ->
                    AppDetailRow("目标系统", "API ${ai.targetSdkVersion}")
                    if (Build.VERSION.SDK_INT >= 24) AppDetailRow("最低系统", "API ${ai.minSdkVersion}")
                }
                AppDetailRow("安装状态", d?.status)
                AppDetailRow("APK 路径", req.pane.source.displayPath(app.twinfile.fs.Paths.join(req.pane.path, req.entry.pathName)))
                AppDetailRow("签名", d?.subjects)
                AppDetailRow("SHA-256", d?.hashes)
            }
        },
        confirmButton = { TextButton(install, enabled = d != null) { Text("安装") } },
        dismissButton = {
            Box {
                TextButton({ menu = true }) { Text("更多") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text("查看压缩包") }, { menu = false; viewArchive() })
                    if (extractHere != null) DropdownMenuItem({ Text("解压到此处") }, { menu = false; extractHere() })
                    if (extractOther != null) DropdownMenuItem({ Text("解压到另一栏") }, { menu = false; extractOther() })
                }
            }
        })
}
