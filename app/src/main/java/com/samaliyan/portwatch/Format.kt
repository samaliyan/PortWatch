package com.samaliyan.portwatch

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Text for times and durations. Pure, unit tested. */
object Format {
    fun interval(sec: Int): String = when {
        sec < 60 -> "${sec}s"
        sec % 3600 == 0 -> "${sec / 3600} h"
        sec % 60 == 0 -> "${sec / 60} min"
        else -> "${sec / 60}m ${sec % 60}s"
    }

    fun duration(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m ${s % 60}s"
            s < 86400 -> "${s / 3600}h ${(s % 3600) / 60}m"
            else -> "${s / 86400}d ${(s % 86400) / 3600}h"
        }
    }

    /** "just now", "12s ago", "5 min ago", "3 h ago", then the date. */
    fun ago(t: Long, now: Long): String {
        val s = (now - t) / 1000
        return when {
            s < 5 -> "just now"
            s < 60 -> "${s}s ago"
            s < 3600 -> "${s / 60} min ago"
            s < 86400 -> "${s / 3600} h ago"
            else -> date(t)
        }
    }

    fun clock(t: Long): String = SimpleDateFormat("HH:mm", Locale.US).format(Date(t))
    fun clockSec(t: Long): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(t))
    fun date(t: Long): String = SimpleDateFormat("d MMM yyyy", Locale.US).format(Date(t))

    /** "Today", "Yesterday" or the date, for grouping history. */
    fun day(t: Long, now: Long): String {
        val a = Calendar.getInstance().apply { timeInMillis = t }
        val b = Calendar.getInstance().apply { timeInMillis = now }
        val sameYear = a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
        val diff = b.get(Calendar.DAY_OF_YEAR) - a.get(Calendar.DAY_OF_YEAR)
        return when {
            sameYear && diff == 0 -> "Today"
            sameYear && diff == 1 -> "Yesterday"
            else -> date(t)
        }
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
