package app.twinfile.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Save
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.imePadding
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.WrapText
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.twinfile.fs.FEntry
import app.twinfile.fs.FileSource
import app.twinfile.fs.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import androidx.compose.foundation.layout.safeDrawingPadding


/** What the full-screen viewer shows. */
sealed interface Viewer {
    data class Images(val source: FileSource, val dir: String, val items: List<FEntry>, val start: Int) : Viewer
    data class Text(val source: FileSource, val path: String, val entry: FEntry) : Viewer
}

@Composable
fun ImageViewer(v: Viewer.Images, close: () -> Unit, share: (File) -> Unit, openExternal: (File) -> Unit) {
    BackHandler(onBack = close)
    val pager = rememberPagerState(v.start) { v.items.size }
    var chrome by remember { mutableStateOf(true) }
    val maxPx = with(LocalDensity.current) {
        val c = LocalConfiguration.current
        maxOf(c.screenWidthDp, c.screenHeightDp).dp.roundToPx() * 2
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 1, key = { v.items[it].pathName }) { page ->
            val e = v.items[page]
            ZoomableImage(v.source, Paths.join(v.dir, e.pathName), e, maxPx) { chrome = !chrome }
        }
        if (chrome) {
            val e = v.items[pager.currentPage]
            val isLocal = v.source.id == "local"
            Row(
                Modifier.fillMaxWidth().background(Color(0x99000000)).safeDrawingPadding().padding(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = Color.White) }
                Column(Modifier.weight(1f)) {
                    Text(e.name, color = Color.White, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    Text("${Format.time(e.mtime)} · ${Format.size(e.size)} · ${pager.currentPage + 1}/${v.items.size}",
                        color = Color(0xCCFFFFFF), fontSize = 12.sp)
                }
                if (isLocal) {
                    val f = File(Paths.join(v.dir, e.pathName))
                    IconButton({ share(f) }) { Icon(Icons.Filled.Share, "分享", tint = Color.White) }
                    IconButton({ openExternal(f) }) { Icon(Icons.AutoMirrored.Filled.OpenInNew, "用其他应用打开", tint = Color.White) }
                }
            }
        }
    }
}

@Composable
private fun ZoomableImage(source: FileSource, path: String, e: FEntry, maxPx: Int, onTap: () -> Unit) {
    val bitmap by produceState<Result<Bitmap>?>(null, path) {
        value = withContext(Dispatchers.IO) { runCatching { decodeFull(source, path, e, maxPx) } }
    }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Box(
        Modifier.fillMaxSize()
            .pointerInput(Unit) { detectTapGestures(onTap = { onTap() }, onDoubleTap = {
                if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f
            }) }
            .pointerInput(Unit) {
                // Only claim gestures while zoomed or pinching, so the pager can still swipe.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val ev = awaitPointerEvent()
                        if (ev.changes.count { it.pressed } >= 2 || scale > 1f) {
                            scale = (scale * ev.calculateZoom()).coerceIn(1f, 8f)
                            offset = if (scale == 1f) Offset.Zero else offset + ev.calculatePan()
                            ev.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (ev.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        when (val r = bitmap) {
            null -> CircularProgressIndicator(color = Color.White)
            else -> r.onSuccess { bmp ->
                Image(bmp.asImageBitmap(), e.name, Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y
                })
            }.onFailure {
                Text("无法显示此图片", color = Color.White)
            }
        }
    }
}

private fun decodeFull(source: FileSource, path: String, e: FEntry, maxPx: Int): Bitmap {
    val bytes: ByteArray? = if (source.id == "local") null else source.openRead(path).use { it.readBytes() }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds) else BitmapFactory.decodeFile(path, bounds)
    var sample = 1
    while (bounds.outWidth / sample > maxPx || bounds.outHeight / sample > maxPx) sample *= 2
    val o = BitmapFactory.Options().apply { inSampleSize = sample }
    val bmp = if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) else BitmapFactory.decodeFile(path, o)
    return bmp ?: error("decode failed: ${e.name}")
}

private const val TEXT_LIMIT = 1024 * 1024

/** What the text viewer loaded: the text, its lines, the charset label and its line ending. */
private class TextDoc(val text: String, val lines: List<String>, val charset: String, val crlf: Boolean)

