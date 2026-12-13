package com.samaliyan.portwatch

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Kind of check. [defaultPort] is filled in for the user when they pick the protocol. */
enum class Proto(val id: String, val title: String, val defaultPort: Int?) {
    PING("ping", "Ping", null),
    TCP("tcp", "TCP", null),
    UDP("udp", "UDP", null),
    HTTP("http", "HTTP", 80),
    HTTPS("https", "HTTPS", 443),
    TLS("tls", "TLS", 443),
    DNS("dns", "DNS", 53),
    SSH("ssh", "SSH", 22),
    FTP("ftp", "FTP", 21),
    SMTP("smtp", "SMTP", 25),
    POP3("pop3", "POP3", 110),
    IMAP("imap", "IMAP", 143);

    /** Protocols the user adds as "checks" (ping and plain TCP have their own fields). */
    val extra get() = this != PING && this != TCP
    val hasPath get() = this == HTTP || this == HTTPS
    val hasName get() = this == DNS
    val hasCert get() = this == HTTPS || this == TLS
    val isBanner get() = this == SSH || this == FTP || this == SMTP || this == POP3 || this == IMAP

    companion object {
        fun of(id: String) = entries.firstOrNull { it.id == id }
        val extras get() = entries.filter { it.extra }
    }
}

/**
 * One thing to check on a server.
 * [arg]: URL path for HTTP/HTTPS, name to look up for DNS; empty otherwise.
 * [insecure]: HTTPS/TLS accept any certificate (self-signed). Expiry is still reported.
 * [expectReply]: UDP counts silence as down.
 * HTTP/HTTPS only: [keyword] must appear in the page, [expectStatus] is the only status that counts
 * as up, [header] is sent with the request ("Name: value" lines), [slowMs] gives a warning when slower.
 */
data class Probe(
    val proto: Proto,
    val port: Int? = null,
    val arg: String = "",
    val insecure: Boolean = false,
    val expectReply: Boolean = false,
    val keyword: String = "",
    val expectStatus: Int? = null,
    val header: String = "",
    val slowMs: Int? = null,
) {
    val isPing get() = proto == Proto.PING

    val label: String
        get() = when (proto) {
            Proto.PING -> "Ping"
            Proto.TCP -> "Port $port"
            else -> buildString {
                append(proto.title)
                if (port != proto.defaultPort) append(" ").append(port)
                if (arg.isNotEmpty() && !(proto.hasPath && arg == "/")) append(" ").append(arg)
            }
        }

    /** Stable id, used as the key for saved state. Ping and TCP keep their 1.0 form. */
    val code: String
        get() = when (proto) {
            Proto.PING -> "ping"
            Proto.TCP -> "tcp:$port"
            else -> buildString {
                append(proto.id).append(':').append(port)
                if (arg.isNotEmpty()) append(':').append(arg)
                if (insecure) append("+k")
                if (expectReply) append("+r")
                expectStatus?.let { append("+c").append(it) }
                slowMs?.let { append("+s").append(it) }
                if (keyword.isNotEmpty()) append("+w").append(Integer.toHexString(keyword.hashCode()))
                if (header.isNotEmpty()) append("+h").append(Integer.toHexString(header.hashCode()))
            }
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("proto", proto.id)
        port?.let { put("port", it) }
        if (arg.isNotEmpty()) put("arg", arg)
        if (insecure) put("insecure", true)
        if (expectReply) put("expectReply", true)
        if (keyword.isNotEmpty()) put("keyword", keyword)
        expectStatus?.let { put("status", it) }
        if (header.isNotEmpty()) put("header", header)
        slowMs?.let { put("slowMs", it) }
    }

    companion object {
        fun fromJson(o: JSONObject): Probe? {
            val proto = Proto.of(o.optString("proto")) ?: return null
            val port = if (o.has("port")) o.optInt("port", -1) else proto.defaultPort
            if (proto != Proto.PING && (port == null || port !in 1..65535)) return null
            return Probe(
                proto, if (proto == Proto.PING) null else port, o.optString("arg", ""),
                insecure = o.optBoolean("insecure", false),
                expectReply = o.optBoolean("expectReply", false),
                keyword = if (proto.hasPath) o.optString("keyword", "") else "",
                expectStatus = if (proto.hasPath) o.optInt("status", 0).takeIf { it in 100..599 } else null,
                header = if (proto.hasPath) o.optString("header", "") else "",
                slowMs = if (proto.hasPath) o.optInt("slowMs", 0).takeIf { it > 0 } else null,
            )
        }
    }
}

