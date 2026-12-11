package app.twinfile.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.twinfile.fs.SearchHit
import app.twinfile.fs.LocalSource
import java.time.ZoneId
import java.time.Instant

internal fun canEditMtime(hits: List<SearchHit>) = hits.isNotEmpty() && hits.all {
    it.source is LocalSource && !it.entry.isLink
}

@Composable
internal fun EditMtimeDialog(vm: MainViewModel, hits: List<SearchHit>, initial: Long?, close: () -> Unit, updated: () -> Unit) {
    val start = remember { Instant.ofEpochMilli(initial ?: System.currentTimeMillis()).atZone(ZoneId.systemDefault()) }
    var parts by remember { mutableStateOf(listOf(start.year, start.monthValue, start.dayOfMonth, start.hour, start.minute, start.second).mapIndexed { i, v -> v.toString().padStart(if (i == 0) 4 else 2, '0') }) }
    var mode by remember { mutableStateOf(MtimeParseMode.values().firstOrNull { it.name == vm.prefs.mtimeParseMode } ?: MtimeParseMode.DATE) }
    var menuExpanded by remember { mutableStateOf(false) }
    var raw by remember { mutableStateOf(if (mode == MtimeParseMode.SECONDS) start.toEpochSecond().toString() else "") }
    var invalidRaw by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val parsedInstant = if (mode == MtimeParseMode.DATE) null else parseMtimeInstant(raw, mode)
    val timestamp = if (mode == MtimeParseMode.DATE) mtimeMillis(parts)?.let { Instant.ofEpochMilli(it) } else parsedInstant
    val original by produceState<Instant?>(null, hits) {
        val hit = hits.singleOrNull()
        if (hit != null) value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { java.nio.file.Files.getLastModifiedTime(java.io.File(hit.path).toPath()).toInstant() }.getOrNull()
        }
    }
    fun submit(time: Instant) {
        if (busy) return
        busy = true
        vm.editModificationTime(hits, time) { updated(); close() }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text("变更修改时间") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(hits.singleOrNull()?.entry?.name ?: "已选中 ${hits.size} 项")
                if (initial != null) {
                    SelectionContainer {
                        Row {
                            DisableSelection { Text("原修改时间：") }
                            Text(mtimePreview(original ?: Instant.ofEpochMilli(initial)))
                        }
                    }
                }
                Box(Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { menuExpanded = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("解析格式：${mode.label} ▾")
                    }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        MtimeParseMode.values().forEach { option ->
                            DropdownMenuItem(text = { Text(option.label) }, onClick = {
                                menuExpanded = false
                                if (mode != option) {
                                    val current = timestamp?.takeUnless { invalidRaw }
                                    if (option == MtimeParseMode.SECONDS) {
                                        raw = current?.epochSecond?.toString() ?: ""
                                    } else {
                                        if (current != null) {
                                            val local = current.atZone(ZoneId.systemDefault())
                                            parts = listOf(local.year, local.monthValue, local.dayOfMonth, local.hour, local.minute, local.second)
                                                .mapIndexed { i, v -> v.toString().padStart(if (i == 0) 4 else 2, '0') }
                                        }
                                        raw = ""
                                    }
                                    mode = option
                                    vm.prefs.update { mtimeParseMode = option.name }
                                    invalidRaw = false
                                }
                            })
                        }
                    }
                }
                OutlinedTextField(raw, { value ->
                    raw = value
                    if (mode == MtimeParseMode.DATE) {
                        val parsed = parseMtimeParts(value)
                        invalidRaw = value.isNotBlank() && parsed == null
                        if (parsed != null) parts = parsed
                    } else invalidRaw = value.isNotBlank() && parseMtimeInstant(value, mode) == null
                }, modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                    label = { Text(if (mode == MtimeParseMode.DATE) "快速输入时间（可选）" else "输入时间戳") },
                    placeholder = { Text(mode.example) }, isError = invalidRaw)
                if (invalidRaw) Text("时间格式或日期有误", color = MaterialTheme.colorScheme.error)
                if (mode == MtimeParseMode.DATE) {
                    if (!invalidRaw && raw.isNotBlank()) Text("解析成功，已填充下方时间")
                    val labels = listOf("年", "月", "日", "时", "分", "秒")
                    repeat(2) { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            repeat(3) { col ->
                                val i = row * 3 + col
                                OutlinedTextField(parts[i], { v ->
                                    if (v.length <= (if (i == 0) 4 else 2) && v.all { it in '0'..'9' }) {
                                        parts = parts.mapIndexed { j, old -> if (j == i) v else old }
                                        raw = ""; invalidRaw = false
                                    }
                                }, modifier = Modifier.weight(1f), enabled = !busy, singleLine = true,
                                    label = { Text(labels[i]) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                            }
                        }
                    }
                    if (timestamp == null && !invalidRaw) Text("日期或时间无效", color = MaterialTheme.colorScheme.error)
                } else {
                    Text("对应日期时间（设备时区，仅供预览）")
                    parsedInstant?.let { time ->
                        SelectionContainer { Text(mtimePreview(time)) }
                    }
                    Text("实际保存以时间戳为准，精度取决于文件系统。")
                }
                Text("仅修改选中项目自身的修改时间。")
                TextButton({ submit(Instant.ofEpochSecond(Instant.now().epochSecond)) }, enabled = !busy) { Text("设为当前时间") }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton({ timestamp?.let { submit(it) } }, enabled = !busy && !invalidRaw && timestamp != null) { Text("确定") } },
        dismissButton = { TextButton(close, enabled = !busy) { Text("取消") } }
    )
}
