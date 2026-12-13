package com.samaliyan.portwatch

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InputTest {
    private fun ok(s: String) = (Input.host(s) as Input.Parsed.Ok).value
    private fun bad(s: String) = assertTrue("expected error for '$s'", Input.host(s) is Input.Parsed.Error)

    @Test fun plainHosts() {
        assertEquals("example.com", ok("example.com").host)
        assertEquals("example.com", ok("  Example.COM.  ").host)
        assertEquals("10.0.0.1", ok("10.0.0.1").host)
        assertEquals("my_server.lan", ok("my_server.lan").host)
        assertEquals("2001:db8::1", ok("2001:db8::1").host)
        assertEquals("::1", ok("::1").host)
    }

    @Test fun pastedUrls() {
        val h = ok("https://example.com:8443/health?x=1#top")
        assertEquals("example.com", h.host)
        assertEquals(8443, h.port)
        assertEquals("https", h.scheme)
        assertEquals("/health?x=1", h.path)
        val v6 = ok("http://[2001:db8::1]:8080/")
        assertEquals("2001:db8::1", v6.host)
        assertEquals(8080, v6.port)
        assertNull(v6.path)
        assertEquals("example.com", ok("ssh://root@example.com").host)
        assertEquals(22, ok("example.com:22").port)
    }

    @Test fun persianDigits() {
        assertEquals("192.168.1.1", ok("۱۹۲.۱۶۸.۱.۱").host)
        assertEquals(Input.Parsed.Ok(listOf(22, 443, 8080)), Input.ports("۲۲، ۴۴۳ 8080"))
    }

    @Test fun badHosts() {
        bad("")
        bad("   ")
        bad("-c")
        bad("exa mple.com")
        bad("example.com:99999")
        bad("example.com:abc")
        bad("1.2.3")
        bad("[2001:db8::1")
        bad("a..b")
    }

    @Test fun ports() {
        assertEquals(Input.Parsed.Ok(listOf(22, 443)), Input.ports("22, 443; 22"))
        assertEquals(Input.Parsed.Ok(emptyList<Int>()), Input.ports("  "))
        assertTrue(Input.ports("22, 0") is Input.Parsed.Error)
        assertTrue(Input.ports("22, 70000") is Input.Parsed.Error)
        assertTrue(Input.ports("ssh") is Input.Parsed.Error)
        assertEquals(443, Input.port(" ۴۴۳ "))
        assertNull(Input.port("0"))
    }

    @Test fun dnsNameAndPath() {
        assertEquals(Input.Parsed.Ok("example.com"), Input.dnsName("Example.com."))
        assertEquals(Input.Parsed.Ok(""), Input.dnsName(""))
        assertTrue(Input.dnsName("bad name.com") is Input.Parsed.Error)
        assertTrue(Input.dnsName("مثال.com") is Input.Parsed.Error)
        assertTrue(Input.dnsName("a".repeat(64) + ".com") is Input.Parsed.Error)
        assertEquals(Input.Parsed.Ok(""), Input.path("/"))
        assertEquals(Input.Parsed.Ok("/health"), Input.path("health"))
        assertTrue(Input.path("/a b") is Input.Parsed.Error)
    }
}

class DnsTest {
    @Test fun queryLayout() {
        val q = Dns.query(0x1234, "example.com")!!
        assertEquals(0x12, q[0].toInt() and 0xFF)
        assertEquals(0x34, q[1].toInt() and 0xFF)
        assertEquals(1, q[5].toInt()) // one question
        assertEquals(7, q[12].toInt()) // "example"
        assertEquals(12 + 1 + 7 + 1 + 3 + 1 + 4, q.size)
    }

    @Test fun badNames() {
        assertNull(Dns.query(1, ""))
        assertNull(Dns.query(1, "a..b"))
        assertNull(Dns.query(1, "x".repeat(64)))
        assertNull(Dns.query(1, "a b.com"))
    }

