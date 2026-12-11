package app.twinfile.ui

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant

internal fun readMtime(path: Path): Instant = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant()

internal fun writeMtime(path: Path, time: Instant) {
    // Android NIO can corrupt negative fractional timestamps. Never attempt that rollback.
    if (time.epochSecond < 0 && time.nano != 0)
        throw IOException("无法安全恢复负数非整数秒修改时间")
    Files.setLastModifiedTime(path, FileTime.from(time))
}

internal fun isMtimeTruncated(target: Instant, saved: Instant): Boolean =
    target.nano == 0 && saved == Instant.ofEpochSecond(Math.floorDiv(target.epochSecond, 2L) * 2L)

/** Restore only after an attempted write; never hide rollback errors. */
internal fun changeMtime(path: Path, target: Instant): Instant {
    require(target.nano == 0)
    val original = readMtime(path)
    try {
        writeMtime(path, target)
        val saved = readMtime(path)
        if (saved != target && !isMtimeTruncated(target, saved))
            throw IOException("实际修改时间与目标不符：${mtimePreview(saved)}")
        return saved
    } catch (e: Exception) {
        val rollback = runCatching {
            if (readMtime(path) != original) {
                if (Files.isSymbolicLink(path)) throw IOException("项目已变为符号链接")
                writeMtime(path, original)
                if (readMtime(path) != original) throw IOException("恢复后的时间与原时间不符")
            }
        }
        val detail = if (rollback.isSuccess) "原修改时间已保留或恢复" else "回滚失败：${rollback.exceptionOrNull()?.message}"
        throw IOException("${e.message ?: "修改失败"}；$detail", e)
    }
}