data class Server(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    /** Plain TCP ports. */
    val ports: List<Int>,
    val ping: Boolean,
    /** Protocol checks: HTTP, HTTPS, DNS, UDP, SSH and the rest. */
    val checks: List<Probe> = emptyList(),
    /** Optional group, for filtering the list. */
    val group: String = "",
    /** No alerts until this time (checks still run and are recorded). [MUTED_FOREVER] = until turned back on. */
    val mutedUntil: Long = 0,
) {
    fun isMuted(now: Long) = mutedUntil > now

    fun targets(): List<Probe> =
        (if (ping) listOf(Probe(Proto.PING)) else emptyList()) +
            ports.map { Probe(Proto.TCP, it) } +
            checks

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("host", host)
        put("ports", JSONArray(ports))
        put("ping", ping)
        put("checks", JSONArray().apply { checks.forEach { put(it.toJson()) } })
        if (group.isNotEmpty()) put("group", group)
        if (mutedUntil > 0) put("mutedUntil", mutedUntil)
    }

    companion object {
        /** Null if the entry is unusable. Bad ports/checks inside a good entry are dropped. */
        fun fromJson(o: JSONObject): Server? {
            val id = o.optString("id").ifEmpty { return null }
            val host = o.optString("host").trim().ifEmpty { return null }
            val p = o.optJSONArray("ports") ?: JSONArray()
            val c = o.optJSONArray("checks") ?: JSONArray()
            return Server(
                id = id,
                name = o.optString("name").trim().ifEmpty { host },
                host = host,
                ports = (0 until p.length()).map { p.optInt(it, -1) }.filter { it in 1..65535 }.distinct(),
                ping = o.optBoolean("ping", true),
                checks = (0 until c.length()).mapNotNull { i -> c.optJSONObject(i)?.let { Probe.fromJson(it) } }
                    .distinctBy { it.code },
                group = o.optString("group").trim(),
                mutedUntil = o.optLong("mutedUntil", 0L).coerceAtLeast(0L),
            )
        }

        const val MUTED_FOREVER = Long.MAX_VALUE
    }
}

data class CheckResult(
    val serverId: String,
    val serverName: String,
    val target: Probe,
    val ok: Boolean,
    val ms: Long?,
    val detail: String,
    val time: Long = System.currentTimeMillis(),
    /** Not checked this round (VPN, offline). Never counts as up or down. */
    val skipped: Boolean = false,
    /** Up, but needs attention soon (certificate about to expire). */
    val warn: Boolean = false,
    /** Ping only: lost packets in percent, and jitter (mean deviation of the round trip). */
    val loss: Int? = null,
    val jitter: Long? = null,
) {
    val key get() = key(serverId, target)

    fun toJson(): JSONObject = JSONObject().apply {
        put("serverId", serverId)
        put("serverName", serverName)
        put("target", target.toJson())
        put("ok", ok)
        ms?.let { put("ms", it) }
        put("detail", detail)
        put("time", time)
        if (skipped) put("skipped", true)
        if (warn) put("warn", true)
        loss?.let { put("loss", it) }
        jitter?.let { put("jitter", it) }
    }

    companion object {
        fun key(serverId: String, target: Probe) = "$serverId|${target.code}"

        fun fromJson(o: JSONObject): CheckResult? {
            val t = o.optJSONObject("target")?.let { Probe.fromJson(it) } ?: return null
            return CheckResult(
                serverId = o.optString("serverId").ifEmpty { return null },
                serverName = o.optString("serverName"),
                target = t,
                ok = o.optBoolean("ok"),
                ms = if (o.has("ms")) o.optLong("ms") else null,
                detail = o.optString("detail"),
                time = o.optLong("time"),
                skipped = o.optBoolean("skipped", false),
                warn = o.optBoolean("warn", false),
                loss = if (o.has("loss")) o.optInt("loss") else null,
                jitter = if (o.has("jitter")) o.optLong("jitter") else null,
            )
        }
    }
}

/** Result of reading the saved server list. [lost] counts entries that could not be read. */
data class ServerList(val servers: List<Server>, val lost: Int, val broken: Boolean)

object ServerJson {
    fun encode(list: List<Server>): String = JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()

    /** Reads each entry on its own, so one bad entry never loses the others. */
    fun decode(raw: String?): ServerList {
        if (raw.isNullOrBlank()) return ServerList(emptyList(), 0, false)
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return ServerList(emptyList(), 0, true)
        }
        var lost = 0
        val out = ArrayList<Server>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i)?.let { Server.fromJson(it) }
            if (s == null || out.any { it.id == s.id }) lost++ else out += s
        }
        return ServerList(out, lost, false)
    }
}

