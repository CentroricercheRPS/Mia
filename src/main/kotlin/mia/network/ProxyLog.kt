package mia.network

import java.time.LocalDateTime

/** A request logged by the proxy (the "mia" format defined in the generated squid.conf). */
data class ProxyEntry(
    val time: LocalDateTime?,
    val client: String,
    val status: String,
    val httpCode: Int,
    val method: String,
    val host: String,
    val port: Int,
    val bytes: Long,
) {
    val denied: Boolean get() = status.contains("DENIED") || httpCode == 403 && status.startsWith("TCP_DENIED")
}

data class DomainStat(
    val host: String,
    val requests: Int,
    val denied: Int,
    val bytes: Long,
    val first: LocalDateTime?,
    val last: LocalDateTime?,
    val ports: Set<Int>,
)

object ProxyLog {
    /** `2026-11-30T12:00:00 172.18.0.3 TCP_TUNNEL/200 CONNECT api.anthropic.com:443 1234` */
    fun parseLine(line: String): ProxyEntry? {
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 6) return null
        val time = runCatching { LocalDateTime.parse(parts[0]) }.getOrNull()
        val (status, code) = parts[2].split('/', limit = 2).let { it[0] to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
        val method = parts[3]
        val url = parts[4]
        val bytes = parts[5].toLongOrNull() ?: 0
        val (host, port) = hostPort(method, url) ?: return null
        return ProxyEntry(time, parts[1], status, code, method, host, port, bytes)
    }

    private fun hostPort(method: String, url: String): Pair<String, Int>? {
        if (method == "CONNECT") {
            val h = url.substringBeforeLast(':')
            val p = url.substringAfterLast(':', "443").toIntOrNull() ?: 443
            return h.lowercase().trim('[', ']') to p
        }
        val m = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*)://([^/:?#]+)(:(\\d+))?").find(url) ?: return null
        val scheme = m.groupValues[1].lowercase()
        val port = m.groupValues[4].toIntOrNull() ?: if (scheme == "https") 443 else 80
        return m.groupValues[2].lowercase() to port
    }

    fun parse(text: String): List<ProxyEntry> = text.lineSequence().mapNotNull { parseLine(it) }.toList()

    fun report(entries: List<ProxyEntry>, since: LocalDateTime? = null): List<DomainStat> =
        entries.filter { since == null || (it.time != null && !it.time.isBefore(since)) }
            .groupBy { it.host }
            .map { (h, list) ->
                DomainStat(
                    host = h,
                    requests = list.size,
                    denied = list.count { it.denied },
                    bytes = list.sumOf { it.bytes },
                    first = list.mapNotNull { it.time }.minOrNull(),
                    last = list.mapNotNull { it.time }.maxOrNull(),
                    ports = list.map { it.port }.toSet(),
                )
            }
            .sortedWith(compareByDescending<DomainStat> { it.requests }.thenBy { it.host })

    /** Is the domain covered by an allowlist entry (".x.it" covers x.it and its subdomains)? */
    fun covered(host: String, allowlist: Collection<String>): Boolean = allowlist.any { d ->
        if (d.startsWith(".")) host == d.drop(1) || host.endsWith(d) else host == d
    }
}
