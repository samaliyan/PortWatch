package com.samaliyan.portwatch

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TranslationTest {
    @After fun reset() {
        Lang.setting = Language.System
    }

    /** Every t("…") and en("…") text in the app must have a Persian entry, and no key may be built with "$". */
    @Test fun everyTextIsTranslated() {
        val src = File("src/main/java")
        assertTrue("run from the app module", src.isDirectory)
        val pat = Regex("\\b(t|en)\\(\"((?:[^\"\\\\]|\\\\.)*)\"")
        val missing = ArrayList<String>()
        val interpolated = ArrayList<String>()
        var found = 0
        src.walk().filter { it.extension == "kt" && it.name != "StringsFa.kt" }.forEach { f ->
            pat.findAll(f.readText()).forEach { m ->
                found++
                // The source literal, unescaped the way Kotlin does it.
                val key = m.groupValues[2].replace("\\\"", "\"").replace("\\n", "\n").replace("\\\\", "\\")
                if ('$' in key) interpolated += "${f.name}: $key"
                else if (key !in Fa.strings) missing += "${f.name}: $key"
            }
        }
        assertTrue("found only $found texts", found > 300)
        assertTrue("built with \$, cannot be translated:\n" + interpolated.joinToString("\n"), interpolated.isEmpty())
        assertTrue("missing Persian text:\n" + missing.joinToString("\n"), missing.isEmpty())
    }

    /** A middle dot beside Persian digits reads as zero ("۳۹ ·" looks like "۳۹۰"). */
    @Test fun noMiddleDotInPersian() {
        for ((k, v) in Fa.strings) assertTrue("'$k' uses a middle dot", '·' !in v)
        Lang.setting = Language.Persian
        try {
            assertEquals("\u2068a\u2069، \u2068b\u2069", Tr.join("a", null, "b"))
        } finally {
            Lang.setting = Language.System
        }
    }

    @Test fun placeholdersMatch() {
        val ph = Regex("%[sd%]")
        for ((k, v) in Fa.strings) {
            assertEquals("placeholders of '$k'", ph.findAll(k).map { it.value }.sorted().toList(), ph.findAll(v).map { it.value }.sorted().toList())
        }
    }

    @Test fun format() {
        assertEquals("3 of 5 down", Tr.format("%d of %d down", false, 3, 5))
        assertEquals("50% loss", Tr.format("%d%% loss", false, 50))
        assertEquals("۳ از ۵", Tr.format("%d از %d", true, 3, 5))
        // Only numbers get Persian digits; names and hosts stay as written.
        // Names are isolated so a Latin name does not reorder a Persian sentence.
        assertEquals("\u2068web1\u2069 ۱۲", Tr.format("%s %d", true, "web1", 12))
        assertEquals("web1 is down", Tr.format("%s is down", false, "web1"))
        assertEquals("\u2068وب\u2069 is down", Tr.format("%s is down", false, "وب"))
    }

    @Test fun persian() {
        Lang.setting = Language.Persian
        assertEquals("تاریخچه", t("History"))
        assertEquals("پورت ۲۲", Tr.label("Port 22"))
        assertEquals("پینگ", Tr.label("Ping"))
        assertEquals("HTTPS /x", Tr.label("HTTPS /x"))
        assertEquals("مهلت تمام شد", Tr.detail("Timeout"))
        assertEquals("کند: ۲۵۰۰ میلی‌ثانیه", Tr.detail("Slow: 2500 ms"))
        assertEquals("پاسخ داد، ۲۵% گم‌شده", Tr.detail("Reply · 25% loss"))
        assertEquals("200 OK", Tr.detail("200 OK"))
        assertEquals("۹۹٫۵٪", Format.percent(199, 200))
        Lang.setting = Language.English
        assertEquals("History", t("History"))
        assertEquals("Port 22", Tr.label("Port 22"))
        assertEquals("Slow: 2500 ms", Tr.detail("Slow: 2500 ms"))
    }

    @Test fun jalali() {
        assertEquals(Jalali.Date(1405, 9, 22), Jalali.of(2026, 12, 13))
        assertEquals(Jalali.Date(1404, 1, 1), Jalali.of(2025, 3, 21))
        assertEquals(Jalali.Date(1403, 12, 30), Jalali.of(2025, 3, 20)) // leap year
        assertEquals(Jalali.Date(1402, 10, 11), Jalali.of(2024, 1, 1))
    }

    @Test fun percent() {
        assertEquals("100%", Format.percent(10, 10))
        assertEquals("0%", Format.percent(0, 10))
        assertEquals("90%", Format.percent(9, 10))
        // One failure in many must not round to 100%.
        assertEquals("99.99%", Format.percent(9999, 10000))
        assertFalse(Format.percent(99999, 100000).startsWith("100"))
        assertEquals("–", Format.percent(0, 0))
    }
}

