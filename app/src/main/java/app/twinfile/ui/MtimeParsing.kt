package app.twinfile.ui

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.Instant

internal fun parseMtimeParts(text: String): List<String>? {
    val s = text.trim().replace(Regex("^(?:原)?修改时间\\s*[:：]\\s*"), "").replace(Regex("(?<=:[0-9]{2})\\.[0-9]{1,9}$"), "")
    val numeric = Regex("^(\\d{4})([-/.])(\\d{1,2})\\2(\\d{1,2})[ T]+(\\d{1,2}):(\\d{1,2}):(\\d{1,2})$").matchEntire(s)
    val chinese = Regex("^(\\d{4})年\\s*(\\d{1,2})月\\s*(\\d{1,2})日\\s*(\\d{1,2})时\\s*(\\d{1,2})分\\s*(\\d{1,2})秒$").matchEntire(s)
    val parts = numeric?.let { listOf(1,3,4,5,6,7).map { i -> it.groupValues[i] } }
        ?: chinese?.groupValues?.drop(1) ?: return null
    return parts.takeIf { mtimeMillis(it) != null }?.mapIndexed { i, v -> v.padStart(if (i == 0) 4 else 2, '0') }
}

internal enum class MtimeParseMode(val label: String, val example: String) {
    DATE("格式化时间", "yyyy-MM-dd HH:mm:ss"),
    SECONDS("Unix 时间戳（秒）", "1767225600")
}

internal fun parseMtimeInstant(text: String, mode: MtimeParseMode): Instant? = runCatching {
    require(mode == MtimeParseMode.SECONDS)
    val s = text.trim()
    require(s.matches(Regex("[+-]?[0-9]+")))
    val instant = Instant.ofEpochSecond(s.toLong())
    require(instant.atZone(ZoneId.systemDefault()).year in 1..9999)
    instant
}.getOrNull()

internal fun mtimeMillis(parts: List<String>): Long? = runCatching {
    require(parts.size == 6 && parts.all { it.isNotEmpty() && it.all { c -> c in '0'..'9' } })
    val p = parts.map { it.toInt() }
    require(p[0] in 1..9999)
    val local = LocalDateTime.of(p[0], p[1], p[2], p[3], p[4], p[5])
    val offsets = ZoneId.systemDefault().rules.getValidOffsets(local)
    require(offsets.isNotEmpty())
    local.toInstant(offsets.first()).toEpochMilli()
}.getOrNull()

internal fun mtimePreview(time: Instant): String = time.atZone(ZoneId.systemDefault())
    .format(java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", java.util.Locale.US))
