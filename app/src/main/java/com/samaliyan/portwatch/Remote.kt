package com.samaliyan.portwatch

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Sends alerts to a Telegram chat and/or a webhook, so people other than the phone's owner hear about them.
 * Uses the phone's normal network (also a VPN, unlike the checks), so it works where Telegram needs a VPN.
 */
object Remote {
    enum class Kind(val id: String) { Down("down"), StillDown("still_down"), Up("up"), Warning("warning") }

    fun down(ctx: Context, s: Server, downs: List<CheckResult>, downFor: Long?) =
        send(ctx, if (downFor == null) Kind.Down else Kind.StillDown, s, downs, downFor)

    fun up(ctx: Context, s: Server, ups: List<CheckResult>) = send(ctx, Kind.Up, s, ups, null)

    fun warning(ctx: Context, s: Server, r: CheckResult) = send(ctx, Kind.Warning, s, listOf(r), null)

    private fun send(ctx: Context, kind: Kind, s: Server, checks: List<CheckResult>, downFor: Long?) {
        val r = Live.remote.value
        if (!r.telegramOn && !r.webhookOn) return
        val text = text(kind, s, checks, downFor)
        val json = payload(kind, s, checks, downFor, System.currentTimeMillis(), text)
        AppScope.launch(Dispatchers.IO) {
            // One retry: a phone that just woke up may need a moment for the network.
            if (r.telegramOn) retry { telegram(r, text) }
            if (r.webhookOn) retry { webhook(r.webhookUrl, json) }
        }
    }

    private suspend fun retry(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            delay(5_000)
            try {
                block()
            } catch (_: Exception) {
                // Given up: the alert is still on the phone.
            }
        }
    }

    /** Sends a test message. Returns null when it worked, else what went wrong (for the user). */
    suspend fun test(r: RemoteSettings): String? = withContext(Dispatchers.IO) {
        val s = Server(id = "test", name = "PortWatch", host = "example.com", ports = emptyList(), ping = true)
        val check = CheckResult(s.id, s.name, Probe(Proto.PING), true, 12, en("Reply"))
        val text = t("PortWatch test message: alerts will arrive here.")
        try {
            if (r.telegramOn) telegram(r, text)
            if (r.webhookOn) webhook(r.webhookUrl, payload(Kind.Up, s, listOf(check), null, System.currentTimeMillis(), text).put("test", true))
            null
        } catch (e: RemoteError) {
            e.message
        } catch (e: Exception) {
            t("Could not connect: %s", Tr.detail(Checker.describe(e)))
        }
    }

    class RemoteError(message: String) : Exception(message)

    private fun telegram(r: RemoteSettings, text: String) {
        val url = URL("https://api.telegram.org/bot${r.telegramToken}/sendMessage")
        val body = "chat_id=" + URLEncoder.encode(r.telegramChat, "UTF-8") +
            "&disable_web_page_preview=true&text=" + URLEncoder.encode(text, "UTF-8")
        val code = post(url, "application/x-www-form-urlencoded", body)
        when {
            code in 200..299 -> {}
            code == 401 || code == 404 -> throw RemoteError(t("Telegram did not accept the bot token."))
            code == 400 || code == 403 -> throw RemoteError(t("Telegram did not accept the chat. Send /start to the bot, or add it to the group."))
            else -> throw RemoteError(t("Telegram answered with status %s.", code.toString()))
        }
    }

    private fun webhook(address: String, json: JSONObject) {
        val code = post(URL(address), "application/json; charset=utf-8", json.toString())
        if (code !in 200..299) throw RemoteError(t("The webhook answered with status %s.", code.toString()))
    }

    private fun post(url: URL, type: String, body: String): Int {
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.doOutput = true
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Content-Type", type)
            conn.setRequestProperty("User-Agent", "PortWatch")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            return conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    /** The alert as a short message, in the app language. Pure, unit tested. */
    fun text(kind: Kind, s: Server, checks: List<CheckResult>, downFor: Long?): String = buildString {
        append(
            when (kind) {
                Kind.Down -> "🔴 " + t("%s is down", s.name)
                Kind.StillDown -> "🔴 " + t("%s is still down (%s)", s.name, Format.duration(downFor ?: 0))
                Kind.Up -> "🟢 " + t("%s is back", s.name)
                Kind.Warning -> "🟠 " + s.name
            }
        )
        append("\n").append(s.host)
        for (c in checks) append("\n• ").append(Tr.iso(Tr.label(c.target.label))).append(": ").append(Tr.detail(c.detail))
    }

    /** The alert for a webhook. Field names and values are English, for scripts. Pure, unit tested. */
    fun payload(kind: Kind, s: Server, checks: List<CheckResult>, downFor: Long?, time: Long, text: String): JSONObject =
        JSONObject().apply {
            put("app", "PortWatch")
            put("event", kind.id)
            put("time", time)
            put("server", JSONObject().put("id", s.id).put("name", s.name).put("host", s.host))
            put("checks", JSONArray().apply {
                checks.forEach { c ->
                    put(JSONObject().apply {
                        put("check", c.target.label)
                        put("ok", c.ok)
                        put("detail", c.detail)
                        c.ms?.let { put("ms", it) }
                    })
                }
            })
            downFor?.let { put("down_for_ms", it) }
            put("text", text)
        }
}