class PingOutputTest {
    @Test fun iputils() {
        val out = """
            PING 1.1.1.1 (1.1.1.1) 56(84) bytes of data.
            64 bytes from 1.1.1.1: icmp_seq=1 ttl=57 time=12.3 ms
            --- 1.1.1.1 ping statistics ---
            4 packets transmitted, 3 received, 25% packet loss, time 603ms
            rtt min/avg/max/mdev = 11.802/12.512/13.441/0.672 ms
        """.trimIndent()
        val s = PingOutput.parse(out)!!
        assertEquals(4, s.transmitted)
        assertEquals(3, s.received)
        assertEquals(25, s.lossPercent)
        assertEquals(13L, s.avgMs)
        assertEquals(1L, s.jitterMs)
    }

    @Test fun busyboxAndLoss() {
        val s = PingOutput.parse("4 packets transmitted, 4 packets received, 0% packet loss\nround-trip min/avg/max = 1.1/2.6/4.0 ms")!!
        assertEquals(0, s.lossPercent)
        assertEquals(3L, s.avgMs)
        assertNull(s.jitterMs)
        val none = PingOutput.parse("4 packets transmitted, 0 received, 100% packet loss, time 3000ms")!!
        assertEquals(100, none.lossPercent)
        assertNull(none.avgMs)
        assertNull(PingOutput.parse("ping: unknown host"))
    }

    @Test fun onlyTimeLines() {
        val s = PingOutput.parse("time=10 ms\ntime=20 ms\n2 packets transmitted, 2 received")!!
        assertEquals(15L, s.avgMs)
    }
}

class AlertRulesTest {
    private val base = Settings(60, 3000, true, quiet = true, quietFrom = 23 * 60, quietTo = 7 * 60)

    @Test fun quietHoursPastMidnight() {
        assertTrue(Alerts.inQuietHours(base, 23 * 60))
        assertTrue(Alerts.inQuietHours(base, 2 * 60))
        assertFalse(Alerts.inQuietHours(base, 7 * 60))
        assertFalse(Alerts.inQuietHours(base, 12 * 60))
        assertFalse(Alerts.inQuietHours(base.copy(quiet = false), 2 * 60))
    }

    @Test fun quietHoursSameDay() {
        val s = base.copy(quietFrom = 13 * 60, quietTo = 14 * 60)
        assertTrue(Alerts.inQuietHours(s, 13 * 60 + 30))
        assertFalse(Alerts.inQuietHours(s, 14 * 60))
        assertFalse(Alerts.inQuietHours(s.copy(quietTo = 13 * 60), 13 * 60))
    }

    @Test fun remoteMessages() {
        val s = Server(id = "a", name = "Web", host = "example.com", ports = listOf(443), ping = false)
        val r = CheckResult("a", "Web", Probe(Proto.TCP, 443), false, null, "Timeout")
        val text = Remote.text(Remote.Kind.Down, s, listOf(r), null)
        assertTrue(text, text.startsWith("🔴 Web is down"))
        assertTrue(text, text.contains("example.com"))
        assertTrue(text, text.contains("Port 443: Timeout"))
        val p = Remote.payload(Remote.Kind.StillDown, s, listOf(r), 60_000, 5, text)
        assertEquals("still_down", p.getString("event"))
        assertEquals("Web", p.getJSONObject("server").getString("name"))
        assertEquals(60_000L, p.getLong("down_for_ms"))
        assertFalse(p.getJSONArray("checks").getJSONObject(0).getBoolean("ok"))
        assertEquals(text, JSONObject(p.toString()).getString("text"))
    }