// Reject pathological input before handing it to Compose's text layout.
private fun validatePreview(text: String) {
    require(text.none { (it.code < 32 && it !in "\t\r\n") || it.code in 127..159 || it == '\uFFFD' }) {
        "文本包含异常字符或编码不受支持，请使用其他应用打开"
    }
    require(text.lineSequence().none { it.length > 65536 }) {
        "单行文本过长，无法安全预览，请使用其他应用打开"
    }
}

/**
 * Text preview of the first MiB, UTF-8 or GBK. Files up to that size can be edited in
 * place and saved back in the same encoding and line endings.
 */
@Composable
fun TextViewer(v: Viewer.Text, close: () -> Unit, openExternal: (() -> Unit)?, onSaved: () -> Unit = {}) {
    var wrap by remember { mutableStateOf(true) }
    val isMarkdown = Kinds.of(v.entry) == Kind.MARKDOWN
    var rendered by remember { mutableStateOf(isMarkdown) }
    var reload by remember { mutableIntStateOf(0) }
    val content by produceState<Result<TextDoc>?>(null, v.path, reload) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = v.source.openRead(v.path).use { input ->
                    val buf = ByteArray(TEXT_LIMIT)
                    var n = 0
                    while (n < buf.size) {
                        kotlin.coroutines.coroutineContext.ensureActive()
                        val r = input.read(buf, n, buf.size - n)
                        if (r < 0) break
                        n += r
                    }
                    buf.copyOf(n)
                }
                val (text, cs) = decodeText(bytes, v.entry.size > bytes.size)
                validatePreview(text)
                val lines = text.lines().let { if (it.size > 1 && it.last().isEmpty()) it.dropLast(1) else it }
                TextDoc(text, lines, cs, "\r\n" in text)
            }
        }
    }
    val doc = content?.getOrNull()
    // Editing needs the whole file in memory and a source we can write to.
    val editable = doc != null && v.entry.size <= TEXT_LIMIT && !v.source.readOnly && doc.charset in setOf("UTF-8", "GBK", "UTF-8 BOM")
    var editing by remember { mutableStateOf<androidx.compose.ui.text.input.TextFieldValue?>(null) }
    var saving by remember { mutableStateOf(false) }
    var askSave by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val dirty = editing != null && doc != null && editing!!.text != doc.text.replace("\r\n", "\n")

    fun save(then: () -> Unit) {
        val d = doc ?: return
        val text = editing?.text ?: return
        saving = true
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val out = if (d.crlf) text.replace("\n", "\r\n") else text
                    val bytes = when (d.charset) {
                        "GBK" -> out.toByteArray(Charset.forName("GBK"))
                        "UTF-8 BOM" -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + out.toByteArray(Charsets.UTF_8)
                        else -> out.toByteArray(Charsets.UTF_8)
                    }
                    v.source.openWrite(v.path, bytes.size.toLong()).use { it.write(bytes) }
                }
            }
            saving = false
            r.onSuccess {
                editing = null
                reload++
                onSaved()
                then()
            }.onFailure { error = "保存失败：${it.message ?: it.javaClass.simpleName}" }
        }
    }

    BackHandler {
        when {
            dirty -> askSave = true
            editing != null -> editing = null
            else -> close()
        }
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton({ if (dirty) askSave = true else if (editing != null) editing = null else close() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
            }
            Column(Modifier.weight(1f)) {
                Text((if (dirty) "● " else "") + v.entry.name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                val info = doc?.let { d ->
                    (if (editing != null) "编辑中 · " else "${d.lines.size} 行 · ") + d.charset +
                        (if (d.crlf) " · CRLF" else "") + if (v.entry.size > TEXT_LIMIT) " · 只显示前 1 MB" else ""
                } ?: Format.size(v.entry.size)
                Text(info, fontSize = 12.sp, color = LocalTwin.current.muted)
            }
            if (editing != null) {
                IconButton({ save {} }, enabled = dirty && !saving) { Icon(Icons.Filled.Save, "保存") }
            } else {
                if (isMarkdown) IconButton({ rendered = !rendered }) {
                    Icon(if (rendered) Icons.Filled.Code else Icons.AutoMirrored.Filled.Article, if (rendered) "查看源码" else "预览")
                }
                if (!rendered) IconButton({ wrap = !wrap }) { Icon(Icons.AutoMirrored.Filled.WrapText, "自动换行") }
                if (editable) IconButton({
                    editing = androidx.compose.ui.text.input.TextFieldValue(doc!!.text.replace("\r\n", "\n"))
                }) { Icon(Icons.Filled.Edit, "编辑") }
                if (openExternal != null) IconButton(openExternal) { Icon(Icons.AutoMirrored.Filled.OpenInNew, "用其他应用打开") }
            }
        }
        error?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
        val e = editing
        when {
            e != null -> androidx.compose.foundation.text.BasicTextField(
                e, { editing = it },
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
                textStyle = androidx.compose.ui.text.TextStyle(
                    fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 20.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
            )
            content == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else -> content!!.onSuccess { d ->
                val h = rememberScrollState()
                if (rendered) MarkdownView(d.text, Modifier.fillMaxSize())
                else SelectionContainer {
                    LazyColumn(Modifier.fillMaxSize().then(if (wrap) Modifier else Modifier.horizontalScroll(h)).padding(horizontal = 8.dp)) {
                        itemsIndexed(d.lines) { index, line ->
                            Row {
                                Text((index + 1).toString(), Modifier.padding(end = 8.dp), fontSize = 11.sp, color = LocalTwin.current.muted,
                                    fontFamily = FontFamily.Monospace)
                                Text(line, fontSize = 13.sp, fontFamily = FontFamily.Monospace, softWrap = wrap)
                            }
                        }
                    }
                }
            }.onFailure { Text("无法查看文本：${it.message ?: "未知错误"}", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
        }
    }

    if (askSave) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { askSave = false },
            title = { Text("保存修改？") },
            text = { Text(v.entry.name) },
            confirmButton = { androidx.compose.material3.TextButton({ askSave = false; save { editing = null } }) { Text("保存") } },
            dismissButton = {
                Row {
                    androidx.compose.material3.TextButton({ askSave = false; editing = null }) { Text("不保存") }
                    androidx.compose.material3.TextButton({ askSave = false }) { Text("继续编辑") }
                }
            },
        )
    }
}

/** Decode strictly; only tolerate an incomplete final sequence in a truncated preview. */
fun decodeText(bytes: ByteArray, truncated: Boolean = false): Pair<String, String> {
    fun strict(cs: Charset, start: Int = 0): String? {
        val decoder = cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            if (!truncated) decoder.decode(ByteBuffer.wrap(bytes, start, bytes.size - start)).toString()
            else {
                val out = java.nio.CharBuffer.allocate(bytes.size + 1)
                val result = decoder.decode(ByteBuffer.wrap(bytes, start, bytes.size - start), out, false)
                if (result.isError) result.throwException()
                out.flip().toString()
            }
        } catch (_: CharacterCodingException) { null }
    }
    fun byte(i: Int) = bytes[i].toInt() and 255
    fun required(cs: Charset, start: Int, label: String): Pair<String, String> =
        (strict(cs, start) ?: error("文本编码无效：$label")) to label
    if (bytes.size >= 4 && ((byte(0) == 255 && byte(1) == 254 && byte(2) == 0 && byte(3) == 0) ||
        (byte(0) == 0 && byte(1) == 0 && byte(2) == 254 && byte(3) == 255))) error("暂不支持 UTF-32 编码")
    if (bytes.size >= 2) {
        if (byte(0) == 255 && byte(1) == 254) return required(Charsets.UTF_16LE, 2, "UTF-16LE BOM")
        if (byte(0) == 254 && byte(1) == 255) return required(Charsets.UTF_16BE, 2, "UTF-16BE BOM")
        val pairs = minOf(bytes.size / 2, 2048)
        if (pairs >= 4) {
            val even = (0 until pairs).count { byte(it * 2) == 0 }
            val odd = (0 until pairs).count { byte(it * 2 + 1) == 0 }
            if (odd * 3 > pairs && even * 10 < pairs) return required(Charsets.UTF_16LE, 0, "UTF-16LE")
            if (even * 3 > pairs && odd * 10 < pairs) return required(Charsets.UTF_16BE, 0, "UTF-16BE")
        }
    }
    if (bytes.size >= 3 && byte(0) == 239 && byte(1) == 187 && byte(2) == 191)
        return required(Charsets.UTF_8, 3, "UTF-8 BOM")
    strict(Charsets.UTF_8)?.let { return it to "UTF-8" }
    strict(Charset.forName("GBK"))?.let { return it to "GBK" }
    error("无法识别文本编码，请使用其他应用打开")
}
