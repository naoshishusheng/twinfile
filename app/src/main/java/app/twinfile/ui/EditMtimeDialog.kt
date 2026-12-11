package app.twinfile.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.twinfile.fs.SearchHit
import app.twinfile.fs.LocalSource
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.Instant

internal fun canEditMtime(hits: List<SearchHit>) = hits.isNotEmpty() && hits.all {
    it.source is LocalSource && !it.entry.isLink
}

internal fun parseMtimeParts(text: String): List<String>? {
    val s = text.trim().replace(Regex("^修改时间\\s*[:：]\\s*"), "")
    val numeric = Regex("^(\\d{4})([-/.])(\\d{1,2})\\2(\\d{1,2})[ T]+(\\d{1,2}):(\\d{1,2}):(\\d{1,2})$").matchEntire(s)
    val chinese = Regex("^(\\d{4})年\\s*(\\d{1,2})月\\s*(\\d{1,2})日\\s*(\\d{1,2})时\\s*(\\d{1,2})分\\s*(\\d{1,2})秒$").matchEntire(s)
    val parts = numeric?.let { listOf(1,3,4,5,6,7).map { i -> it.groupValues[i] } }
        ?: chinese?.groupValues?.drop(1) ?: return null
    return parts.takeIf { mtimeMillis(it) != null }?.mapIndexed { i, v -> v.padStart(if (i == 0) 4 else 2, '0') }
}

internal fun mtimeMillis(parts: List<String>): Long? = runCatching {
    require(parts.size == 6 && parts.all { it.isNotEmpty() && it.all { c -> c in '0'..'9' } })
    val p = parts.map { it.toInt() }
    require(p[0] in 1..9999)
    val local = LocalDateTime.of(p[0], p[1], p[2], p[3], p[4], p[5])
    val offsets = ZoneId.systemDefault().rules.getValidOffsets(local)
    require(offsets.isNotEmpty())
    local.toInstant(offsets.first()).toEpochMilli().also { require(it >= 0) }
}.getOrNull()

@Composable
internal fun EditMtimeDialog(vm: MainViewModel, hits: List<SearchHit>, initial: Long?, close: () -> Unit, updated: () -> Unit) {
    val start = remember { Instant.ofEpochMilli(initial?.takeIf { it > 0 } ?: System.currentTimeMillis()).atZone(ZoneId.systemDefault()) }
    var parts by remember { mutableStateOf(listOf(start.year, start.monthValue, start.dayOfMonth, start.hour, start.minute, start.second).mapIndexed { i, v -> v.toString().padStart(if (i == 0) 4 else 2, '0') }) }
    var raw by remember { mutableStateOf("") }
    var invalidRaw by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val timestamp = mtimeMillis(parts)
    fun submit(time: Long) {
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
                if (initial != null) Text("原修改时间：${Format.fullTime(initial)}")
                OutlinedTextField(raw, { value ->
                    raw = value
                    val parsed = parseMtimeParts(value)
                    invalidRaw = value.isNotBlank() && parsed == null
                    if (parsed != null) parts = parsed
                }, modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                    label = { Text("快速输入时间（可选）") }, placeholder = { Text("yyyy-MM-dd HH:mm:ss") }, isError = invalidRaw)
                if (invalidRaw) Text("时间格式或日期有误", color = MaterialTheme.colorScheme.error)
                else if (raw.isNotBlank()) Text("解析成功，已填充下方时间")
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
                if (timestamp == null && !invalidRaw) Text("日期或时间无效（须为 Unix 纪元之后的有效时间）", color = MaterialTheme.colorScheme.error)
                Text("仅修改选中项目自身的修改时间。")
                TextButton({ submit(System.currentTimeMillis()) }, enabled = !busy) { Text("设为当前时间") }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton({ timestamp?.let { submit(it) } }, enabled = !busy && !invalidRaw && timestamp != null) { Text("确定") } },
        dismissButton = { TextButton(close, enabled = !busy) { Text("取消") } }
    )
}