    @Test fun telegramFormats() {
        assertTrue(TELEGRAM_TOKEN.matches("123456789:AAEhBP0av28JqHuBZ_8B3y-8l1Kq-XSn5H4"))
        assertFalse(TELEGRAM_TOKEN.matches("123456789"))
        assertTrue(TELEGRAM_CHAT.matches("-1001234567890"))
        assertTrue(TELEGRAM_CHAT.matches("@my_channel"))
        assertFalse(TELEGRAM_CHAT.matches("my channel"))
    }
}

class HttpOptionsTest {
    @Test fun inputs() {
        assertEquals(Input.Parsed.Ok<Int?>(null), Input.status(""))
        assertEquals(Input.Parsed.Ok<Int?>(204), Input.status("۲۰۴"))
        assertTrue(Input.status("99") is Input.Parsed.Error)
        assertTrue(Input.status("abc") is Input.Parsed.Error)
        assertEquals(Input.Parsed.Ok<Int?>(1500), Input.millis("1500"))
        assertTrue(Input.millis("-5") is Input.Parsed.Error)
        assertTrue(Input.headers("Authorization: Bearer x\n\nX-A: 1") is Input.Parsed.Ok)
        assertTrue(Input.headers("no colon here") is Input.Parsed.Error)
        assertEquals(listOf("Authorization" to "Bearer x", "X-A" to "1"), Input.headerLines("Authorization: Bearer x\nX-A: 1"))
    }

    @Test fun hostPorts() {
        val ok = Input.hostPorts("1.1.1.1:443, dns.google ,9.9.9.9:53") as Input.Parsed.Ok
        assertEquals(listOf("1.1.1.1" to 443, "dns.google" to 443, "9.9.9.9" to 53), ok.value)
        assertTrue(Input.hostPorts("") is Input.Parsed.Error)
        assertTrue(Input.hostPorts("bad host!:1") is Input.Parsed.Error)
    }

    @Test fun probeCodesAndJson() {
        val plain = Probe(Proto.HTTPS, 443, "/")
        val rich = plain.copy(keyword = "OK", expectStatus = 200, header = "X-A: 1", slowMs = 800)
        assertTrue(plain.code != rich.code)
        assertTrue(rich.code != rich.copy(keyword = "ok2").code)
        assertTrue(rich.code != rich.copy(header = "X-A: 2").code)
        assertEquals(rich, Probe.fromJson(rich.toJson()))
        // Options only belong to HTTP checks.
        val tcp = Probe.fromJson(JSONObject(rich.copy(proto = Proto.TCP).toJson().toString()))!!
        assertEquals("", tcp.keyword)
        assertNull(tcp.expectStatus)
    }
}

class ShareTest {
    private val servers = listOf(
        Server(id = "a", name = "Web", host = "example.com", ports = listOf(22, 443), ping = true, group = "Work", mutedUntil = 99),
        Server(
            id = "b", name = "DNS", host = "9.9.9.9", ports = emptyList(), ping = false,
            checks = listOf(Probe(Proto.DNS, 53, "example.org"), Probe(Proto.HTTPS, 443, "/h", keyword = "ok")),
        ),
    )

    @Test fun roundTrip() {
        val link = Share.encode(servers)
        assertTrue(link.startsWith(Share.PREFIX))
        val back = Share.decode(link)!!
        assertEquals(servers.map { it.copy(mutedUntil = 0) }, back)
        assertEquals(back, Share.decode("  $link  "))
    }

    @Test fun badInput() {
        assertNull(Share.decode("hello"))
        assertNull(Share.decode(Share.PREFIX + "%%%"))
        assertNull(Share.decode(Share.PREFIX + "AAAA"))
        assertNull(Share.decode("[]"))
        assertNotNull(Share.decode("""[{"id":"x","name":"X","host":"example.com","ports":[22],"ping":true}]"""))
    }

    @Test fun fitsInAQrCode() {
        val many = (1..20).map { i -> servers[1].copy(id = "id-$i", name = "Server $i", host = "host$i.example.com") }
        assertTrue(Share.encode(many).length <= Share.MAX_LENGTH)
    }