/** How checks can reach the network right now. */
enum class NetState {
    /** No VPN: normal checks. */
    Normal,
    /** VPN is on, but checks go directly over Wi-Fi/mobile data, around the VPN. */
    Direct,
    /** VPN is on and does not let PortWatch go around it: checks are paused. */
    Blocked,
    /** The phone has no network at all: checks are paused, nothing is reported down. */
    Offline,
    /** Connected, but the internet test hosts do not answer either: failures are not blamed on the servers. */
    NoInternet,
}

data class Settings(
    val intervalSec: Int,
    val timeoutMs: Int,
    val notifyRecovery: Boolean,
    /** Alert only after this many failed rounds in a row. */
    val failuresToAlert: Int = 1,
    /** Alert again every this many minutes while a server stays down; 0 = never. */
    val repeatMin: Int = 0,
    /** Alerts arrive silently between [quietFrom] and [quietTo] (minutes after midnight). */
    val quiet: Boolean = false,
    val quietFrom: Int = 23 * 60,
    val quietTo: Int = 7 * 60,
    /** Before reporting a failure, check that the internet itself works ([internetHosts]). */
    val internetCheck: Boolean = true,
    val internetHosts: String = DEFAULT_INTERNET_HOSTS,
) {
    companion object {
        const val DEFAULT_INTERNET_HOSTS = "1.1.1.1:443, 8.8.8.8:443, 9.9.9.9:443"
    }
}

/** Where alerts are also sent. Kept apart from [Settings]: it holds a secret token and is never exported. */
data class RemoteSettings(
    val telegramToken: String = "",
    val telegramChat: String = "",
    val webhookUrl: String = "",
) {
    val telegramOn get() = telegramToken.isNotBlank() && telegramChat.isNotBlank()
    val webhookOn get() = webhookUrl.isNotBlank()
}

/** Live state shared between the UI and the background service. */
object Live {
    val servers = MutableStateFlow<List<Server>>(emptyList())
    val settings = MutableStateFlow(Settings(60, 3000, true))
    val net = MutableStateFlow(NetState.Normal)
    val results = MutableStateFlow<Map<String, CheckResult>>(emptyMap())
    /** Servers being checked right now. */
    val checking = MutableStateFlow<Set<String>>(emptySet())
    val monitoring = MutableStateFlow(false)
    /** Time of the last full round (all servers). */
    val lastRun = MutableStateFlow(0L)
    /** Saved data was damaged when loading; the raw copy was kept. Shown once in the UI. */
    val loadProblem = MutableStateFlow<String?>(null)
    /** Server to open, from a notification tap. */
    val openServer = MutableStateFlow<String?>(null)
    val update = MutableStateFlow<UpdateInfo?>(null)
    /** Bumped when history rows are added or cleared. */
    val historyVersion = MutableStateFlow(0)
    val remote = MutableStateFlow(RemoteSettings())
    /** A short message to show once at the bottom of the screen (from a link, a widget...). */
    val notice = MutableStateFlow<String?>(null)
    /** Servers from a scanned QR code or link, waiting for the user to confirm the import. */
    val pendingImport = MutableStateFlow<List<Server>?>(null)
}

/** Settings and server list, stored in SharedPreferences. */
object Store {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("portwatch", Context.MODE_PRIVATE)
    private fun states(ctx: Context) = ctx.getSharedPreferences("portwatch_state", Context.MODE_PRIVATE)
    /** The bot token and webhook address. Left out of Android backups (res/xml/backup_rules.xml). */
    private fun secret(ctx: Context) = ctx.getSharedPreferences("portwatch_secret", Context.MODE_PRIVATE)

    const val MIN_INTERVAL = 10
    const val MAX_INTERVAL = 24 * 3600
    val TIMEOUT_RANGE = 500..30000

