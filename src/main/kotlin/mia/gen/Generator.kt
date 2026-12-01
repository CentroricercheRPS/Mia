package mia.gen

import com.samskivert.mustache.Mustache
import mia.core.MiaException
import mia.harness.Domains
import mia.harness.HarnessRegistry
import mia.project.FolderBinding
import mia.project.GlobalConfig
import mia.project.NetworkMode
import mia.project.Project
import mia.project.ProjectPaths
import mia.stack.StackModule
import mia.stack.StackRegistry
import java.io.File

/**
 * Generates a project's Docker configuration in projects/<p>/generated/. The security invariants
 * (internal network, proxy as the only way out, unprivileged user, no host mounts in the agent, read-only
 * harness and policy) are written here and do not depend on the configuration.
 */
class Generator(private val harnesses: HarnessRegistry, private val global: GlobalConfig) {

    data class Output(val files: Map<String, String>) {
        /** Writes the files and returns those that changed compared to the previous content. */
        fun writeTo(dir: File): List<String> {
            val changed = ArrayList<String>()
            for ((rel, content) in files) {
                val f = File(dir, rel)
                f.parentFile.mkdirs()
                if (!f.isFile || f.readText() != content) {
                    f.writeText(content)
                    changed += rel
                }
            }
            // removes generated files that are no longer needed (e.g. a previous harness's policy)
            dir.walkBottomUp().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(dir).invariantSeparatorsPath
                if (rel !in files) { f.delete(); changed += "-$rel" }
            }
            return changed
        }
    }

    fun stacksOf(p: Project): List<Pair<StackModule, String>> = p.stacks.mapNotNull { s ->
        StackRegistry.get(s.name)?.let { it to (s.version ?: it.defaultVersion) }
    }

    /** Effective stacks: the chosen ones plus the runtimes the harness requires. */
    fun effectiveStacks(p: Project): List<Pair<StackModule, String>> {
        val chosen = stacksOf(p).toMutableList()
        val provided = chosen.flatMap { it.first.provides }.toMutableSet()
        val h = p.harness?.let { harnesses.get(it.name).descriptor }
        for (req in h?.requires.orEmpty()) {
            if (req !in provided) {
                val s = StackRegistry.get(req) ?: throw MiaException("Harness ${h!!.name} requires '$req', which Mia cannot install.")
                chosen += s to s.defaultVersion
                provided += s.provides
            }
        }
        return chosen
    }

    /**
     * Agent allowlist: domains of the CHOSEN stacks (not those added only because the harness requires their
     * runtime: the npm registry for Claude Code is needed by the installer, not the agent), the harness and the user.
     */
    fun runtimeDomains(p: Project): List<String> {
        val h = p.harness?.let { harnesses.get(it.name).descriptor }
        return Domains.normalize(
            stacksOf(p).flatMap { it.first.domains(p.mirror) } + h?.runtimeDomains.orEmpty() + p.network.extraDomains,
        )
    }

    fun installDomains(p: Project): List<String> {
        val h = p.harness?.let { harnesses.get(it.name).descriptor } ?: return emptyList()
        val mirror = effectiveStacks(p).filter { it.first.name in h.requires }.flatMap { it.first.domains(p.mirror) }
        return Domains.normalize(h.installDomains + mirror)
    }

    fun generate(p: Project): Output {
        val files = LinkedHashMap<String, String>()
        val stacks = effectiveStacks(p)
        val hEntry = p.harness?.let { harnesses.get(it.name) }

        // --- agent image
        val configFiles = LinkedHashMap<String, String>()
        stacks.forEach { (s, _) -> configFiles.putAll(s.configFiles(p.mirror)) }
        if (hEntry != null) {
            val ctx = mapOf(
                "project" to p.name,
                "denyReadJson" to denyReads(p).joinToString(",\n") { "      " + jsonString("Read($it)") },
            )
            for (pol in hEntry.descriptor.policy) {
                configFiles[pol.target] = Mustache.compiler().escapeHTML(false)
                    .compile(harnesses.policyTemplate(hEntry, pol)).execute(ctx)
            }
        }
        configFiles["/usr/local/lib/mia/verify-sandbox.sh"] = verifyScript(p)
        configFiles.forEach { (path, content) -> files["agent/files$path"] = content }
        files["agent/Dockerfile"] = dockerfile(p, stacks, configFiles.keys)

        // --- proxy
        files["proxy/Dockerfile"] = PROXY_DOCKERFILE
        files["proxy/squid.conf"] = squidConf(p.network.mode, "/etc/squid/allowed-domains.txt")
        files["proxy/allowed-domains.txt"] = domainsFile("Domains reachable by the agent (project ${p.name}).", runtimeDomains(p))
        files["proxy/squid-install.conf"] = squidConf(NetworkMode.Allowlist, "/etc/squid/install-domains.txt")
        files["proxy/install-domains.txt"] = domainsFile("Domains reachable ONLY by the harness installer.", installDomains(p))

        files["compose.yaml"] = compose(p, stacks)
        return Output(files)
    }

    fun write(p: Project, paths: ProjectPaths): List<String> = generate(p).writeTo(paths.generated)

    // ------------------------------------------------------------------ pieces

    private fun denyReads(p: Project): List<String> {
        val patterns = (FolderBinding.DEFAULT_EXCLUDES + p.folders.flatMap { it.exclude })
            .filter { !it.endsWith("/") }
            .distinct()
        return patterns.map { "**/$it" }
    }

    private fun dockerfile(p: Project, stacks: List<Pair<StackModule, String>>, configPaths: Collection<String>): String {
        val h = p.harness
        val home = "/home/mia"
        val cacheDirs = stacks.flatMap { it.first.caches.values }.map { "$home/$it" }
        val stateDir = h?.let { harnesses.get(it.name).descriptor.stateDir }
        val agentDirs = p.folders.map { it.agent.trimEnd('/') }
        val miaDirs = (cacheDirs + listOfNotNull(stateDir) + agentDirs).distinct()
        // intermediate directories under home: owned by mia with the sticky bit, so mia cannot delete root-owned files
        val homeParents = (cacheDirs + listOfNotNull(stateDir) + configPaths.filter { it.startsWith("$home/") })
            .flatMap { parentsUnder(it, home) }
            .distinct()
            .filter { it !in miaDirs }
        val rootConfig = configPaths.joinToString(" ") { shellQuote(it) }
        val sb = StringBuilder()
        sb.appendLine("# Generated by Mia for project ${p.name}. Do not edit: regenerate from the TUI.")
        stacks.flatMap { (s, v) -> s.stages(v) }.distinct().forEach { sb.appendLine(it) }
        sb.appendLine()
        sb.appendLine("FROM ubuntu:noble")
        sb.appendLine("ARG DEBIAN_FRONTEND=noninteractive")
        sb.appendLine(
            """
            RUN apt-get update \
             && apt-get install -y --no-install-recommends git curl ca-certificates unzip xz-utils less procps ripgrep jq tini \
             && rm -rf /var/lib/apt/lists/*
            """.trimIndent(),
        )
        for ((s, v) in stacks) {
            sb.appendLine()
            sb.appendLine("# --- ${s.title} $v")
            sb.appendLine(s.dockerfile(v))
        }
        sb.appendLine()
        sb.appendLine("# --- user mia: high UID, no sudo, matches no real user on the host")
        sb.appendLine(
            """
            RUN (userdel -r ubuntu 2>/dev/null || true) \
             && groupadd -g ${p.agentGid} mia \
             && useradd -m -u ${p.agentUid} -g ${p.agentGid} -s /bin/bash mia \
             && git config --system safe.directory '*' \
             && git config --system init.defaultBranch main \
             && git config --system credential.helper ''
            """.trimIndent(),
        )
        sb.appendLine()
        sb.appendLine("# --- fixed configuration (root-owned): stacks, harness policy, verification script")
        sb.appendLine("COPY --chown=root:root files/ /")
        val mkdirs = (miaDirs + homeParents + listOf("/workspace")).distinct().joinToString(" ") { shellQuote(it) }
        sb.appendLine("RUN mkdir -p $mkdirs \\")
        if (rootConfig.isNotEmpty()) sb.appendLine(" && chmod 644 $rootConfig && chmod 755 /usr/local/lib/mia/verify-sandbox.sh \\")
        if (homeParents.isNotEmpty()) sb.appendLine(" && chown mia:mia ${homeParents.joinToString(" ") { shellQuote(it) }} && chmod 1755 ${homeParents.joinToString(" ") { shellQuote(it) }} \\")
        if (miaDirs.isNotEmpty()) sb.appendLine(" && chown mia:mia ${miaDirs.joinToString(" ") { shellQuote(it) }} \\")
        sb.appendLine(" && chmod 755 /workspace")
        if (h?.version != null) {
            sb.appendLine()
            sb.appendLine("# --- harness ${h.name} ${h.version}: installed in volume ${global.harnessVolume}, mounted read-only")
            sb.appendLine("RUN mkdir -p /opt/mia && ln -s ${shellQuote("/opt/harness/${h.name}/${h.version}/bin")} /opt/mia/harness-bin")
            sb.appendLine("ENV PATH=/opt/mia/harness-bin:\$PATH")
        }
        sb.appendLine()
        sb.appendLine("USER mia")
        sb.appendLine("WORKDIR ${p.folders.firstOrNull()?.agent ?: "/workspace"}")
        sb.appendLine("ENTRYPOINT [\"/usr/bin/tini\", \"--\"]")
        sb.appendLine("CMD [\"sleep\", \"infinity\"]")
        return sb.toString()
    }

    private fun parentsUnder(path: String, home: String): List<String> {
        val out = ArrayList<String>()
        var cur = path.substringBeforeLast('/')
        while (cur.length > home.length && cur.startsWith("$home/")) {
            out += cur
            cur = cur.substringBeforeLast('/')
        }
        return out
    }

    fun agentEnv(p: Project, stacks: List<Pair<StackModule, String>>): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        env["HOME"] = "/home/mia"
        env["HTTPS_PROXY"] = "http://proxy:3128"
        env["HTTP_PROXY"] = "http://proxy:3128"
        env["https_proxy"] = "http://proxy:3128"
        env["http_proxy"] = "http://proxy:3128"
        env["NO_PROXY"] = "localhost,127.0.0.1"
        env["no_proxy"] = "localhost,127.0.0.1"
        env["GIT_AUTHOR_NAME"] = p.gitAuthorName
        env["GIT_AUTHOR_EMAIL"] = p.gitAuthorEmail
        env["GIT_COMMITTER_NAME"] = p.gitAuthorName
        env["GIT_COMMITTER_EMAIL"] = p.gitAuthorEmail
        env["SSH_AUTH_SOCK"] = ""
        env["MIA_PROJECT"] = p.name
        env["MIA_NETWORK_MODE"] = when (p.network.mode) { NetworkMode.Allowlist -> "allowlist"; NetworkMode.OpenLogged -> "open-logged" }
        stacks.forEach { (s, _) -> env.putAll(s.env(p.mirror)) }
        p.harness?.let { env.putAll(harnesses.get(it.name).descriptor.env) }
        return env
    }

    private fun compose(p: Project, stacks: List<Pair<StackModule, String>>): String {
        val h = p.harness?.let { harnesses.get(it.name).descriptor }
        val vol = LinkedHashMap<String, Pair<String, Boolean>>() // key -> (real name, external)
        val agentMounts = ArrayList<String>()
        for (f in p.folders) {
            val key = "folder-${f.name}"
            vol[key] = Volumes.folder(p.name, f.name) to true
            agentMounts += "$key:${f.agent}"
        }
        for ((s, _) in stacks) for ((suffix, path) in s.caches) {
            val key = "cache-$suffix"
            vol[key] = "mia-${p.name}-cache-$suffix" to false
            agentMounts += "$key:/home/mia/$path"
        }
        vol["harness"] = global.harnessVolume to true
        agentMounts += "harness:/opt/harness:ro"
        if (h?.stateDir != null) {
            vol["hstate"] = Volumes.harnessState(h.name) to true
            agentMounts += "hstate:${h.stateDir}"
        }
        vol["proxylog"] = Volumes.proxyLog(p.name) to false

        val y = StringBuilder()
        y.appendLine("# Generated by Mia for project ${p.name}. Do not edit: regenerate from the TUI.")
        y.appendLine("# The agent has no host mounts: it works on volumes populated by rsync when the session starts.")
        // no top-level "name:": the compose project name always comes from -p (compatible with Compose v2.1)
        y.appendLine("services:")
        y.appendLine("  agent:")
        y.appendLine("    build: { context: ./agent }")
        y.appendLine("    image: ${q(Volumes.agentImage(p.name))}")
        y.appendLine("    init: false")
        y.appendLine("    networks: [sandbox]")
        y.appendLine("    depends_on: [proxy]")
        y.appendLine("    volumes:")
        agentMounts.forEach { y.appendLine("      - ${q(it)}") }
        y.appendLine("    environment:")
        agentEnv(p, stacks).forEach { (k, v) -> y.appendLine("      $k: ${q(v)}") }
        y.appendLine("    cap_drop: [ALL]")
        y.appendLine("    security_opt: [\"no-new-privileges:true\"]")
        y.appendLine("    pids_limit: ${p.resources.pids}")
        y.appendLine("    mem_limit: ${p.resources.memoryGb}g")
        y.appendLine("    cpus: ${p.resources.cpus}")
        y.appendLine()
        y.appendLine("  proxy:")
        y.appendLine("    build: { context: ./proxy }")
        y.appendLine("    image: \"mia-proxy:latest\"")
        y.appendLine("    networks: [sandbox, egress]")
        y.appendLine("    volumes:")
        y.appendLine("      - \"./proxy/squid.conf:/etc/squid/squid.conf:ro\"")
        y.appendLine("      - \"./proxy/allowed-domains.txt:/etc/squid/allowed-domains.txt:ro\"")
        y.appendLine("      - \"proxylog:/var/log/squid\"")
        y.appendLine("    cap_drop: [ALL]")
        y.appendLine("    cap_add: [SETUID, SETGID, CHOWN, DAC_OVERRIDE]")
        y.appendLine("    security_opt: [\"no-new-privileges:true\"]")
        y.appendLine("    mem_limit: 256m")
        y.appendLine("    # No ports section: the proxy is not reachable from the host or the LAN.")
        y.appendLine()
        y.appendLine("  # Harness installer: ephemeral, no project volumes, with a dedicated proxy")
        y.appendLine("  # that only allows the install domains. The agent is not on its network.")
        y.appendLine("  installer:")
        y.appendLine("    profiles: [install]")
        y.appendLine("    image: ${q(Volumes.agentImage(p.name))}")
        y.appendLine("    user: \"0:0\"")
        y.appendLine("    networks: [install]")
        y.appendLine("    depends_on: [proxy-install]")
        y.appendLine("    volumes: [\"harness:/opt/harness\"]")
        y.appendLine("    environment:")
        for (k in listOf("HTTPS_PROXY", "HTTP_PROXY", "https_proxy", "http_proxy")) y.appendLine("      $k: \"http://proxy-install:3128\"")
        y.appendLine("      NPM_CONFIG_PROXY: \"http://proxy-install:3128\"")
        y.appendLine("      NPM_CONFIG_HTTPS_PROXY: \"http://proxy-install:3128\"")
        y.appendLine("      NPM_CONFIG_UPDATE_NOTIFIER: \"false\"")
        p.mirror.url?.let {
            if (h?.install?.method == mia.harness.InstallMethod.Npm) y.appendLine("      NPM_CONFIG_REGISTRY: ${q(it)}")
            if (h?.install?.method == mia.harness.InstallMethod.Pip) y.appendLine("      PIP_INDEX_URL: ${q(it)}")
        }
        y.appendLine("    cap_drop: [ALL]")
        y.appendLine("    cap_add: [CHOWN, DAC_OVERRIDE, FOWNER]")
        y.appendLine("    security_opt: [\"no-new-privileges:true\"]")
        y.appendLine("    entrypoint: [\"/bin/sh\", \"-c\"]")
        y.appendLine()
        y.appendLine("  proxy-install:")
        y.appendLine("    profiles: [install]")
        y.appendLine("    image: \"mia-proxy:latest\"")
        y.appendLine("    build: { context: ./proxy }")
        y.appendLine("    networks: [install, egress]")
        y.appendLine("    volumes:")
        y.appendLine("      - \"./proxy/squid-install.conf:/etc/squid/squid.conf:ro\"")
        y.appendLine("      - \"./proxy/install-domains.txt:/etc/squid/install-domains.txt:ro\"")
        y.appendLine("    cap_drop: [ALL]")
        y.appendLine("    cap_add: [SETUID, SETGID, CHOWN, DAC_OVERRIDE]")
        y.appendLine("    security_opt: [\"no-new-privileges:true\"]")
        y.appendLine("    mem_limit: 256m")
        y.appendLine()
        y.appendLine("networks:")
        y.appendLine("  sandbox: { internal: true }")
        y.appendLine("  install: { internal: true }")
        y.appendLine("  egress: {}")
        y.appendLine()
        y.appendLine("volumes:")
        for ((key, v) in vol) {
            val (name, external) = v
            y.appendLine("  $key: { name: ${q(name)}${if (external) ", external: true" else ""} }")
        }
        return y.toString()
    }

    private fun squidConf(mode: NetworkMode, domainsFile: String): String {
        val rules = when (mode) {
            NetworkMode.Allowlist -> """
                acl allowed_domains dstdomain -n "$domainsFile"
                acl SSL_ports port 443
                acl CONNECT method CONNECT
                http_access deny !sandbox_net
                http_access deny !CONNECT
                http_access deny CONNECT !SSL_ports
                http_access allow CONNECT allowed_domains
                http_access deny all
            """.trimIndent()
            NetworkMode.OpenLogged -> """
                # OPEN WITH LOGGING mode: every HTTP/HTTPS destination is allowed and logged.
                http_access deny !sandbox_net
                http_access allow sandbox_net
                http_access deny all
            """.trimIndent()
        }
        return """
            |# Generated by Mia. Egress proxy: the only way to the Internet from the internal network.
            |http_port 3128
            |acl sandbox_net src 10.0.0.0/8 172.16.0.0/12 192.168.0.0/16
            |$rules
            |cache deny all
            |forwarded_for delete
            |via off
            |logformat mia %{%Y-%m-%dT%H:%M:%S}tl %>a %Ss/%>Hs %rm %ru %<st
            |access_log daemon:/var/log/squid/access.log mia
            |cache_log /var/log/squid/cache.log
            |logfile_rotate 0
            |pid_filename /run/squid/squid.pid
            |cache_effective_user proxy
            |shutdown_lifetime 1 seconds
            |pinger_enable off
        """.trimMargin() + "\n"
    }

    private fun domainsFile(title: String, domains: List<String>) = buildString {
        appendLine("# $title")
        appendLine("# Generated by Mia: every entry is a possible channel for data to leave.")
        domains.forEach { appendLine(it) }
        // Squid does not accept an empty dstdomain file: a reserved domain that never resolves
        if (domains.isEmpty()) appendLine("no-domain.invalid")
    }

    private fun verifyScript(p: Project): String {
        val h = p.harness?.let { harnesses.get(it.name).descriptor }
        val probeAllowed = runtimeDomains(p).firstOrNull { !it.startsWith(".") } ?: runtimeDomains(p).firstOrNull()?.drop(1)
        val installOnly = installDomains(p).filter { d -> runtimeDomains(p).none { it == d || it == ".$d" } }.firstOrNull()?.trimStart('.')
        return javaClass.getResource("/templates/verify-sandbox.sh")!!.readText()
            .replace("@@MODE@@", if (p.network.mode == NetworkMode.Allowlist) "allowlist" else "open-logged")
            .replace("@@UID@@", p.agentUid.toString())
            .replace("@@PROBE_ALLOWED@@", probeAllowed.orEmpty())
            .replace("@@PROBE_INSTALL_ONLY@@", installOnly.orEmpty())
            // only an installed harness is on the PATH; a missing one is reported by the session, not as a sandbox failure
            .replace("@@HARNESS_BIN@@", if (p.harness?.version != null) h?.command.orEmpty() else "")
            .replace("@@POLICY_FILES@@", h?.policy?.joinToString(" ") { it.target }.orEmpty())
            .replace("@@AGENT_PATHS@@", p.folders.joinToString(" ") { it.agent })
    }

    companion object {
        val PROXY_DOCKERFILE = """
            # Generated by Mia: Squid proxy shared by projects (configuration mounted read-only).
            FROM debian:bookworm-slim
            RUN apt-get update \
             && apt-get install -y --no-install-recommends squid ca-certificates \
             && rm -rf /var/lib/apt/lists/* \
             && mkdir -p /run/squid /var/log/squid \
             && chown proxy:proxy /run/squid /var/log/squid
            CMD ["sh", "-c", "chown proxy:proxy /var/log/squid && exec squid -N -d 1 -f /etc/squid/squid.conf"]
        """.trimIndent() + "\n"

        /** Safe YAML string: a JSON string is valid YAML. */
        fun q(s: String): String = jsonString(s)

        fun jsonString(s: String): String = buildString {
            append('"')
            for (c in s) when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
            append('"')
        }

        fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
    }
}

/** Names of volumes, images and compose projects: a single source of truth. */
object Volumes {
    fun composeProject(project: String) = "mia-$project"
    fun agentImage(project: String) = "mia-$project-agent:latest"
    fun folder(project: String, folder: String) = "mia-$project-f-$folder"
    fun proxyLog(project: String) = "mia-$project-proxylog"
    fun harnessState(harness: String) = "mia-hstate-$harness"
}