    @Test fun rcode() {
        val resp = ByteArray(12).also { it[0] = 0x12; it[1] = 0x34; it[2] = 0x81.toByte(); it[3] = 0x83.toByte() }
        assertEquals(3, Dns.rcode(resp, 12, 0x1234))
        assertNull(Dns.rcode(resp, 12, 0x9999)) // other id
        assertNull(Dns.rcode(resp, 11, 0x1234)) // too short
        resp[2] = 0x01 // a query, not a response
        assertNull(Dns.rcode(resp, 12, 0x1234))
    }
}

class BannerTest {
    private fun read(proto: Proto, vararg lines: String?): Banner.Greeting {
        val it = lines.iterator()
        return Banner.read(proto) { if (it.hasNext()) it.next() else null }
    }

    @Test fun multiLineSmtp() {
        assertTrue(read(Proto.SMTP, "220-mail.example.com ESMTP", "220-please wait", "220 ready").ok)
        assertFalse(read(Proto.SMTP, "554 go away").ok)
        assertEquals("Closed", read(Proto.SMTP, "220-hello", null).detail)
    }

    @Test fun sshWithPreamble() {
        assertTrue(read(Proto.SSH, "Welcome", "SSH-2.0-OpenSSH_9.6").ok)
        assertFalse(read(Proto.SSH, "HTTP/1.1 400 Bad Request").ok)
    }

    @Test fun others() {
        assertTrue(read(Proto.POP3, "+OK Dovecot ready.").ok)
        assertTrue(read(Proto.IMAP, "* OK [CAPABILITY IMAP4rev1] ready").ok)
        assertTrue(read(Proto.FTP, "220 FTP").ok)
        assertEquals("Closed", read(Proto.FTP).detail)
    }
}

class ModelTest {
    @Test fun legacyServerJsonLoads() {
        // Format written by 1.0 and 1.1: no "checks".
        val raw = """[{"id":"a","name":"Web","host":"example.com","ports":[22,443],"ping":true}]"""
        val list = ServerJson.decode(raw)
        assertEquals(0, list.lost)
        val s = list.servers.single()
        assertEquals(listOf("ping", "tcp:22", "tcp:443"), s.targets().map { it.code })
    }

    @Test fun roundTrip() {
        val s = Server(
            id = "x", name = "Mail", host = "mail.example.com", ports = listOf(25), ping = false,
            checks = listOf(
                Probe(Proto.HTTPS, 443, "/health", insecure = true),
                Probe(Proto.DNS, 53, "example.org"),
                Probe(Proto.UDP, 51820, expectReply = true),
            ),
        )
        val back = ServerJson.decode(ServerJson.encode(listOf(s))).servers.single()
        assertEquals(s, back)
    }

    @Test fun oneBadEntryDoesNotLoseTheRest() {
        val raw = """[{"id":"a","host":"a.com"},{"name":"no id"},{"id":"b","host":"b.com","ports":["x",70000,80]}]"""
        val list = ServerJson.decode(raw)
        assertEquals(1, list.lost)
        assertEquals(listOf("a", "b"), list.servers.map { it.id })
        assertEquals(listOf(80), list.servers[1].ports)
        assertFalse(list.broken)
    }

    @Test fun damagedJsonIsReported() {
        val list = ServerJson.decode("""[{"id":"a","host":""")
        assertTrue(list.broken)
        assertTrue(list.servers.isEmpty())
    }

    @Test fun codesAreStableAndDistinct() {
        assertEquals("ping", Probe(Proto.PING).code)
        assertEquals("tcp:22", Probe(Proto.TCP, 22).code)
        assertEquals("https:443:/x+k", Probe(Proto.HTTPS, 443, "/x", insecure = true).code)
        assertTrue(Probe(Proto.UDP, 53).code != Probe(Proto.UDP, 53, expectReply = true).code)
        assertEquals("HTTPS /x", Probe(Proto.HTTPS, 443, "/x").label)
        assertEquals("HTTP 8080", Probe(Proto.HTTP, 8080).label)
    }

