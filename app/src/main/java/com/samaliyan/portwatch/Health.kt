package com.samaliyan.portwatch

/** Status of one check or one server, as shown to the user. Pure, unit tested. */
enum class Health {
    Down, Warn, Paused, Unknown, Up;

    val label: String
        get() = when (this) {
            Down -> t("Down")
            Warn -> t("Warning")
            Paused -> t("Paused")
            Unknown -> t("Not checked")
            Up -> t("Up")
        }

    companion object {
        fun of(r: CheckResult?): Health = when {
            r == null -> Unknown
            r.skipped -> Paused
            !r.ok -> Down
            r.warn -> Warn
            else -> Up
        }

        fun of(s: Server, results: Map<String, CheckResult>): Health {
            val all = s.targets().map { of(results[CheckResult.key(s.id, it)]) }
            // A check skipped on purpose (ping while a VPN is on) does not hide the others.
            val hs = all.filter { it != Paused }
            return when {
                all.isEmpty() -> Unknown
                hs.isEmpty() -> Paused
                Down in hs -> Down
                Warn in hs -> Warn
                hs.all { it == Up } -> Up
                else -> Unknown
            }
        }
    }
}

/** Counts for the overview at the top of the server list. */
data class Overview(val total: Int, val up: Int, val warn: Int, val down: Int, val paused: Int, val unknown: Int) {
    companion object {
        fun of(servers: List<Server>, results: Map<String, CheckResult>): Overview {
            val hs = servers.map { Health.of(it, results) }
            return Overview(
                total = servers.size,
                up = hs.count { it == Health.Up },
                warn = hs.count { it == Health.Warn },
                down = hs.count { it == Health.Down },
                paused = hs.count { it == Health.Paused },
                unknown = hs.count { it == Health.Unknown },
            )
        }
    }
}

/** Problems first (down, then warnings); otherwise the user's own order. */
fun sortForDisplay(servers: List<Server>, results: Map<String, CheckResult>): List<Server> =
    servers.withIndex().sortedWith(compareBy({
        when (Health.of(it.value, results)) {
            Health.Down -> 0
            Health.Warn -> 1
            else -> 2
        }
    }, { it.index })).map { it.value }
