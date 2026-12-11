package app.twinfile.ui

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.util.Date
import java.text.SimpleDateFormat

/** The legacy Java hybrid calendar, with the standard 1582 cutover. */
internal object DateCalendar {
    fun calendar(zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.US): GregorianCalendar =
        GregorianCalendar(zone, locale).apply { isLenient = false }

    fun formatter(pattern: String): SimpleDateFormat = SimpleDateFormat(pattern, Locale.US).apply {
        calendar = DateCalendar.calendar()
    }

    fun format(formatter: SimpleDateFormat, millis: Long): String = synchronized(formatter) {
        formatter.timeZone = TimeZone.getDefault()
        formatter.format(Date(millis))
    }

    fun parts(millis: Long): List<String> {
        val c = calendar().apply { timeInMillis = millis }
        return listOf(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH),
            c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND))
            .mapIndexed { i, v -> v.toString().padStart(if (i == 0) 4 else 2, '0') }
    }

    fun supported(millis: Long): Boolean = calendar().apply { timeInMillis = millis }.let {
        it.get(Calendar.ERA) == GregorianCalendar.AD && it.get(Calendar.YEAR) in 1..9999
    }

    fun millis(p: List<Int>): Long = calendar().apply {
        clear()
        set(Calendar.ERA, GregorianCalendar.AD)
        set(p[0], p[1] - 1, p[2], p[3], p[4], p[5])
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}