    @Test fun resultJson() {
        val r = CheckResult("s", "Web", Probe(Proto.TLS, 993), true, 42, "Cert expires in 3 days", 1000L, warn = true)
        assertEquals(r, CheckResult.fromJson(r.toJson()))
        assertNull(CheckResult.fromJson(org.json.JSONObject("{}")))
        assertNotNull(JSONArray().put(r.toJson()))
    }
}

class HealthTest {
    private val s = Server(id = "s", name = "S", host = "h", ports = listOf(22), ping = true)
    private fun r(p: Probe, ok: Boolean, skipped: Boolean = false, warn: Boolean = false) =
        CheckResult("s", "S", p, ok, null, "", skipped = skipped, warn = warn)

    @Test fun server() {
        val ping = Probe(Proto.PING)
        val ssh = Probe(Proto.TCP, 22)
        fun map(vararg rs: CheckResult) = rs.associateBy { it.key }
        assertEquals(Health.Unknown, Health.of(s, emptyMap()))
        assertEquals(Health.Up, Health.of(s, map(r(ping, true), r(ssh, true))))
        assertEquals(Health.Down, Health.of(s, map(r(ping, true), r(ssh, false))))
        assertEquals(Health.Warn, Health.of(s, map(r(ping, true), r(ssh, true, warn = true))))
        // Ping skipped (VPN on) must not hide that the port is up.
        assertEquals(Health.Up, Health.of(s, map(r(ping, true, skipped = true), r(ssh, true))))
        assertEquals(Health.Down, Health.of(s, map(r(ping, true, skipped = true), r(ssh, false))))
        assertEquals(Health.Paused, Health.of(s, map(r(ping, true, skipped = true), r(ssh, true, skipped = true))))
        assertEquals(Health.Unknown, Health.of(s, map(r(ping, true))))
    }

    @Test fun problemsFirst() {
        val a = s.copy(id = "a")
        val b = s.copy(id = "b")
        val c = s.copy(id = "c")
        val results = listOf(
            CheckResult("b", "", Probe(Proto.TCP, 22), false, null, ""),
        ).associateBy { it.key }
        assertEquals(listOf("b", "a", "c"), sortForDisplay(listOf(a, b, c), results).map { it.id })
        val o = Overview.of(listOf(a, b, c), results)
        assertEquals(1, o.down)
        assertEquals(2, o.unknown)
    }
}

class FormatTest {
    @Test fun texts() {
        assertEquals("30s", Format.interval(30))
        assertEquals("5 min", Format.interval(300))
        assertEquals("1 h", Format.interval(3600))
        assertEquals("1m 30s", Format.interval(90))
        assertEquals("2m 5s", Format.duration(125_000))
        assertEquals("just now", Format.ago(1000, 2000))
        assertEquals("5 min ago", Format.ago(0, 300_000))
    }

    @Test fun outages() {
        val ev = listOf(
            Event(100, "s", "S", "Ping", false, "No reply"),
            Event(200, "s", "S", "Ping", true, "Reply"),
            Event(300, "s", "S", "Port 22", false, "Refused"),
            Event(50, "s", "S", "Ping", true, "Reply"), // first check, not an outage
        )
        val o = Outages.from(ev)
        assertEquals(2, o.size)
        assertEquals("Port 22", o[0].target)
        assertNull(o[0].end) // ongoing
        assertEquals(200L, o[1].end)
        // The check was removed while down: no "ongoing" outage forever.
        assertEquals(1, Outages.from(ev) { _, t -> t != "Port 22" }.size)
    }

    @Test fun versions() {
        assertTrue(Updater.isNewer("1.10.0", "1.9.2"))
        assertTrue(Updater.isNewer("V1.3.0", "1.2.0"))
        assertFalse(Updater.isNewer("1.2.0", "1.2.0"))
        assertFalse(Updater.isNewer("1.3.0-rc1", "1.3.0"))
        assertTrue(Updater.isNewer("1.3.0", "1.3.0-rc1"))
        assertFalse(Updater.isNewer("1.2", "1.2.0"))
    }
}
