package mia.harness

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mia.core.MiaException
import mia.docker.Compose
import mia.docker.Docker
import mia.docker.SyncHelper
import mia.gen.Generator.Companion.shellQuote
import mia.sync.Progress
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

data class InstalledHarness(val name: String, val version: String, val installedAt: String)

/** Harnesses installed in the shared volume (via the helper, read-only). */
class HarnessStore(private val helper: SyncHelper, val volume: String) {
    fun ensure() {
        if (!Docker.volumeExists(volume)) Docker.createVolume(volume, mapOf("mia.kind" to "harness"))
    }

    fun installed(): List<InstalledHarness> {
        if (!Docker.volumeExists(volume)) return emptyList()
        val r = helper.run(listOf(SyncHelper.Mount(volume, "/h", true)), listOf("ls-harness", "/h"), SyncHelper.Privilege.Read)
        return r.out.lineSequence().filter { it.contains('/') }.map { line ->
            val (nv, date) = line.split('\t', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            InstalledHarness(nv.substringBefore('/'), nv.substringAfter('/'), date.trim())
        }.sortedWith(compareBy<InstalledHarness> { it.name }.thenComparator { a, b -> Versions.compare(a.version, b.version) }).toList()
    }

    fun versionsOf(name: String): List<String> = installed().filter { it.name == name }.map { it.version }

    fun remove(name: String, version: String) {
        SyncHelper.requireOk(
            helper.run(listOf(SyncHelper.Mount(volume, "/h", false)), listOf("rmtree", "/h", name, version), SyncHelper.Privilege.Write),
            "Removing $name $version",
        )
    }
}

data class LatestInfo(val version: String, val publishedAt: Instant?) {
    fun ageDays(): Long? = publishedAt?.let { Duration.between(it, Instant.now()).toDays() }
}

/**
 * Installs a harness in the shared volume using the project's ephemeral "installer" container: agent image,
 * root user, no project volumes, a dedicated proxy with only the install domains.
 */
class Installer(private val compose: Compose) {
    private val safe = Regex("^[A-Za-z0-9@/._+~-]+$")
    private val safeUrl = Regex("^https://[A-Za-z0-9._~:/?#\\[\\]@!$&()*+,;=%{}-]+$")

    private fun check(value: String, what: String): String {
        if (!safe.matches(value)) throw MiaException("Invalid $what: '$value'")
        return value
    }

    private fun runInstaller(script: String, onLine: (String) -> Unit): Int =
        compose.stream("--profile", "install", "run", "--rm", "--no-deps", "installer", script, onLine = onLine)

    private fun capture(script: String): String {
        val out = StringBuilder()
        val code = runInstaller(script) { out.appendLine(it) }
        if (code != 0) throw MiaException("Installer command failed:${out.toString().trim().takeLast(800)}")
        return out.toString()
    }

    /** Starts the installer proxy ("run" dependencies are disabled so the agent is not started). */
    private fun startInstallProxy() {
        compose.run("--profile", "install", "up", "-d", "--no-build", "proxy-install", timeoutSec = 1800).orThrow("Starting the install proxy")
    }

    private fun stopInstallProxy() {
        compose.run("--profile", "install", "rm", "-s", "-f", "proxy-install", timeoutSec = 300)
    }

    fun <T> withProxy(block: () -> T): T {
        startInstallProxy()
        try { return block() } finally { stopInstallProxy() }
    }

    fun latest(d: HarnessDescriptor): LatestInfo = withProxy { latestNoProxy(d) }

    private fun latestNoProxy(d: HarnessDescriptor): LatestInfo {
        val i = d.install
        return when (i.method) {
            InstallMethod.Npm -> {
                val pkg = check(i.`package`!!, "npm package")
                val out = capture("npm view ${shellQuote(pkg)} dist-tags.latest time --json 2>/dev/null")
                val json = Json.parseToJsonElement(jsonPart(out)).jsonObject
                val v = json["dist-tags.latest"]?.jsonPrimitive?.content ?: throw MiaException("Version of $pkg not found")
                val time = (json["time"] as? JsonObject)?.get(v)?.jsonPrimitive?.content
                LatestInfo(v, time?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() })
            }
            InstallMethod.Pip -> {
                val pkg = check(i.`package`!!, "pip package")
                val base = System.getenv("MIA_PYPI_JSON") ?: "https://pypi.org/pypi"
                val out = capture("curl $CURL_OPTS ${shellQuote("$base/$pkg/json")}")
                val json = Json.parseToJsonElement(jsonPart(out)).jsonObject
                val v = json["info"]!!.jsonObject["version"]!!.jsonPrimitive.content
                val up = json["releases"]?.jsonObject?.get(v)?.jsonArray?.firstOrNull()?.jsonObject?.get("upload_time_iso_8601")?.jsonPrimitive?.content
                LatestInfo(v, up?.let { runCatching { Instant.parse(it) }.getOrNull() })
            }
            InstallMethod.Binary, InstallMethod.Script -> {
                val url = i.latestUrl ?: throw MiaException("For ${d.name}, specify the version to install (latestUrl is missing).")
                if (!safeUrl.matches(url)) throw MiaException("Invalid latestUrl")
                // markers: docker compose writes its own progress lines ("Container … Creating") to the same output
                val out = capture("echo $BEGIN && curl $CURL_OPTS ${shellQuote(url)} && echo && echo $END")
                LatestInfo(check(versionFrom(between(out), url), "version"), null)
            }
        }
    }