    /** Loads everything into [Live]. Called once when the process starts. */
    @Synchronized
    fun init(ctx: Context) {
        val p = prefs(ctx)
        Lang.setting = Language.of(p.getString("lang", null))
        val raw = p.getString("servers", null)
        val list = ServerJson.decode(raw)
        if (list.broken || list.lost > 0) {
            // Keep the original text so nothing is lost for good, even after the next save.
            p.edit().putString("servers_backup_${System.currentTimeMillis()}", raw).apply()
            Live.loadProblem.value =
                if (list.broken) t("The saved server list was damaged and could not be read. A copy was kept.")
                else t("%d saved server(s) could not be read and were skipped. A copy was kept.", list.lost)
            if (!list.broken) p.edit().putString("servers", ServerJson.encode(list.servers)).apply()
        }
        Live.servers.value = list.servers
        Live.settings.value = Settings(
            intervalSec = p.getInt("interval", 60).coerceIn(MIN_INTERVAL, MAX_INTERVAL),
            timeoutMs = p.getInt("timeout", 3000).coerceIn(TIMEOUT_RANGE),
            notifyRecovery = p.getBoolean("notifyRecovery", true),
            failuresToAlert = p.getInt("failuresToAlert", 1).coerceIn(1, 10),
            repeatMin = p.getInt("repeatMin", 0).coerceIn(0, 24 * 60),
            quiet = p.getBoolean("quiet", false),
            quietFrom = p.getInt("quietFrom", 23 * 60).coerceIn(0, 24 * 60 - 1),
            quietTo = p.getInt("quietTo", 7 * 60).coerceIn(0, 24 * 60 - 1),
            internetCheck = p.getBoolean("internetCheck", true),
            internetHosts = p.getString("internetHosts", null) ?: Settings.DEFAULT_INTERNET_HOSTS,
        )
        val sp = secret(ctx)
        Live.remote.value = RemoteSettings(
            telegramToken = sp.getString("tgToken", "") ?: "",
            telegramChat = sp.getString("tgChat", "") ?: "",
            webhookUrl = sp.getString("webhook", "") ?: "",
        )
        Live.monitoring.value = p.getBoolean("monitoring", false)
        Live.results.value = loadResults(ctx, list.servers)
        Live.lastRun.value = p.getLong("lastRun", 0L)
    }

    fun servers(): List<Server> = Live.servers.value

    @Synchronized
    fun saveServers(ctx: Context, list: List<Server>) {
        prefs(ctx).edit().putString("servers", ServerJson.encode(list)).apply()
        Live.servers.value = list
        Widgets.update(ctx)
    }

    /**
     * Adds servers from a file, QR code or link. Skips servers already here (same host and checks);
     * gives a new id to one whose id is taken. Returns how many were added.
     */
    @Synchronized
    fun merge(ctx: Context, incoming: List<Server>): Int {
        val current = servers()
        val same = { a: Server, b: Server -> a.host == b.host && a.targets().map { it.code } == b.targets().map { it.code } }
        val added = ArrayList<Server>()
        for (n in incoming) {
            if ((current + added).any { same(it, n) }) continue
            val fresh = n.copy(mutedUntil = 0)
            added += if ((current + added).any { it.id == fresh.id }) fresh.copy(id = UUID.randomUUID().toString()) else fresh
        }
        if (added.isNotEmpty()) saveServers(ctx, current + added)
        return added.size
    }

    fun settings(): Settings = Live.settings.value

    @Synchronized
    fun saveSettings(ctx: Context, s: Settings) {
        val v = s.copy(
            intervalSec = s.intervalSec.coerceIn(MIN_INTERVAL, MAX_INTERVAL),
            timeoutMs = s.timeoutMs.coerceIn(TIMEOUT_RANGE),
            failuresToAlert = s.failuresToAlert.coerceIn(1, 10),
            repeatMin = s.repeatMin.coerceIn(0, 24 * 60),
            quietFrom = s.quietFrom.coerceIn(0, 24 * 60 - 1),
            quietTo = s.quietTo.coerceIn(0, 24 * 60 - 1),
        )
        prefs(ctx).edit()
            .putInt("interval", v.intervalSec)
            .putInt("timeout", v.timeoutMs)
            .putBoolean("notifyRecovery", v.notifyRecovery)
            .putInt("failuresToAlert", v.failuresToAlert)
            .putInt("repeatMin", v.repeatMin)
            .putBoolean("quiet", v.quiet)
            .putInt("quietFrom", v.quietFrom)
            .putInt("quietTo", v.quietTo)
            .putBoolean("internetCheck", v.internetCheck)
            .putString("internetHosts", v.internetHosts)
            .apply()
        Live.settings.value = v
    }

    @Synchronized
    fun saveRemote(ctx: Context, r: RemoteSettings) {
        val v = r.copy(telegramToken = r.telegramToken.trim(), telegramChat = r.telegramChat.trim(), webhookUrl = r.webhookUrl.trim())
        secret(ctx).edit()
            .putString("tgToken", v.telegramToken)
            .putString("tgChat", v.telegramChat)
            .putString("webhook", v.webhookUrl)
            .apply()
        Live.remote.value = v
    }

