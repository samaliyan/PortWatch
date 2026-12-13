package com.samaliyan.portwatch

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

/** App language. [System] follows the phone. */
enum class Language(val code: String) {
    System("system"), English("en"), Persian("fa");

    companion object {
        fun of(code: String?) = entries.firstOrNull { it.code == code } ?: System
    }
}

/**
 * Translation. Every user-visible text is written in English in the code and wrapped in [t];
 * the Persian text comes from [Fa.strings]. A unit test checks that every [t] text has a translation.
 *
 * Kept in plain Kotlin (not Android resources) so the same texts work in screens, notifications,
 * the widget and unit tests, and the language can change without restarting the app.
 */
object Lang {
    /** Snapshot state: every composable that shows a text recomposes when the language changes. */
    var setting by mutableStateOf(Language.System)

    val isFa: Boolean
        get() = when (setting) {
            Language.Persian -> true
            Language.English -> false
            Language.System -> Locale.getDefault().language.let { it == "fa" || it == "per" }
        }
}

/** ASCII digits to Persian ones. */
fun faDigits(s: String): String = buildString(s.length) {
    for (c in s) append(if (c in '0'..'9') '۰' + (c - '0') else c)
}

/**
 * Translated [key], with `%s` / `%d` replaced by [args] in order. In Persian, numbers given as
 * arguments are written with Persian digits; text arguments (host names, ports in labels) are kept.
 */
fun t(key: String, vararg args: Any?): String = Tr.format(if (Lang.isFa) Fa.strings[key] ?: key else key, Lang.isFa, *args)

object Tr {
    /**
     * In Persian, wraps a piece that may be Latin (a name, a host) in a Unicode isolate, so it does not
     * turn the line left to right or pull a neighbouring number to its side.
     */
    fun iso(s: String): String = if (s.isNotEmpty() && (Lang.isFa || s.any(::isRtl))) wrap(s) else s

    private fun wrap(s: String) = "\u2068" + s + "\u2069"

    private fun isRtl(c: Char) = Character.getDirectionality(c).let {
        it == Character.DIRECTIONALITY_RIGHT_TO_LEFT || it == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
    }

    /**
     * "a · b · c", each piece isolated in Persian. Empty pieces are left out. Persian uses "،" instead:
     * a middle dot beside Persian digits reads as the digit zero ("۳۹ ·" looks like "۳۹۰").
     */
    fun join(vararg parts: String?): String =
        parts.filter { !it.isNullOrEmpty() }.joinToString(if (Lang.isFa) "، " else " · ") { iso(it!!) }

    fun format(template: String, fa: Boolean, vararg args: Any?): String {
        if (args.isEmpty()) return template.replace("%%", "%")
        val out = StringBuilder(template.length + 16)
        var i = 0
        var n = 0
        while (i < template.length) {
            val c = template[i]
            if (c == '%' && i + 1 < template.length) {
                when (template[i + 1]) {
                    's', 'd' -> {
                        val a = args.getOrNull(n++)
                        val text = a?.toString() ?: ""
                        out.append(
                            when {
                                text.isEmpty() -> text
                                fa && a is Number -> faDigits(text)
                                fa || text.any(::isRtl) -> wrap(text)
                                else -> text
                            }
                        )
                        i += 2
                        continue
                    }
                    '%' -> { out.append('%'); i += 2; continue }
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    /** A number for display: Persian digits in Persian. */
    fun num(n: Number): String = if (Lang.isFa) faDigits(n.toString()) else n.toString()

    private val portLabel = Regex("^Port (\\d+)$")

    /** Check labels are stored in English ("Port 22") because history matches on them. Shown translated. */
    fun label(label: String): String {
        if (!Lang.isFa) return label
        portLabel.find(label)?.let { return "پورت " + faDigits(it.groupValues[1]) }
        return Fa.strings[label] ?: label
    }

    private val rules: List<Pair<Regex, (MatchResult) -> String>> = listOf(
        Regex("^Cert expires in (\\d+) days$") to { m -> t("Cert expires in %d days", m.groupValues[1].toLong()) },
        Regex("^Slow: (\\d+) ms$") to { m -> t("Slow: %d ms", m.groupValues[1].toLong()) },
        Regex("^DNS error (\\d+)$") to { m -> t("DNS error %d", m.groupValues[1].toLong()) },
        Regex("^Unexpected: (.*)$") to { m -> t("Unexpected: %s", m.groupValues[1]) },
        Regex("^Status (\\d+), expected (\\d+)$") to { m -> t("Status %d, expected %d", m.groupValues[1].toLong(), m.groupValues[2].toLong()) },
        Regex("^Download failed \\((\\d+)\\)$") to { m -> t("Download failed (%d)", m.groupValues[1].toLong()) },
        Regex("^Reply · (\\d+)% loss$") to { m -> t("Reply · %d%% loss", m.groupValues[1].toLong()) },
    )

    /**
     * Results keep their detail in English (saved and recorded in history). Translated when shown;
     * server texts such as "200 OK" stay as they are.
     */
    fun detail(d: String): String {
        if (!Lang.isFa) return d
        Fa.strings[d]?.let { return it }
        for ((re, f) in rules) re.find(d)?.let { return f(it) }
        return d
    }
}

/**
 * Marks English text that is saved as data (check results, history) and translated only when shown
 * ([Tr.detail]). Returns the text unchanged; the translation test finds these like [t] texts.
 */
fun en(s: String) = s
