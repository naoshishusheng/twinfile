package app.twinfile.ui

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import app.twinfile.fs.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import android.provider.MediaStore
import java.text.Collator
import java.util.Locale

/** A file waiting for the user to pick an app in [OpenWithDialog]. */
data class OpenRequest(val file: File, val mime: String, val builtins: Map<ComponentName, Pair<String, () -> Unit>> = emptyMap(), val installOnly: Boolean = false)

/** Hands local files to other apps through our FileProvider. */
object Opener {
    fun mime(name: String): String {
        val ext = Paths.extension(name)
        return when (ext) {
            "apk" -> "application/vnd.android.package-archive"
            "apks", "xapk" -> "application/octet-stream"
            "md", "markdown" -> "text/markdown"
            "" -> "*/*"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        }
    }

    fun uri(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, context.packageName + ".files", file)

    private fun getMediaStoreUri(context: Context, file: File, mime: String): Uri? {
        val absPath = file.absolutePath
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DATA} = ?"
        val selectionArgs = arrayOf(absPath)

        val contentUri = when {
            mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            mime.startsWith("audio/") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else -> return null
        }

        return context.contentResolver.query(
            contentUri,
            projection,
            selection,
            selectionArgs,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(0)
                Uri.withAppendedPath(contentUri, id.toString())
            } else null
        }
    }

    fun uriForTarget(context: Context, file: File, mime: String, targetPackage: String?): Uri {
        val isMedia = mime.startsWith("image/")
                || mime.startsWith("video/")
                || mime.startsWith("audio/")

        if (isMedia) {
            val mediaUri = getMediaStoreUri(context, file, mime)
            if (mediaUri != null) {
                return mediaUri
            }
        }
        // 媒体库查不到，回落 FileProvider
        return uri(context, file)
    }

    fun viewIntent(context: Context, file: File, mime: String): Intent =
        viewIntent(context, file, mime, targetPackage = null)

    fun viewIntent(context: Context, file: File, mime: String, targetPackage: String?): Intent {
        val useUri = uriForTarget(context, file, mime, targetPackage)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(useUri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    fun defaultKey(file: File, mime: String) = Paths.extension(file.name).ifEmpty { mime }

    fun installIntent(context: Context, file: File): Intent = Intent(Intent.ACTION_INSTALL_PACKAGE)
        .setData(uri(context, file)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

    fun installHandlers(context: Context, file: File): List<android.content.pm.ResolveInfo> {
        @Suppress("DEPRECATION")
        return context.packageManager.queryIntentActivities(installIntent(context, file), PackageManager.MATCH_DEFAULT_ONLY)
            .filter { it.activityInfo.packageName != context.packageName }
            .distinctBy { it.activityInfo.packageName + "/" + it.activityInfo.name }
    }

    fun install(context: Context, file: File, component: ComponentName? = null): Boolean = runCatching {
        context.startActivity(installIntent(context, file).apply { this.component = component })
    }.isSuccess

    fun handlers(context: Context, file: File, mime: String): List<android.content.pm.ResolveInfo> {
        val pm = context.packageManager
        val collator = Collator.getInstance(Locale.CHINA)
        val lastComp = getLastHandler(context, file, mime)

        @Suppress("DEPRECATION")
        val list = pm.queryIntentActivities(viewIntent(context, file, mime), PackageManager.MATCH_ALL)
        val filtered = list.filter { it.activityInfo.packageName != context.packageName }
            .distinctBy { it.activityInfo.packageName + "/" + it.activityInfo.name }

        return filtered.sortedWith { a, b ->
            val compA = ComponentName(a.activityInfo.packageName, a.activityInfo.name)
            val compB = ComponentName(b.activityInfo.packageName, b.activityInfo.name)

            val aIsLast = compA == lastComp
            val bIsLast = compB == lastComp

            if (aIsLast && !bIsLast) return@sortedWith -1
            if (!aIsLast && bIsLast) return@sortedWith 1

            // 其余拼音排序
            val nameA = a.loadLabel(pm).toString()
            val nameB = b.loadLabel(pm).toString()
            collator.compare(nameA, nameB)
        }
    }

    fun launch(context: Context, file: File, mime: String, component: ComponentName?): Boolean {
        val targetPkg = component?.packageName
        val i = viewIntent(context, file, mime, targetPkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (component != null) i.component = component
        return try {
            context.startActivity(i)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun share(context: Context, files: List<File>) {
        if (files.isEmpty()) return
        val uris = ArrayList(files.map { uri(context, it) })
        val types = files.map { mime(it.name) }.distinct()
        val i = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }
        i.type = types.singleOrNull() ?: "*/*"
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(i, "分享").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private const val PREF_LAST_HANDLER = "last_handler"

    private fun lastHandlerKey(file: File, mime: String): String =
        "last_handler_ext_${defaultKey(file, mime)}"

    fun saveLastHandler(context: Context, file: File, mime: String, component: ComponentName) {
        context.getSharedPreferences(PREF_LAST_HANDLER, Context.MODE_PRIVATE)
            .edit()
            .putString(lastHandlerKey(file, mime), component.flattenToString())
            .apply()
    }

    fun getLastHandler(context: Context, file: File, mime: String): ComponentName? {
        val str = context.getSharedPreferences(PREF_LAST_HANDLER, Context.MODE_PRIVATE)
            .getString(lastHandlerKey(file, mime), null) ?: return null
        return ComponentName.unflattenFromString(str)
    }
}

private class AppChoice(val component: ComponentName, val label: String, val icon: ImageBitmap)

private val TYPES = listOf(
    "文本" to "text/plain", "图片" to "image/*", "音频" to "audio/*", "视频" to "video/*",
    "压缩包" to "application/zip", "其他" to "*/*",
)

/**
 * In-app chooser: tap an app to open; with 「始终使用」 checked (or a long press) it becomes the
 * default for this file type and later opens skip the dialog. 「类型」 opens the file as text,
 * image... when its real type has no handler.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun OpenWithDialog(req: OpenRequest, savedDefault: String?, setDefault: (String, ComponentName?) -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    var mime by remember(req) { mutableStateOf(req.mime) }
    val initialDefault = remember(req) { savedDefault.takeUnless { req.installOnly || (it?.let { value -> ComponentName.unflattenFromString(value) }?.let { c -> c.className.startsWith("builtin.") && c !in req.builtins } == true) } }
    var retained by remember(req) { mutableStateOf(initialDefault) }
    val initialLast = remember(req, mime) { if (req.installOnly) null else Opener.getLastHandler(context, req.file, mime) }
    var always by remember(req) { mutableStateOf(initialDefault != null) }
    var typeMenu by remember(req) { mutableStateOf(false) }
    val apps by produceState<List<AppChoice>?>(null, req, mime) {
        value = null
        value = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val px = (48 * context.resources.displayMetrics.density).toInt()
            val internal = if (!req.installOnly && mime == req.mime) req.builtins.map { (c, action) ->
                AppChoice(c, action.first, pm.getApplicationIcon(context.packageName).toBitmap(px, px).asImageBitmap())
            } else emptyList()
            internal + (if (req.installOnly) Opener.installHandlers(context, req.file) else Opener.handlers(context, req.file, mime)).map {
                AppChoice(
                    ComponentName(it.activityInfo.packageName, it.activityInfo.name),
                    it.loadLabel(pm).toString(),
                    it.loadIcon(pm).toBitmap(px, px).asImageBitmap(),
                )
            }
        }
    }
    val key = Opener.defaultKey(req.file, mime)
    fun pick(c: AppChoice, remember: Boolean) {
        if (req.installOnly) {
            if (Opener.install(context, req.file, c.component)) close()
            else android.widget.Toast.makeText(context, "无法启动安装程序", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val setsDefault = remember && retained == null && mime == req.mime
        val usesDefault = mime == req.mime && (setsDefault || c.component.flattenToString() == retained)
        if (setsDefault) setDefault(key, c.component)
        val builtin = req.builtins[c.component]
        if (builtin != null && mime == req.mime) {
            if (!usesDefault) {
                Opener.saveLastHandler(context, req.file, mime, c.component)
            }
            close()
            builtin.second()
            return
        }
        if (Opener.launch(context, req.file, mime, c.component)) {
            if (!usesDefault && mime == req.mime) {
                Opener.saveLastHandler(context, req.file, mime, c.component)
            }
        } else {
            Opener.launch(context, req.file, mime, null)
        }
        close()
    }
    AlertDialog(
        onDismissRequest = close,
        title = {
            Column {
                Text(if (req.installOnly) "安装" else "打开方式")
                Text(req.file.name, fontSize = 13.sp, color = LocalTwin.current.muted, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            }
        },
        text = {
            Column(Modifier.fillMaxWidth()) {
                when (val list = apps) {
                    null -> Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                        Text("正在查找应用…")
                    }
                    else -> if (list.isEmpty()) {
                        Text(if (req.installOnly) "没有可用的安装程序" else "没有能打开这种文件的应用。点「类型」换一种方式打开。", color = LocalTwin.current.muted)
                    } else {
                        LazyVerticalGrid(
                            GridCells.Fixed(4),
                            Modifier
                                .weight(1f, fill = false)
                                .heightIn(max = 320.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(list.sortedBy { c -> when {
                                mime == req.mime && c.component.flattenToString() == initialDefault -> 0
                                c.component == initialLast -> 1
                                c.component in req.builtins -> 2
                                else -> 3
                            } }, key = { it.component.flattenToString() }) { c ->
                                Column(
                                    Modifier.clip(RoundedCornerShape(12.dp))
                                        .background(if (mime == req.mime && c.component.flattenToString() == retained) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                                        .combinedClickable(onLongClick = { pick(c, always) }) { pick(c, always) }
                                        .padding(vertical = 6.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Image(c.icon, null, Modifier.size(44.dp))
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        c.label, fontSize = 11.sp, lineHeight = 13.sp, maxLines = 2,
                                        textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(0.dp))
                if (!req.installOnly && mime == req.mime) {
                    CheckRow(
                        if (Paths.extension(req.file.name).isNotEmpty())
                            "始终用此应用打开 .${Paths.extension(req.file.name)}"
                        else
                            "始终用此应用打开此类型",
                        always
                    ) { checked ->
                        always = checked
                        if (!checked && retained != null) { setDefault(key, null); retained = null }
                    }
                } else if (!req.installOnly) {
                    Text(
                        "按「${TYPES.firstOrNull { it.second == mime }?.first ?: mime}」打开，不会记住",
                        fontSize = 12.sp,
                        color = LocalTwin.current.muted
                    )
                }
            }
        },
        dismissButton = {
            if (!req.installOnly) Box {
                TextButton({ typeMenu = true }) { Text("类型") }
                DropdownMenu(typeMenu, { typeMenu = false }) {
                    TYPES.forEach { (label, m) -> DropdownMenuItem({ Text(label) }, { mime = m; typeMenu = false }) }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton({
                    if (!req.installOnly) { Opener.launch(context, req.file, mime, null); close() }
                    else if (Opener.install(context, req.file)) close()
                    else android.widget.Toast.makeText(context, "无法启动安装程序", android.widget.Toast.LENGTH_SHORT).show()
                }) { Text("系统选择") }
                TextButton(close) { Text("关闭") }
            }
        },
    )
}