    @Test fun filterAndNiceScale() {
        assertTrue(ServerFilter.matches(servers[0], "work web"))
        assertTrue(ServerFilter.matches(servers[0], "EXAMPLE"))
        assertFalse(ServerFilter.matches(servers[0], "dns"))
        assertEquals(0L, niceCeil(0))
        assertEquals(1L, niceCeil(1))
        assertEquals(50L, niceCeil(42))
        assertEquals(200L, niceCeil(101))
        assertEquals(1000L, niceCeil(1000))
    }
}

class SummaryTest {
    @After fun reset() {
        Lang.setting = Language.System
    }

    @Test fun headlines() {
        Lang.setting = Language.English
        val a = Server(id = "a", name = "A", host = "h", ports = listOf(22), ping = false)
        val b = a.copy(id = "b")
        val down = mapOf(CheckResult("a", "A", Probe(Proto.TCP, 22), false, null, "").let { it.key to it })
        assertEquals("No servers yet", Summary.of(emptyList(), emptyMap(), NetState.Normal).headline)
        assertEquals(Health.Down, Summary.of(listOf(a, b), down, NetState.Normal).health)
        assertEquals("1 of 2 servers down", Summary.of(listOf(a, b), down, NetState.Normal).headline)
        assertEquals(Health.Paused, Summary.of(listOf(a), emptyMap(), NetState.Offline).health)
        assertEquals("Not checked yet", Summary.of(listOf(a), emptyMap(), NetState.Normal).headline)
    }
}

class AuditFixesTest {
    @Test fun qrSampleSizes() {
        assertEquals(listOf(1, 2), Qr.samples(800, 600))
        assertEquals(listOf(2, 1, 4), Qr.samples(4000, 3000))
        // A 100 MP photo never decodes at full size.
        assertEquals(listOf(4, 8), Qr.samples(12000, 9000))
    }

    @Test fun headersStayOffQrCodes() {
        val s = Server(
            id = "a", name = "API", host = "api.example.com", ports = emptyList(), ping = false,
            checks = listOf(Probe(Proto.HTTPS, 443, "/", header = "Authorization: Bearer secret")),
        )
        val link = Share.encode(listOf(s))
        val back = Share.decode(link)!!.single()
        assertEquals("", back.checks.single().header)
        assertFalse(Share.fileJson(listOf(s)).isEmpty())
        assertTrue("an exported file keeps them", Share.fileJson(listOf(s)).contains("secret"))
    }

    @Test fun handMadeLinksAreChecked() {
        assertNull(Share.decode("""[{"id":"x","name":"X","host":"bad host!","ports":[22],"ping":true}]"""))
        assertNull(Share.decode(Share.PREFIX + "A".repeat(200_001)))
        val ok = Share.decode("""[{"id":"x","name":"X","host":"bad host!","ports":[22],"ping":true},""" +
            """{"id":"y","name":"Y","host":"example.com","ports":[22],"ping":true}]""")!!
        assertEquals(listOf("y"), ok.map { it.id })
    }

    @Test fun headerValuesMustBeAscii() {
        assertTrue(Input.headers("X-User: علی") is Input.Parsed.Error)
        assertTrue(Input.headers("X-A: 1\r\nX-B: 2") is Input.Parsed.Ok) // lines() splits \r\n
        assertTrue(Input.headers("X-A: tab\tok") is Input.Parsed.Ok)
    }

    @Test fun searchTakesPersianDigits() {
        val s = Server(id = "a", name = "Router", host = "192.168.1.1", ports = emptyList(), ping = true)
        assertTrue(ServerFilter.matches(s, "۱۹۲"))
    }

    @Test fun muteEndShowsTheDayWhenNotToday() {
        val now = java.util.Calendar.getInstance().apply { set(2026, 11, 13, 10, 0) }.timeInMillis
        assertEquals(Format.clock(now + 3_600_000), Format.at(now + 3_600_000, now))
        assertTrue(Format.at(now + 24 * 3_600_000L, now).length > 5)
    }
}

class ReadLimitTest {
    @Test fun readAtMost() {
        assertEquals(3, readAtMost(java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3)), 3)!!.size)
        assertNull(readAtMost(java.io.ByteArrayInputStream(ByteArray(40_000)), 39_999))
        assertEquals(0, readAtMost(java.io.ByteArrayInputStream(ByteArray(0)), 10)!!.size)
    }
}
