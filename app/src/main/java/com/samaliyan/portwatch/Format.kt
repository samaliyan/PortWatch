package com.samaliyan.portwatch

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Text for times and durations, in the app language. Pure, unit tested. */
object Format {
    fun interval(sec: Int): String = when {
        sec < 60 -> t("%ds", sec)
        sec % 3600 == 0 -> t("%d h", sec / 3600)
        sec % 60 == 0 -> t("%d min", sec / 60)
        else -> t("%dm %ds", sec / 60, sec % 60)
    }

    fun duration(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> t("%ds", s)
            s < 3600 -> t("%dm %ds", s / 60, s % 60)
            s < 86400 -> t("%dh %dm", s / 3600, (s % 3600) / 60)
            else -> t("%dd %dh", s / 86400, (s % 86400) / 3600)
        }
    }

    /** "just now", "12s ago", "5 min ago", "3 h ago", then the date. */
    fun ago(t0: Long, now: Long): String {
        val s = (now - t0) / 1000
        return when {
            s < 5 -> t("just now")
            s < 60 -> t("%ds ago", s)
            s < 3600 -> t("%d min ago", s / 60)
            s < 86400 -> t("%d h ago", s / 3600)
            else -> date(t0)
        }
    }

    private fun digits(s: String) = if (Lang.isFa) faDigits(s) else s

    fun clock(t0: Long): String = digits(SimpleDateFormat("HH:mm", Locale.US).format(Date(t0)))
    fun clockSec(t0: Long): String = digits(SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(t0)))

    /** Minutes after midnight as "07:30". */
    fun minutes(m: Int): String = digits(String.format(Locale.US, "%02d:%02d", m / 60, m % 60))

    /** "13 Dec 2026"; in Persian the Solar Hijri date, "۲۲ آذر ۱۴۰۵". */
    fun date(t0: Long): String {
        if (!Lang.isFa) return SimpleDateFormat("d MMM yyyy", Locale.US).format(Date(t0))
        val c = Calendar.getInstance().apply { timeInMillis = t0 }
        val j = Jalali.of(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
        return faDigits("${j.day} ${Jalali.MONTHS[j.month - 1]} ${j.year}")
    }

    /** "14:30" today, else "14 Dec 2026 14:30" (Solar Hijri in Persian). */
    fun at(t0: Long, now: Long): String {
        val a = Calendar.getInstance().apply { timeInMillis = t0 }
        val b = Calendar.getInstance().apply { timeInMillis = now }
        val today = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
        return if (today) clock(t0) else date(t0) + " " + clock(t0)
    }

    /** "Today", "Yesterday" or the date, for grouping history. */
    fun day(t0: Long, now: Long): String {
        val a = Calendar.getInstance().apply { timeInMillis = t0 }
        val b = Calendar.getInstance().apply { timeInMillis = now }
        val sameYear = a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
        val diff = b.get(Calendar.DAY_OF_YEAR) - a.get(Calendar.DAY_OF_YEAR)
        return when {
            sameYear && diff == 0 -> t("Today")
            sameYear && diff == 1 -> t("Yesterday")
            else -> date(t0)
        }
    }

    /** "99.95%" with as many decimals as needed to not round a failure away to 100%. */
    fun percent(ups: Int, total: Int): String {
        if (total <= 0) return "–"
        val p = ups * 100.0 / total
        val text = when {
            ups == total -> "100"
            p >= 99.995 -> "99.99"
            p >= 99 -> String.format(Locale.US, "%.2f", Math.floor(p * 100) / 100)
            else -> String.format(Locale.US, "%.1f", Math.floor(p * 10) / 10)
        }.let { if ('.' in it) it.trimEnd('0').trimEnd('.') else it }
        return if (Lang.isFa) faDigits(text).replace('.', '٫') + "٪" else "$text%"
    }
}

/** Gregorian to Solar Hijri (the Iranian calendar). Pure, unit tested. */
object Jalali {
    data class Date(val year: Int, val month: Int, val day: Int)

    val MONTHS = listOf(
        "فروردین", "اردیبهشت", "خرداد", "تیر", "مرداد", "شهریور",
        "مهر", "آبان", "آذر", "دی", "بهمن", "اسفند",
    )

    /** Standard arithmetic conversion, exact for 1900–2100. */
    fun of(gy: Int, gm: Int, gd: Int): Date {
        val gDays = intArrayOf(0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334)
        val gy2 = if (gm > 2) gy + 1 else gy
        var days = 355666 + 365 * gy + (gy2 + 3) / 4 - (gy2 + 99) / 100 + (gy2 + 399) / 400 + gd + gDays[gm - 1]
        var jy = -1595 + 33 * (days / 12053)
        days %= 12053
        jy += 4 * (days / 1461)
        days %= 1461
        if (days > 365) {
            jy += (days - 1) / 365
            days = (days - 1) % 365
        }
        val jm = if (days < 186) 1 + days / 31 else 7 + (days - 186) / 30
        val jd = 1 + if (days < 186) days % 31 else (days - 186) % 30
        return Date(jy, jm, jd)
    }
}

/** One outage of one check: from a "down" event to the next "up" event (or still going). */
data class Outage(
    val serverId: String,
    val serverName: String,
    val target: String,
    val start: Long,
    val end: Long?,
    val detail: String,
)

object Outages {
    /**
     * Builds outages from events (any order). Newest first; ongoing ones keep end = null.
     * An unfinished outage of a check that no longer exists ([alive] is false) is left out:
     * it can never end, so it would show as "down" forever.
     */
    fun from(events: List<Event>, alive: (serverId: String, target: String) -> Boolean = { _, _ -> true }): List<Outage> {
        val open = HashMap<String, Event>()
        val out = ArrayList<Outage>()
        for (e in events.sortedBy { it.time }) {
            val k = e.serverId + "|" + e.target
            if (!e.ok) {
                if (k !in open) open[k] = e
            } else {
                open.remove(k)?.let { d -> out += Outage(d.serverId, e.serverName, d.target, d.time, e.time, d.detail) }
            }
        }
        open.values.filter { alive(it.serverId, it.target) }
            .forEach { d -> out += Outage(d.serverId, d.serverName, d.target, d.time, null, d.detail) }
        return out.sortedByDescending { it.start }
    }
}