    fun setLanguage(ctx: Context, l: Language) {
        prefs(ctx).edit().putString("lang", l.code).apply()
        Lang.setting = l
        // Channel names and the widget are drawn outside the app's screens.
        Notifier.ensureChannels(ctx)
        Widgets.update(ctx)
        Notifier.refreshMonitor(ctx)
    }

    fun pausedNotified(ctx: Context) = prefs(ctx).getBoolean("pausedNotified", false)
    fun setPausedNotified(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("pausedNotified", v).apply()

    fun monitoring(ctx: Context) = prefs(ctx).getBoolean("monitoring", false)
    fun setMonitoring(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean("monitoring", v).apply()
        Live.monitoring.value = v
        MonitorTile.requestUpdate(ctx.applicationContext)
    }

    fun setLastRun(ctx: Context, t: Long) {
        prefs(ctx).edit().putLong("lastRun", t).apply()
        Live.lastRun.value = t
    }

    fun batteryAsked(ctx: Context) = prefs(ctx).getBoolean("batteryAsked", false)
    fun setBatteryAsked(ctx: Context) = prefs(ctx).edit().putBoolean("batteryAsked", true).apply()

    fun lastUpdateCheck(ctx: Context) = prefs(ctx).getLong("lastUpdateCheck", 0L)
    fun setLastUpdateCheck(ctx: Context, t: Long) = prefs(ctx).edit().putLong("lastUpdateCheck", t).apply()
    fun skippedVersion(ctx: Context): String? = prefs(ctx).getString("skippedVersion", null)
    fun setSkippedVersion(ctx: Context, v: String?) = prefs(ctx).edit().putString("skippedVersion", v).apply()

    /** Last known state of a check: true = up, false = down, null = never checked. */
    fun lastState(ctx: Context, key: String): Boolean? =
        if (states(ctx).contains(key)) states(ctx).getBoolean(key, false) else null

    fun setLastState(ctx: Context, key: String, ok: Boolean) =
        states(ctx).edit().putBoolean(key, ok).apply()

    fun lastWarn(ctx: Context, key: String) = states(ctx).getBoolean("$key#warn", false)
    fun setLastWarn(ctx: Context, key: String, v: Boolean) = states(ctx).edit().putBoolean("$key#warn", v).apply()

    /** Failed rounds in a row for a check, and when the first of them happened. */
    fun failures(ctx: Context, key: String) = states(ctx).getInt("$key#fails", 0)
    fun failingSince(ctx: Context, key: String) = states(ctx).getLong("$key#since", 0L)
    /** When the last failure was counted toward [failures]. */
    fun lastFailure(ctx: Context, key: String) = states(ctx).getLong("$key#at", 0L)
    fun setFailures(ctx: Context, key: String, n: Int, since: Long, at: Long = 0L) =
        states(ctx).edit().putInt("$key#fails", n).putLong("$key#since", since).putLong("$key#at", at).apply()

    /** Last time an alert (first or repeated) was sent for a server. */
    fun lastAlert(ctx: Context, serverId: String) = states(ctx).getLong("alert|$serverId", 0L)
    fun setLastAlert(ctx: Context, serverId: String, t: Long) = states(ctx).edit().putLong("alert|$serverId", t).apply()

    /** Forgets saved state for the given keys (all keys of the server when [keys] is null). */
    fun forget(ctx: Context, serverId: String, keys: Set<String>? = null) {
        val s = states(ctx)
        val e = s.edit()
        s.all.keys.filter {
            val base = it.removeSuffix("#warn").removeSuffix("#fails").removeSuffix("#since").removeSuffix("#at")
            (base.startsWith("$serverId|") && (keys == null || base in keys)) || (keys == null && it == "alert|$serverId")
        }.forEach { e.remove(it) }
        e.apply()
    }

    @Synchronized
    fun saveResults(ctx: Context, results: Map<String, CheckResult>) {
        val arr = JSONArray()
        results.values.forEach { arr.put(it.toJson()) }
        prefs(ctx).edit().putString("results", arr.toString()).apply()
    }

    private fun loadResults(ctx: Context, servers: List<Server>): Map<String, CheckResult> {
        val raw = prefs(ctx).getString("results", null) ?: return emptyMap()
        val valid = servers.flatMap { s -> s.targets().map { CheckResult.key(s.id, it) } }.toSet()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { CheckResult.fromJson(it) } }
                .filter { it.key in valid }
                .associateBy { it.key }
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
