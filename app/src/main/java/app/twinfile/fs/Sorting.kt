package app.twinfile.fs

import java.text.Collator
import java.util.Locale

enum class SortBy { NAME, DATE, SIZE, TYPE }

data class SortSpec(val by: SortBy = SortBy.NAME, val reverse: Boolean = false)

/**
 * 自然排序：数字段自然序，非数字段使用中文拼音排序（Collator）
 */
object NaturalOrder : Comparator<String> {
    private val collator = Collator.getInstance(Locale.CHINA).apply {
        strength = Collator.PRIMARY // 忽略声调，浏览更友好
    }

    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]

            if (ca.isDigit() && cb.isDigit()) {
                // 数字段：沿用原自然数字逻辑
                val ei = run {
                    var p = i
                    while (p < a.length && a[p].isDigit()) p++
                    p
                }
                val ej = run {
                    var p = j
                    while (p < b.length && b[p].isDigit()) p++
                    p
                }
                val na = a.substring(i, ei).trimStart('0')
                val nb = b.substring(j, ej).trimStart('0')
                val cmp = if (na.length != nb.length) {
                    na.length - nb.length
                } else {
                    na.compareTo(nb)
                }
                if (cmp != 0) return cmp
                i = ei
                j = ej
                continue
            } else {
                // 收集连续非数字片段，整体比较
                val ei = run {
                    var p = i
                    while (p < a.length && !a[p].isDigit()) p++
                    p
                }
                val ej = run {
                    var p = j
                    while (p < b.length && !b[p].isDigit()) p++
                    p
                }
                val segA = a.substring(i, ei)
                val segB = b.substring(j, ej)
                val cmp = collator.compare(segA, segB)
                if (cmp != 0) return cmp
                i = ei
                j = ej
                continue
            }
        }
        // 其中一个串耗尽，比较剩余部分
        return collator.compare(a.substring(i), b.substring(j))
    }
}

/** Folders always come first; [SortSpec.reverse] flips the order inside each group. */
fun List<FEntry>.sortedBy(spec: SortSpec): List<FEntry> {
    val byName = Comparator<FEntry> { x, y ->
        val xHidden = x.name.startsWith('.')
        val yHidden = y.name.startsWith('.')
        if (xHidden != yHidden) {
            //隐藏在前
            return@Comparator if (xHidden) -1 else 1
        }
        NaturalOrder.compare(x.name, y.name)
    }
    val key: Comparator<FEntry> = when (spec.by) {
        SortBy.NAME -> byName
        SortBy.DATE -> compareByDescending<FEntry> { it.mtime }.then(byName)
        SortBy.SIZE -> compareByDescending<FEntry> { it.size }.then(byName)
        SortBy.TYPE -> compareBy<FEntry> { Paths.extension(it.name) }.then(byName)
    }
    val ordered = if (spec.reverse) key.reversed() else key
    return sortedWith(compareBy<FEntry> { !it.isDir }.then(ordered))
}
