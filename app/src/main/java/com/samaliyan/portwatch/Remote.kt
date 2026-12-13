package com.samaliyan.portwatch

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    fun down(ctx: Context, s: Server, downs: List<CheckResult>, downFor: Long?, silent: Boolean = false) =
        send(if (downFor == null) Kind.Down else Kind.StillDown, s, downs, downFor, silent)

    fun up(ctx: Context, s: Server, ups: List<CheckResult>, silent: Boolean = false) = send(Kind.Up, s, ups, null, silent)

    fun warning(ctx: Context, s: Server, r: CheckResult, silent: Boolean = false) = send(Kind.Warning, s, listOf(r), null, silent)

    /** Alerts go out one at a time, in order: "back" never arrives before "down", and a burst stays under rate limits. */
    private val queue = Mutex()

    private fun send(kind: Kind, s: Server, checks: List<CheckResult>, downFor: Long?, silent: Boolean) {
        val r = Live.remote.value
        if (!r.telegramOn && !r.webhookOn) return
        val text = text(kind, s, checks, downFor)
        val json = payload(kind, s, checks, downFor, System.currentTimeMillis(), text)
        AppScope.launch(Dispatchers.IO) {
            queue.withLock {
                if (r.telegramOn) retry { telegram(r, text, silent) }
                if (r.webhookOn) retry { webhook(r.webhookUrl, json) }
            }
        }
    }

    /** Waits before a retry: the time Telegram asks for (429), else 5 s for a phone whose network is waking up. */
    class RetryLater(val seconds: Int) : Exception()

    private suspend fun retry(block: () -> Unit) {
        for (attempt in 1..3) {
            try {
                block()
                return
            } catch (e: RetryLater) {
                if (attempt == 3) return
                delay(e.seconds.coerceIn(1, 60) * 1000L)
            } catch (_: RemoteError) {
                return // Wrong token, chat or address: trying again cannot help.
            } catch (_: Exception) {
                if (attempt == 3) return // Given up: the alert is still on the phone.
                delay(5_000)
            }
        }
    }

    /** Sends a test message. Returns null when it worked, else what went wrong (for the user). */
    suspend fun test(r: RemoteSettings): String? = withContext(Dispatchers.IO) {
        val s = Server(id = "test", name = "PortWatch", host = "example.com", ports = emptyList(), ping = true)
        val check = CheckResult(s.id, s.name, Probe(Proto.PING), true, 12, en("Reply"))
        val text = t("PortWatch test message: alerts will arrive here.")
        try {
            if (r.telegramOn) telegram(r, text, false)
            if (r.webhookOn) webhook(r.webhookUrl, payload(Kind.Up, s, listOf(check), null, System.currentTimeMillis(), text).put("test", true))
            null
        } catch (e: RemoteError) {
            e.message
        } catch (e: Exception) {
            t("Could not connect: %s", Tr.detail(Checker.describe(e)))
        }
    }

    class RemoteError(message: String) : Exception(message)

    private fun telegram(r: RemoteSettings, text: String, silent: Boolean) {
        val url = URL("https://api.telegram.org/bot${r.telegramToken}/sendMessage")
        // Telegram takes at most 4096 characters.
        val body = "chat_id=" + URLEncoder.encode(r.telegramChat, "UTF-8") +
            "&disable_web_page_preview=true&disable_notification=$silent&text=" + URLEncoder.encode(text.take(4000), "UTF-8")
        val code = post(url, "application/x-www-form-urlencoded", body) { conn ->
            conn.getHeaderField("Retry-After")?.trim()?.toIntOrNull()
        }
        when {
            code.first in 200..299 -> {}
            code.first == 429 -> throw RetryLater(code.second ?: 5)
            code.first == 401 || code.first == 404 -> throw RemoteError(t("Telegram did not accept the bot token."))
            code.first == 400 || code.first == 403 -> throw RemoteError(t("Telegram did not accept the chat. Send /start to the bot, or add it to the group."))
            code.first >= 500 -> throw java.io.IOException("Telegram ${code.first}")
            else -> throw RemoteError(t("Telegram answered with status %s.", code.first.toString()))
        }
    }

    private fun webhook(address: String, json: JSONObject) {
        val code = post(URL(address), "application/json; charset=utf-8", json.toString()) { null }.first
        when {
            code in 200..299 -> {}
            code == 429 || code >= 500 -> throw java.io.IOException("Webhook $code")
            else -> throw RemoteError(t("The webhook answered with status %s.", code.toString()))
        }
    }

    private fun post(url: URL, type: String, body: String, extra: (HttpURLConnection) -> Int?): Pair<Int, Int?> {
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
            val code = conn.responseCode
            return code to extra(conn)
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
