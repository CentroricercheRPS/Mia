package mia.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProxyLogTest {
    private val log = """
        2026-11-30T10:00:00 172.18.0.3 TCP_TUNNEL/200 CONNECT api.anthropic.com:443 5120
        2026-11-30T10:00:05 172.18.0.3 TCP_TUNNEL/200 CONNECT api.anthropic.com:443 1024
        2026-11-30T10:01:00 172.18.0.3 TCP_DENIED/403 CONNECT example.com:443 3900
        2026-11-30T10:02:00 172.18.0.3 TCP_MISS/200 GET http://deb.debian.org/debian/x 800
        invalid line
        2026-11-30T11:00:00 172.18.0.3 TCP_TUNNEL/200 CONNECT registry.npmjs.org:8443 10
    """.trimIndent()

    @Test
    fun parse() {
        val e = ProxyLog.parse(log)
        assertEquals(5, e.size)
        assertEquals("deb.debian.org", e[3].host)
        assertEquals(80, e[3].port)
        assertTrue(e[2].denied)
        assertFalse(e[0].denied)
        assertEquals(8443, e[4].port)
    }

    @Test
    fun report() {
        val r = ProxyLog.report(ProxyLog.parse(log))
        assertEquals("api.anthropic.com", r.first().host)
        assertEquals(2, r.first().requests)
        assertEquals(6144, r.first().bytes)
        assertEquals(1, r.first { it.host == "example.com" }.denied)
        val since = ProxyLog.report(ProxyLog.parse(log), java.time.LocalDateTime.parse("2026-11-30T10:30:00"))
        assertEquals(listOf("registry.npmjs.org"), since.map { it.host })
    }

    @Test
    fun covered() {
        val allow = listOf(".anthropic.com", "repo.maven.apache.org")
        assertTrue(ProxyLog.covered("api.anthropic.com", allow))
        assertTrue(ProxyLog.covered("anthropic.com", allow))
        assertTrue(ProxyLog.covered("repo.maven.apache.org", allow))
        assertFalse(ProxyLog.covered("evilanthropic.com", allow))
        assertFalse(ProxyLog.covered("maven.apache.org", allow))
    }
}
