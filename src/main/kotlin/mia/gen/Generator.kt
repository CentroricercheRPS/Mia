package mia.gen

import com.samskivert.mustache.Mustache
import mia.core.MiaException
import mia.harness.Domains
import mia.harness.HarnessRegistry
import mia.harness.Versions
import mia.packages.PackagesGateway
import mia.project.FolderBinding
import mia.project.GlobalConfig
import mia.project.Mirror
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

    /**
     * Effective stacks: the chosen ones plus the runtimes the harness and the stacks themselves need, ordered
     * so a stack comes after the runtimes it builds on (e.g. node before the browser).
     */
    fun effectiveStacks(p: Project): List<Pair<StackModule, String>> {
        val chosen = withHarnessRuntimes(p).toMutableList()
        val provided = chosen.flatMap { it.first.provides }.toMutableSet()
        for ((s, _) in chosen.toList()) for (need in s.needs) {
            if (need !in provided) {
                val n = StackRegistry.get(need) ?: throw MiaException("Stack ${s.name} needs '$need', which Mia cannot install.")
                chosen += n to n.defaultVersion
                provided += n.provides
            }
        }
        return chosen.sortedBy { it.first.needs.isNotEmpty() }
    }

    /**
     * Toolchains in the agent image: all of them, at the version the project needs (chosen, or required by the
     * harness) or else the default one. Projects on default versions all get the same image.
     */
    fun imageStacks(p: Project): List<Pair<StackModule, String>> {
        val wanted = effectiveStacks(p).associate { it.first.name to it.second }
        return StackRegistry.all.map { it to (wanted[it.name] ?: it.defaultVersion) }.sortedBy { it.first.needs.isNotEmpty() }
    }

    private fun withHarnessRuntimes(p: Project): List<Pair<StackModule, String>> {
        val chosen = stacksOf(p).toMutableList()
        val provided = chosen.flatMap { it.first.provides }.toMutableSet()
        val h = p.harness?.let { harnesses.get(it.name).descriptor }
        for ((req, min) in h?.runtimes.orEmpty()) {
            if (req !in provided) {
                val s = StackRegistry.get(req) ?: throw MiaException("Harness ${h!!.name} requires '$req', which Mia cannot install.")
                // the default version if it is new enough, otherwise the oldest one that is
                val v = s.versions.filter { min == null || (it.toIntOrNull() ?: 0) >= min }
                    .let { ok -> if (s.defaultVersion in ok) s.defaultVersion else ok.minByOrNull { it.toIntOrNull() ?: Int.MAX_VALUE } }
                    ?: throw MiaException("Harness ${h!!.name} requires $req $min or later, which Mia cannot install.")
                chosen += s to v
                provided += s.provides
            } else if (min != null) {
                val (s, v) = chosen.first { req in it.first.provides }
                if ((v.toIntOrNull() ?: Int.MAX_VALUE) < min) {
                    throw MiaException("Harness ${h!!.name} requires $req $min or later: the project uses ${s.title} $v. Choose a newer version in the stacks.")
                }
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
        val required = h.runtimes.map { it.first }
        val mirror = effectiveStacks(p).filter { it.first.name in required }.flatMap { it.first.domains(p.mirror) }
        return Domains.normalize(h.installDomains + mirror)
    }

    /**
     * The project with its harness at the globally active version (the project only remembers which harness). A
     * version older than the descriptor's minVersion counts as none: it belongs to a package the descriptor no longer
     * installs.
     */
    fun resolveHarness(p: Project): Project =
        p.harness?.let { h ->
            val min = runCatching { harnesses.get(h.name).descriptor.minVersion }.getOrNull()
            val v = (global.harnessVersions[h.name] ?: h.version)?.takeIf { min == null || Versions.compare(it, min) >= 0 }
            p.copy(harness = h.copy(version = v))
        } ?: p

    fun generate(project: Project): Output {
        val p = resolveHarness(project)
        val files = LinkedHashMap<String, String>()
        val stacks = effectiveStacks(p)
        val hEntry = p.harness?.let { harnesses.get(it.name) }

        // --- agent image: every toolchain, so all projects share one image; only a non-default version or UID
        // makes a variant. Everything specific to the project goes into conf/, copied into a read-only volume.
        val toolchains = imageStacks(p)
        files["agent/Dockerfile"] = dockerfile(p, toolchains)

        // --- project configuration (volume mia-<p>-conf, root-owned, mounted read-only at CONF_DIR).
        // Settings of every toolchain (proxy, mirror): the tools are all in the image, the allowlist decides
        // which registries they can reach.
        val configFiles = LinkedHashMap<String, String>()
        toolchains.forEach { (s, _) -> configFiles.putAll(s.configFiles(p.mirror, p.githubPackages)) }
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
        configFiles[VERIFY_SCRIPT] = verifyScript(p)
        configFiles.forEach { (path, content) -> files["conf$path"] = content }
        // the helper turns this into the harness-bin link (only for an installed version)
        files["conf/harness"] = p.harness?.takeIf { it.version != null }?.let { "${it.name}/${it.version}\n" }.orEmpty()

        // --- proxy
        files["proxy/Dockerfile"] = PROXY_DOCKERFILE
        files["proxy/squid.conf"] = squidConf(p.network.mode, "/etc/squid/allowed-domains.txt")
        files["proxy/allowed-domains.txt"] = domainsFile("Domains reachable by the agent (project ${p.name}).", runtimeDomains(p))
        files["proxy/squid-install.conf"] = squidConf(NetworkMode.Allowlist, "/etc/squid/install-domains.txt")
        files["proxy/install-domains.txt"] = domainsFile("Domains reachable ONLY by the harness installer.", installDomains(p))

        // --- GitHub Packages gateway (only when the project lists repositories)
        if (p.githubPackages.enabled) {
            files["packages/Dockerfile"] = PackagesGateway.DOCKERFILE
            files["packages/entrypoint.sh"] = PackagesGateway.ENTRYPOINT
            files["packages/nginx.conf"] = PackagesGateway.nginxConf(p.githubPackages)
        }

        files["compose.yaml"] = compose(p, stacks, imageTag(files))
        return Output(files)
    }

    /** Tag of the agent image: a hash of its build context, so projects with the same toolchain share it. */
    private fun imageTag(files: Map<String, String>): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        files.filterKeys { it.startsWith("agent/") }.toSortedMap().forEach { (k, v) ->
            md.update(k.toByteArray()); md.update(0); md.update(v.replace("\r\n", "\n").toByteArray()); md.update(0)
        }
        return Volumes.agentImage(md.digest().joinToString("") { "%02x".format(it) }.take(12))
    }

    /** The agent image this project uses (computed, nothing is written). */
    fun agentImage(p: Project): String = imageTag(generate(p).files)

    private fun cacheVolumes(p: Project, stacks: List<Pair<StackModule, String>> = effectiveStacks(p)): Map<String, String> =
        stacks.flatMap { it.first.caches.entries }.associate { it.key to it.value }

    /** Names of the shared cache volumes the project mounts. */
    fun cacheVolumeNames(p: Project): List<String> = cacheVolumes(p).keys.map { Volumes.cache(it, p.agentUid) }

    fun write(p: Project, paths: ProjectPaths): List<String> = generate(p).writeTo(paths.generated)

    // ------------------------------------------------------------------ pieces

    private fun denyReads(p: Project): List<String> {
        val patterns = (FolderBinding.DEFAULT_EXCLUDES + p.folders.flatMap { it.exclude })
            .filter { !it.endsWith("/") }
            .distinct()
        return patterns.map { "**/$it" }
    }

    private fun dockerfile(p: Project, stacks: List<Pair<StackModule, String>>): String {
        val home = "/home/mia"
        val known = harnesses.all().map { it.descriptor }
        val cacheDirs = stacks.flatMap { it.first.caches.values }.map { "$home/$it" }
        // state directories of every known harness: the external hstate volume starts empty and takes its
        // owner (mia) from the image directory it is mounted on
        val stateDirs = known.mapNotNull { it.stateDir }
        val miaDirs = (cacheDirs + stateDirs).distinct()
        // fixed paths read by tools and harnesses: links into the project's read-only configuration volume
        val links = (stacks.flatMap { it.first.configFiles(Mirror()).keys } + known.flatMap { d -> d.policy.map { it.target } } + VERIFY_SCRIPT)
            .distinct().sorted()
        // intermediate directories under home: owned by mia with the sticky bit, so mia cannot delete root-owned links
        val homeParents = (miaDirs + links.filter { it.startsWith("$home/") })
            .flatMap { parentsUnder(it, home) }
            .distinct()
            .filter { it !in miaDirs }
        val linkDirs = links.map { it.substringBeforeLast('/') }.filter { !it.startsWith("$home/") && it != home }
        val sb = StringBuilder()
        sb.appendLine("# Generated by Mia: the agent image with every toolchain, shared by all projects on the default versions. Do not edit.")
        stacks.flatMap { (s, v) -> s.stages(v) }.distinct().forEach { sb.appendLine(it) }
        sb.appendLine()
        sb.appendLine("FROM ubuntu:noble")
        sb.appendLine("ARG DEBIAN_FRONTEND=noninteractive")
        sb.appendLine("ENV LANG=C.UTF-8 LC_ALL=C.UTF-8")
        sb.appendLine("# --- base tools every development agent uses, whatever the stacks: shell, search, archives,")
        sb.appendLine("# a C toolchain (native modules, wheels), Python 3 for scripts, sqlite, editors")
        sb.appendLine("RUN apt-get update \\")
        sb.appendLine(" && apt-get install -y --no-install-recommends \\")
        BASE_PACKAGES.chunked(8).forEach { sb.appendLine("    ${it.joinToString(" ")} \\") }
        sb.appendLine(" && rm -rf /var/lib/apt/lists/* \\")
        sb.appendLine(" && ln -sf /usr/bin/fdfind /usr/local/bin/fd")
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
        sb.appendLine("# --- project configuration (stack settings, harness policy, verification script): root-owned links")
        sb.appendLine("# into $CONF_DIR, a read-only volume Mia fills for each project. The project's harness is reached")
        sb.appendLine("# through $CONF_DIR/harness-bin, a link to /opt/harness/<name>/<version>/bin.")
        val mkdirs = (miaDirs + homeParents + linkDirs + listOf("/workspace", "/opt/mia")).distinct().joinToString(" ") { shellQuote(it) }
        sb.appendLine("RUN mkdir -p $mkdirs \\")
        if (homeParents.isNotEmpty()) sb.appendLine(" && chown mia:mia ${homeParents.joinToString(" ") { shellQuote(it) }} && chmod 1755 ${homeParents.joinToString(" ") { shellQuote(it) }} \\")
        if (miaDirs.isNotEmpty()) sb.appendLine(" && chown mia:mia ${miaDirs.joinToString(" ") { shellQuote(it) }} \\")
        links.forEach { sb.appendLine(" && ln -sfn ${shellQuote("$CONF_DIR$it")} ${shellQuote(it)} \\") }
        sb.appendLine(" && ln -sfn $CONF_DIR/harness-bin /opt/mia/harness-bin \\")
        sb.appendLine(" && chmod 755 /workspace")
        sb.appendLine("ENV PATH=/opt/mia/harness-bin:\$PATH")
        sb.appendLine()
        sb.appendLine("USER mia")
        sb.appendLine("WORKDIR /workspace")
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
        env["TMPDIR"] = "/tmp"
        env["HTTPS_PROXY"] = "http://proxy:3128"
        env["HTTP_PROXY"] = "http://proxy:3128"
        env["https_proxy"] = "http://proxy:3128"
        env["http_proxy"] = "http://proxy:3128"
        env["NO_PROXY"] = "localhost,127.0.0.1,${PackagesGateway.HOST}"
        env["no_proxy"] = "localhost,127.0.0.1,${PackagesGateway.HOST}"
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

    private fun compose(p: Project, stacks: List<Pair<StackModule, String>>, image: String): String {
        val h = p.harness?.let { harnesses.get(it.name).descriptor }
        val vol = LinkedHashMap<String, Pair<String, Boolean>>() // key -> (real name, external)
        val agentMounts = ArrayList<String>()
        for (f in p.folders) {
            val key = "folder-${f.name}"
            vol[key] = Volumes.folder(p.name, f.name) to true
            agentMounts += "$key:${f.agent}"
        }
        // caches shared by every project (same UID): one download for all
        for ((suffix, path) in cacheVolumes(p, stacks)) {
            val key = "cache-$suffix"
            vol[key] = Volumes.cache(suffix, p.agentUid) to true
            agentMounts += "$key:/home/mia/$path"
        }
        vol["conf"] = Volumes.conf(p.name) to true
        agentMounts += "conf:$CONF_DIR:ro"
        // scratch space on disk (not RAM, not the container layer), emptied by Mia at every start
        vol["tmp"] = Volumes.tmp(p.name) to true
        agentMounts += "tmp:/tmp"
        vol["harness"] = global.harnessVolume to true
        agentMounts += "harness:/opt/harness:ro"
        if (h?.stateDir != null) {
            vol["hstate"] = Volumes.harnessState(h.name) to true
            agentMounts += "hstate:${h.stateDir}"
        }
        // conversations of this project: the links in the shared state point into this volume
        if (h?.stateDir != null && h.sessions.isNotEmpty()) {
            vol["sessions"] = Volumes.sessions(p.name) to true
            agentMounts += "sessions:$SESSIONS_DIR"
        }
        vol["proxylog"] = Volumes.proxyLog(p.name) to false
        val gateway = p.githubPackages.enabled
        if (gateway) vol["packageslog"] = Volumes.packagesLog(p.name) to false

        val y = StringBuilder()
        y.appendLine("# Generated by Mia for project ${p.name}. Do not edit: regenerate from the TUI.")
        y.appendLine("# The agent has no host mounts: it works on volumes populated by rsync when the session starts.")
        // no top-level "name:": the compose project name always comes from -p (compatible with Compose v2.1)
        y.appendLine("services:")
        y.appendLine("  agent:")
        y.appendLine("    build: { context: ./agent }")
        y.appendLine("    image: ${q(image)}")
        y.appendLine("    working_dir: ${q(p.folders.firstOrNull()?.agent ?: "/workspace")}")
        y.appendLine("    init: false")
        y.appendLine("    networks: [sandbox]")
        y.appendLine(if (gateway) "    depends_on: [proxy, ${PackagesGateway.HOST}]" else "    depends_on: [proxy]")
        y.appendLine("    volumes:")
        agentMounts.forEach { y.appendLine("      - ${q(it)}") }
        y.appendLine("    environment:")
        agentEnv(p, stacks).forEach { (k, v) -> y.appendLine("      $k: ${q(v)}") }
        y.appendLine("    cap_drop: [ALL]")
        y.appendLine("    security_opt: [\"no-new-privileges:true\"]")
        stacks.mapNotNull { it.first.shmSizeMb }.maxOrNull()?.let { y.appendLine("    shm_size: \"${it}m\"") }
        y.appendLine("    pids_limit: ${p.resources.pids}")
        y.appendLine("    mem_limit: ${p.resources.memoryGb}g")
        y.appendLine("    cpus: ${p.resources.cpus}")
        y.appendLine()
        y.appendLine("  proxy:")
        y.appendLine("    build: { context: ./proxy }")
        y.appendLine("    image: ${q(PROXY_IMAGE)}")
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
        if (gateway) packagesService(y)
        y.appendLine("  # Harness installer: ephemeral, no project volumes, with a dedicated proxy")
        y.appendLine("  # that only allows the install domains. The agent is not on its network.")
        y.appendLine("  installer:")
        y.appendLine("    profiles: [install]")
        y.appendLine("    image: ${q(image)}")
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
        y.appendLine("    image: ${q(PROXY_IMAGE)}")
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
        if (gateway) {
            // the credentials, read by Mia at session start; mounted in the gateway alone, never in the agent
            y.appendLine("secrets:")
            y.appendLine("  ${PackagesGateway.SECRET}: { file: \"../run/github-packages\" }")
            y.appendLine()
        }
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

    /**
     * GitHub Packages gateway: forwards read requests for the listed repositories adding the token, which reaches it
     * as a compose secret. Same hardening as the proxy, plus a read-only root and the host user (it reads the secret,
     * a file only the user can read).
     */
    private fun packagesService(y: StringBuilder) {
        val (uid, gid) = mia.core.Os.hostUidGid ?: (65534 to 65534)
        y.appendLine("  ${PackagesGateway.HOST}:")
        y.appendLine("    build: { context: ./packages }")
        y.appendLine("    image: ${q(PackagesGateway.IMAGE)}")
        y.appendLine("    networks: [sandbox, egress]")
        y.appendLine("    user: \"$uid:$gid\"")
        y.appendLine("    read_only: true")
        y.appendLine("    tmpfs: [\"/tmp\"]")
        y.appendLine("    volumes:")
        y.appendLine("      - \"./packages/nginx.conf:/etc/mia-packages/nginx.conf:ro\"")
        y.appendLine("      - \"./packages/entrypoint.sh:/etc/mia-packages/entrypoint.sh:ro\"")
        y.appendLine("      - \"packageslog:${PackagesGateway.LOG_DIR}\"")
        y.appendLine("    secrets: [${PackagesGateway.SECRET}]")
        y.appendLine("    cap_drop: [ALL]")
        y.appendLine("    security_opt: [\"no-new-privileges:true\"]")
        y.appendLine("    mem_limit: 64m")
        y.appendLine("    # No ports section: only the agent, on the sandbox network, reaches it.")
        y.appendLine()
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
            .replace("@@PACKAGES_REPO@@", p.githubPackages.repos.firstOrNull { mia.project.GitHubPackages.validRepo(it) }.orEmpty())
    }

    companion object {
        /** Where the project's configuration volume is mounted (read-only) in the agent. */
        const val CONF_DIR = "/etc/mia/conf"
        const val VERIFY_SCRIPT = "/usr/local/lib/mia/verify-sandbox.sh"

        /** Where the project's conversation volume is mounted; the links in the shared harness state point here. */
        const val SESSIONS_DIR = "/home/mia/.mia-sessions"

        /** Ubuntu packages always in the agent image. */
        val BASE_PACKAGES = listOf(
            // shell and system
            "bash-completion", "ca-certificates", "less", "procps", "psmisc", "lsof", "file", "tini",
            // network clients (through the proxy)
            "curl", "wget",
            // version control and text
            "git", "git-lfs", "patch", "diffutils", "ripgrep", "fd-find", "jq", "tree", "nano", "vim-tiny",
            // archives
            "unzip", "zip", "xz-utils", "bzip2", "zstd",
            // C toolchain, for native modules and wheels
            "build-essential", "pkg-config",
            // Python 3 for scripts and tools (the python stack adds pip's domains, caches and uv)
            "python3", "python3-venv", "python3-pip", "python-is-python3",
            // data and linting
            "sqlite3", "shellcheck",
        )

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

        const val PROXY_REPO = "mia-proxy"

        /** Proxy image, named by the hash of its Dockerfile (the configuration is mounted, not copied). */
        val PROXY_IMAGE: String = "$PROXY_REPO:" + java.security.MessageDigest.getInstance("SHA-256")
            .digest(PROXY_DOCKERFILE.toByteArray()).joinToString("") { "%02x".format(it) }.take(12)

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
    const val AGENT_REPO = "mia-agent"
    const val DEFAULT_UID = 10001

    fun composeProject(project: String) = "mia-$project"

    /** Agent image, named by the hash of its build context: shared by projects with the same toolchain. */
    fun agentImage(hash: String) = "$AGENT_REPO:$hash"

    /** Image name used before images were shared (removed with the project). */
    fun legacyAgentImage(project: String) = "mia-$project-agent:latest"

    /** Stack cache shared by every project; the UID is in the name because files belong to that user. */
    fun cache(suffix: String, uid: Int) = if (uid == DEFAULT_UID) "mia-cache-$suffix" else "mia-cache-u$uid-$suffix"

    /** Per-project caches used before caches were shared (removed with the project). */
    fun legacyCache(project: String, suffix: String) = "mia-$project-cache-$suffix"

    /** Project configuration (policies, stack settings, verification script), read-only in the agent. */
    fun conf(project: String) = "mia-$project-conf"

    /** The agent's /tmp: on disk, emptied at every start. */
    fun tmp(project: String) = "mia-$project-tmp"
    fun folder(project: String, folder: String) = "mia-$project-f-$folder"
    fun proxyLog(project: String) = "mia-$project-proxylog"
    fun packagesLog(project: String) = "mia-$project-packageslog"
    fun harnessState(harness: String) = "mia-hstate-$harness"

    /** Conversations of every harness used by the project (reached through links in the shared state). */
    fun sessions(project: String) = "mia-$project-sessions"
}