    companion object {
        private const val BEGIN = "@@MIA-BEGIN@@"
        private const val END = "@@MIA-END@@"

        /** Retries the transient failures of the path to the release servers (resets during the TLS handshake). */
        const val CURL_OPTS = "-fsSL --retry 3 --retry-all-errors --connect-timeout 20"

        /** What the command printed between the markers, without the lines docker compose adds around it. */
        fun between(out: String): String {
            val lines = out.lines().map { it.trimEnd('\r') }
            val s = lines.indexOfFirst { it.trim() == BEGIN }
            val e = lines.indexOfLast { it.trim() == END }
            if (s < 0 || e <= s) throw MiaException("Unexpected response:${out.take(300)}")
            return lines.subList(s + 1, e).joinToString("\n")
        }

        /** Version from a latestUrl body: a JSON release manifest with a "version" field, or plain text (first line). */
        fun versionFrom(body: String, url: String): String =
            (if (body.trimStart().startsWith("{")) Regex("\"version\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1) else null)
                ?.removePrefix("v")
                ?: body.lineSequence().map { it.trim().removePrefix("v") }.firstOrNull { it.isNotEmpty() && !it.startsWith("{") }
                ?: throw MiaException("No version found at $url")
    }

    private fun jsonPart(out: String): String {
        val s = out.indexOf('{'); val e = out.lastIndexOf('}')
        if (s < 0 || e < s) throw MiaException("Unexpected response:${out.take(300)}")
        return out.substring(s, e + 1)
    }

    /** sh script that installs [version] in /opt/harness/<name>/<version>. */
    fun script(d: HarnessDescriptor, version: String): String {
        check(version, "version")
        val prefix = "/opt/harness/${d.name}/$version"
        val p = shellQuote(prefix)
        val i = d.install
        val install = when (i.method) {
            InstallMethod.Npm -> "npm install -g --no-fund --no-audit --prefix $p ${shellQuote(check(i.`package`!!, "package") + "@" + version)}"
            InstallMethod.Pip -> buildString {
                append("python3 -m venv $p/venv && $p/venv/bin/pip install --no-cache-dir --disable-pip-version-check ")
                append(shellQuote(check(i.`package`!!, "package") + "==" + version))
                append(" && mkdir -p $p/bin")
                d.bin.forEach { b -> append(" && ln -sf ../venv/bin/${shellQuote(b)} $p/bin/${shellQuote(b)}") }
            }
            InstallMethod.Binary -> {
                val url = i.url!!.replace("{version}", version)
                if (!safeUrl.matches(url)) throw MiaException("Invalid URL: $url")
                val shaCmd = i.sha256[version]?.let { "echo ${shellQuote(it)}" }
                    ?: i.sha256Url?.replace("{version}", version)?.let { u ->
                        if (!safeUrl.matches(u)) throw MiaException("Invalid sha256Url")
                        "curl $CURL_OPTS ${shellQuote(u)} | cut -d' ' -f1"
                    }
                    ?: throw MiaException("No checksum for ${d.name} $version")
                buildString {
                    append("curl $CURL_OPTS ${shellQuote(url)} -o /tmp/mia-dl && SHA=$($shaCmd) && [ -n \"\$SHA\" ] ")
                    append("&& echo \"\$SHA  /tmp/mia-dl\" | sha256sum -c - && mkdir -p $p/bin ")
                    if (i.archivePath != null) {
                        append("&& mkdir -p /tmp/mia-x && tar -xzf /tmp/mia-dl -C /tmp/mia-x ")
                        append("&& cp /tmp/mia-x/${shellQuote(i.archivePath)} $p/bin/${shellQuote(d.command)} ")
                    } else {
                        append("&& cp /tmp/mia-dl $p/bin/${shellQuote(d.command)} ")
                    }
                    append("&& chmod 755 $p/bin/${shellQuote(d.command)}")
                }
            }
            InstallMethod.Script -> "export PREFIX=$p VERSION=${shellQuote(version)} && mkdir -p $p/bin && ( ${i.script} )"
        }
        val verify = d.verify?.let { "PATH=$p/bin:\$PATH ${it}" } ?: "test -x $p/bin/${shellQuote(d.command)}"
        return """
            set -eu
            umask 022
            rm -rf $p
            mkdir -p $p
            trap 'st=${'$'}?; if [ ${'$'}st -ne 0 ]; then rm -rf $p; echo "INSTALLATION FAILED (exit code ${'$'}st)"; fi' EXIT
            echo "Installing ${d.name} $version in $prefix"
            $install
            test -e $p/bin/${shellQuote(d.command)}
            echo "Check: ${'$'}($verify 2>&1 | head -n1)"
            chown -R 0:0 $p
            chmod -R a+rX,go-w $p
            date -u +%Y-%m-%dT%H:%M:%SZ > $p/.mia-installed
            echo "Installed."
        """.trimIndent()
    }

    fun install(d: HarnessDescriptor, version: String, progress: Progress) {
        val code = withProxy { runInstaller(script(d, version)) { progress.step(it) } }
        if (code != 0) throw MiaException("Installing ${d.name} $version failed (exit code $code). Check the install domains and the output.")
    }
}

object Versions {
    /** "Natural" version comparison (1.10 > 1.9). */
    fun compare(a: String, b: String): Int {
        val pa = a.split('.', '-', '+')
        val pb = b.split('.', '-', '+')
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrNull(i) ?: return -1
            val y = pb.getOrNull(i) ?: return 1
            val nx = x.toIntOrNull(); val ny = y.toIntOrNull()
            val c = if (nx != null && ny != null) nx.compareTo(ny) else x.compareTo(y)
            if (c != 0) return c
        }
        return 0
    }
}
