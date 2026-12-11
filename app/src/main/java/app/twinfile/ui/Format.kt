package app.twinfile.ui


object Format {
    private val short = DateCalendar.formatter("yy-MM-dd HH:mm")
    private val full = DateCalendar.formatter("yyyy-MM-dd HH:mm:ss")

    fun size(bytes: Long): String {
        if (bytes < 0) return ""
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = bytes / 1024.0
        var i = 0
        while (v >= 1024 && i < units.size - 1) {
            v /= 1024
            i++
        }
        return if (v >= 100) "%.0f %s".format(v, units[i]) else "%.1f %s".format(v, units[i])
    }

    fun time(ms: Long, known: Boolean = false): String = if (!known && ms <= 0) "" else DateCalendar.format(short, ms)
    fun fullTime(ms: Long, known: Boolean = false): String = if (!known && ms <= 0) "" else DateCalendar.format(full, ms)

    fun bytesExact(bytes: Long): String = "%,d 字节".format(bytes)
}
