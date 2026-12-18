package mia

import mia.core.MiaException
import mia.core.MiaHome
import mia.core.Os
import mia.core.Proc
import mia.docker.Compose
import mia.docker.Docker
import mia.docker.SyncHelper
import mia.gen.Generator
import mia.gen.Volumes
import mia.harness.Domains
import mia.harness.HarnessDescriptor
import mia.harness.HarnessRegistry
import mia.harness.HarnessStore
import mia.harness.Installer
import mia.harness.LatestInfo
import mia.harness.Versions
import mia.network.DomainStat
import mia.network.ProxyLog
import mia.project.FolderBinding
import mia.project.HarnessRef
import mia.project.Mirror
import mia.project.NetworkMode
import mia.project.Project
import mia.project.ProjectStore
import mia.project.ProjectPaths
import mia.stack.StackRegistry
import mia.sync.AgentFolder
import mia.sync.DockerAgentFolder
import mia.desktop.DesktopAgentFolder
import mia.desktop.DesktopSetup
import mia.project.DesktopConfig
import mia.project.Isolation
import mia.sync.CommitDecision
import mia.sync.FileDecision
import mia.sync.InConflictChoice
import mia.sync.PreparedSyncIn
import mia.sync.PreparedSyncOut
import mia.sync.Progress
import mia.sync.SyncIn
import mia.sync.SyncOut
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Mia services used by the TUI and the direct commands. No dependency on the terminal. */
class Mia(
    val home: MiaHome = MiaHome.default(),
    /** GitHub Packages credentials for the gateways, read from the user's gradle.properties at session start. */
    val packagesCredentials: mia.packages.PackagesCredentials = mia.packages.PackagesCredentials(),
) {
    val store = ProjectStore(home)
    val locks = mia.project.ProjectLocks { home.projectDir(it) }

    /**
     * One review at a time per project, separate from the session lock: a review can run while the agent works (the
     * session is held by the Mia waiting for the harness), but two reviews would apply against the same base.
     */
    val reviewLocks = mia.project.ProjectLocks("review") { home.projectDir(it) }
    val harnesses = HarnessRegistry(home)
    val global get() = store.loadGlobal()
    val helper by lazy { SyncHelper(home) }
    val generator get() = Generator(harnesses, global)
    val harnessStore get() = HarnessStore(helper, global.harnessVolume)

    init {
        runCatching { moveHarnessVersionsToGlobal() }
    }

    fun paths(p: Project) = store.paths(p.name)
    fun compose(p: Project) = Compose(p.name, paths(p))

    // ------------------------------------------------------------------ projects

    fun save(p: Project): List<String> {
        store.save(p)
        return regen(p)
    }

    fun regen(p: Project): List<String> = generator.write(p, paths(p)).also {
        // compose refers to the gateway's secret file: it must exist (empty outside a session)
        val secret = paths(p).githubPackagesSecret
        if (p.githubPackages.enabled && !secret.exists()) runCatching { packagesCredentials.write(null, secret) }
    }

    fun validateFolder(f: FolderBinding): List<String> {
        val warn = ArrayList<String>()
        val dir = File(f.host)
        if (!dir.isDirectory) throw MiaException("The folder ${f.host} does not exist.")
        if (f.git == mia.project.GitMode.In && !File(dir, ".git").exists()) warn += "${f.host} is not a git repository: the agent's commits cannot come back as commits."
        if (File(dir, ".env").exists()) warn += "${f.host} contains .env: it is excluded from sync, but check there are no other secrets."
        if (Os.isWsl && Os.onWindowsDrive(f.host)) warn += windowsDriveWarning(f.host)
        return warn
    }

    fun detectStacks(folders: List<FolderBinding>) = StackRegistry.detect(folders.map { File(it.host) }.filter { it.isDirectory })

    fun isRunning(p: Project): Boolean = p.isolation == Isolation.Container && runCatching { compose(p).isRunning() }.getOrDefault(false)

    fun deleteProject(p: Project, removeVolumes: Boolean) {
        if (p.isolation == Isolation.WindowsUser) {
            if (removeVolumes) {
                desktopFolders(p).forEach { it.removeAgentCopy() }
                desktop.removeProjectDir(p)
            }
            store.delete(p.name)
            return
        }
        runCatching { compose(p).down() }
        if (removeVolumes) {
            p.folders.forEach { Docker.removeVolume(Volumes.folder(p.name, it.name)) }
            Docker.removeVolume(Volumes.proxyLog(p.name))
            Docker.removeVolume(Volumes.sessions(p.name))
            // per-project caches of earlier Mia versions; the shared mia-cache-* volumes stay
            generator.effectiveStacks(p).flatMap { it.first.caches.keys }.forEach { Docker.removeVolume(Volumes.legacyCache(p.name, it)) }
        }
        // no user data: always removed
        runCatching { Docker.removeVolume(Volumes.conf(p.name)) }
        runCatching { Docker.removeVolume(Volumes.tmp(p.name)) }
        runCatching { Docker.removeImage(Volumes.legacyAgentImage(p.name)) }
        store.delete(p.name)
        runCatching { pruneAgentImages() }
    }

    data class PurgeResult(val volumes: Int, val images: Int, val failed: List<String>)

    /**
     * Removes everything Mia keeps in Docker: containers and networks of every project and of the installer, every
     * Mia volume (working copies, conversations, logins, installed harnesses, caches, logs) and every Mia image.
     * Projects stay, but forget what the agent had: the next session copies the host folders afresh. Refused while
     * another Mia instance runs a session.
     */
    fun purgeAll(progress: Progress): PurgeResult {
        val projects = store.list()
        val busy = projects.filter { locks.holds(it.name) || locks.heldElsewhere(it.name) }
        if (busy.isNotEmpty()) throw MiaException("A session is open on ${busy.joinToString { it.name }}: finish it (or close that Mia) before the cleanup.")
        val failed = mutableListOf<String>()
        projects.forEach { p ->
            progress.step("Stopping ${p.name}…")
            if (runCatching { compose(p).down() }.getOrDefault(0) != 0) failed += "containers of ${p.name}"
        }
        if (File(installerPaths.generated, "compose.yaml").isFile) runCatching { Compose(installerName, installerPaths).down() }

        progress.step("Removing the volumes…")
        val known = projects.flatMap { p ->
            p.folders.map { Volumes.folder(p.name, it.name) } +
                listOf(Volumes.proxyLog(p.name), Volumes.sessions(p.name), Volumes.conf(p.name), Volumes.tmp(p.name))
        }.toSet() + global.harnessVolume
        val volumes = purgeTargets(Docker.volumes(), known)
        volumes.forEach { v -> if (!Docker.removeVolume(v).ok) failed += "volume $v" }

        progress.step("Removing the images…")
        val images = listOf(Volumes.AGENT_REPO, Generator.PROXY_REPO, SyncHelper.REPO).flatMap { Docker.imageTags(it) } +
            projects.map { Volumes.legacyAgentImage(it.name) }.filter { Docker.imageExists(it) }
        images.forEach { i -> if (!Docker.removeImage(i).ok) failed += "image $i" }
        helper.forget()

        // what Mia recorded about the volumes no longer holds: manifests, git bases, conversations
        projects.forEach { paths(it).state.deleteRecursively() }
        store.saveGlobal(global.copy(harnessVersions = emptyMap()))
        log(projects, "full cleanup: ${volumes.size} volumes and ${images.size} images removed" + if (failed.isEmpty()) "" else ", not removed: ${failed.joinToString()}")
        return PurgeResult(volumes.size - failed.count { it.startsWith("volume ") }, images.size - failed.count { it.startsWith("image ") }, failed)
    }

    private fun log(projects: List<Project>, message: String) = projects.forEach { log(it, message) }

    /**
     * Mia's volumes among [all] (name to labels): those it created (mia.* labels), those of its compose projects
     * (mia-*), and the [known] names of the current projects. A volume of someone else is never matched by name alone.
     */
    internal fun purgeTargets(all: List<Pair<String, String>>, known: Set<String>): List<String> =
        all.filter { (name, labels) ->
            val l = labels.split(',').map { it.trim() }
            name in known || (name.startsWith("mia-") && l.any { it.startsWith("mia.") || it.startsWith("com.docker.compose.project=mia-") })
        }.map { it.first }

    /** Removes the agent images no project uses any more (e.g. after a stack change or a deletion). */
    fun pruneAgentImages() {
        // the installer's images too: without them every harness installation would rebuild its image
        val installers = harnesses.all().map { installerProject(it.descriptor.name) }
        val used = (store.list() + installers).mapNotNull { runCatching { generator.agentImage(it) }.getOrNull() }.toSet()
        Docker.imageTags(Volumes.AGENT_REPO).filter { it !in used }.forEach { Docker.removeImage(it) }
        // proxy images of earlier Mia versions (including the old mia-proxy:latest)
        Docker.imageTags(Generator.PROXY_REPO).filter { it != Generator.PROXY_IMAGE }.forEach { Docker.removeImage(it) }
    }

    /** Builds the project's images only if their tag (a hash of the build context) does not exist yet. */
    private fun buildImages(p: Project, progress: Progress, compose: Compose = compose(p)) {
        val images = mapOf("agent" to generator.agentImage(p), "proxy" to Generator.PROXY_IMAGE) +
            (if (p.githubPackages.enabled) mapOf(mia.packages.PackagesGateway.HOST to mia.packages.PackagesGateway.IMAGE) else emptyMap())
        val code = compose.buildMissing(images) { progress.step(it) }
        if (code != 0) throw MiaException("Image build failed (exit code $code). Check the output.")
    }

    /**
     * The login stays in the shared state volume of the harness, but its conversations live in the project's own
     * volume: the helper turns each [HarnessDescriptor.sessions] path into a link to it, archiving (root-only) what
     * was shared before.
     */
    private fun linkSessions(p: Project, h: HarnessDescriptor, progress: Progress) {
        if (h.stateDir == null || h.sessions.isEmpty()) return
        val vol = Volumes.sessions(p.name)
        Docker.createVolume(vol, mapOf("mia.project" to p.name))
        val r = SyncHelper.requireOk(
            helper.run(
                listOf(SyncHelper.Mount(Volumes.harnessState(h.name), "/state", false), SyncHelper.Mount(vol, "/sessions", false)),
                listOf("link-sessions", "/state", "/sessions", h.name, p.agentUid.toString(), p.agentGid.toString(), Generator.SESSIONS_DIR),
                SyncHelper.Privilege.Write,
                input = SyncHelper.nulList(h.sessions),
            ),
            "Separating the conversations of ${h.name}",
        )
        val archived = r.out.lines().filter { it.startsWith("archived ") }.map { it.removePrefix("archived ") }
        if (archived.isNotEmpty()) {
            progress.step("${h.name}: conversations shared with other projects (${archived.joinToString()}) moved to a root-only archive the agent cannot read")
        }
    }

    /** Creates (or empties) the agent's /tmp volume: scratch space starts clean at every session. */
    private fun clearTmp(p: Project) {
        val vol = Volumes.tmp(p.name)
        Docker.createVolume(vol, mapOf("mia.project" to p.name))
        SyncHelper.requireOk(
            helper.run(listOf(SyncHelper.volumeMount(vol, false)), listOf("clear-tmp", "/agent"), SyncHelper.Privilege.Write),
            "Emptying the agent's /tmp",
        )
    }

    /** Fills the project's configuration volume (read-only in the agent) from generated/conf. */
    private fun installConf(p: Project) {
        val vol = Volumes.conf(p.name)
        Docker.createVolume(vol, mapOf("mia.project" to p.name))
        SyncHelper.requireOk(
            helper.run(
                listOf(SyncHelper.hostMount(java.io.File(paths(p).generated, "conf"), true), SyncHelper.volumeMount(vol, false)),
                listOf("install-conf", "/host", "/agent"),
                SyncHelper.Privilege.Write,
            ),
            "Installing the project configuration",
        )
    }

    // ------------------------------------------------------------------ session

    private fun folders(p: Project): List<AgentFolder> {
        val stackEx = generator.effectiveStacks(p).flatMap { it.first.excludes }
        if (p.isolation == Isolation.WindowsUser) return desktopFolders(p, stackEx)
        return p.folders.map { DockerAgentFolder(p, it, helper, paths(p).work(it.name), stackEx) }
    }

    // ------------------------------------------------------------------ Windows desktop mode

    /** The agent's Windows user, its password and the root of the agent's copies. */
    val desktop: DesktopSetup get() = DesktopSetup(home, global.desktop)

    private fun desktopFolders(p: Project, stackEx: List<String> = generator.effectiveStacks(p).flatMap { it.first.excludes }): List<DesktopAgentFolder> {
        if (!Os.isWindows) throw MiaException("Project ${p.name} uses a separate Windows user: it only runs on Windows.")
        val d = desktop
        val agent = d.runner()
        val host = d.hostRunner()
        return p.folders.map { DesktopAgentFolder(p, it, agent, host, d.agentDir(p, it), paths(p).work(it.name), stackEx) { d.prepareProject(p) } }
    }

    fun setDesktop(cfg: DesktopConfig) {
        store.saveGlobal(global.copy(desktop = cfg))
    }

    /**
     * Checks a desktop project before a session, running as the agent: it must not read the user's profile, Mia's
     * data or the project's host folders, and must be able to write its own folder.
     */
    fun verifyDesktop(p: Project): VerifyResult {
        val d = desktop
        val checks = ArrayList<Check>()
        fun check(ok: Boolean, good: String, bad: String, warnOnly: Boolean = false) {
            checks += Check(if (ok) "OK" else if (warnOnly) "WARN" else "FAIL", if (ok) good else bad)
        }
        d.prepareProject(p)
        val home = System.getProperty("user.home")
        val hostFolders = p.folders.map { it.host }
        val probe = runCatching { d.probe(listOf(home, this.home.root.path) + hostFolders) }.getOrElse { e ->
            checks += Check("FAIL", "Cannot run as ${d.config.user}: ${e.message}")
            return VerifyResult(checks, 0, 0, 1, "")
        }
        val expected = d.agentAccount.substringAfter('\\')
        check(probe.user?.substringAfter('\\').equals(expected, ignoreCase = true), "The helper runs as ${probe.user}", "The helper runs as ${probe.user}, not as ${d.agentAccount}")
        check(!probe.rootWritable, "${d.config.user} cannot change ${d.root} (Mia's helper is safe)", "${d.config.user} can write ${d.root}: fix its permissions or remove it and let Mia recreate it")
        check(home !in probe.readable, "${d.config.user} cannot read your profile", "${d.config.user} can read your profile $home")
        check(this.home.root.path !in probe.readable, "${d.config.user} cannot read Mia's data", "${d.config.user} can read ${this.home.root}")
        for (h in hostFolders) {
            check(h !in probe.readable, "${d.config.user} cannot read $h", "${d.config.user} can read the host folder $h: remove the access of Users/Authenticated Users, e.g. icacls \"$h\" /inheritance:d /remove:g *S-1-5-11 *S-1-5-32-545")
        }
        val own = runCatching { d.runner().run("probe", d.projectDir(p).path).text.lineSequence().any { it.startsWith("writable\t") } }.getOrDefault(false)
        check(own, "${d.config.user} can write ${d.projectDir(p)}", "${d.config.user} cannot write ${d.projectDir(p)}")
        d.pathWritableByAll().forEach { checks += Check("WARN", "$it is on the PATH and every user can write it: the agent could leave programs there that you then run") }
        return VerifyResult(checks, checks.count { it.level == "OK" }, checks.count { it.level == "WARN" }, checks.count { it.level == "FAIL" }, "")
    }

    private fun desktopDoctor(): List<DoctorItem> {
        val d = desktop
        val out = ArrayList<DoctorItem>()
        // nothing to report while desktop mode is not in use
        if (!d.hasPassword && store.list().none { it.isolation == Isolation.WindowsUser }) return out
        val seclogon = d.secondaryLogonRunning()
        out += DoctorItem(seclogon, when (seclogon) {
            true -> "Secondary Logon service running (needed to run the helper as ${d.config.user})"
            false -> "Secondary Logon service (seclogon) not running: desktop mode cannot run the helper as ${d.config.user}"
            null -> "Cannot check the Secondary Logon service"
        })
        if (!d.hasPassword) {
            out += DoctorItem(null, "Desktop mode: the password of ${d.config.user} is not saved (Agent user on the Diagnostics screen)")
            return out
        }
        val probe = runCatching { d.probe(listOf(System.getProperty("user.home"), home.root.path)) }
        probe.onFailure { out += DoctorItem(false, "Desktop mode: cannot run as ${d.config.user}: ${it.message}") }
        probe.onSuccess { r ->
            out += DoctorItem(true, "Desktop mode: the helper runs as ${r.user}")
            out += DoctorItem(r.readable.isEmpty(), if (r.readable.isEmpty()) "${d.config.user} cannot read your profile or Mia's data" else "${d.config.user} can read: ${r.readable.joinToString()}")
            out += DoctorItem(!r.rootWritable, if (r.rootWritable) "${d.config.user} can write ${d.root}" else "${d.config.user} cannot change ${d.root}")
        }
        d.pathWritableByAll().forEach { out += DoctorItem(null, "$it is on the PATH and every user can write it") }
        return out
    }

    fun prepareSyncIn(p: Project, progress: Progress): List<PreparedSyncIn> {
        val sync = SyncIn(paths(p))
        return folders(p).map { sync.prepare(it, progress) }
    }

    fun applySyncIn(p: Project, prepared: List<PreparedSyncIn>, choices: Map<String, Map<String, InConflictChoice>>, progress: Progress): List<SyncIn.Result> {
        val sync = SyncIn(paths(p))
        // the agent's repository changes: the previous conversation no longer matches it
        forgetConversation(p)
        return prepared.map { sync.apply(it, choices[it.folder.folder.name].orEmpty(), progress) }.also {
            log(p, "sync in: " + it.joinToString { r -> "${r.copied} copied, ${r.deleted} deleted, ${r.pending} pending" })
        }
    }

    /** Builds and starts the containers, then verifies the sandbox. */
    fun up(p: Project, progress: Progress): VerifyResult {
        regen(p)
        preparePackages(p)
        harnessStore.ensure()
        p.harness?.let { h ->
            val d = harnesses.get(h.name).descriptor
            d.stateDir?.let { Docker.createVolume(Volumes.harnessState(h.name), mapOf("mia.harness" to h.name)) }
            linkSessions(p, d, progress)
        }
        p.folders.forEach { Docker.createVolume(Volumes.folder(p.name, it.name), mapOf("mia.project" to p.name)) }
        generator.cacheVolumeNames(p).forEach { Docker.createVolume(it, mapOf("mia.kind" to "cache")) }
        installConf(p)
        clearTmp(p)
        progress.step("Checking the images…")
        buildImages(p, progress)
        progress.step("Starting the containers…")
        val code = compose(p).up { progress.step(it) }
        if (code != 0) throw MiaException("docker compose up failed (exit code $code). Check the output.")
        runCatching { pruneAgentImages() }
        progress.step("Verifying the sandbox…")
        return verify(p)
    }

    /** Whether the project's harness can run: checked before a session starts. */
    sealed interface HarnessStatus {
        data object NoHarness : HarnessStatus
        data class Ready(val name: String, val version: String) : HarnessStatus

        /** The project has a harness but no version was ever installed for it. */
        data class NotInstalled(val name: String) : HarnessStatus

        /** The project refers to a version that is not in the harness volume (removed, or another Docker host). */
        data class Missing(val name: String, val version: String) : HarnessStatus
    }

    fun harnessStatus(p: Project): HarnessStatus {
        val h = generator.resolveHarness(p).harness ?: return HarnessStatus.NoHarness
        val v = h.version ?: return HarnessStatus.NotInstalled(h.name)
        return if (v in harnessStore.versionsOf(h.name)) HarnessStatus.Ready(h.name, v) else HarnessStatus.Missing(h.name, v)
    }

    /** The harness command; [resume] continues the last conversation in the working folder. */
    fun harnessCommand(p: Project, resume: Boolean = false): List<String> {
        val h = generator.resolveHarness(p).harness ?: return listOf("bash")
        if (h.version == null) throw MiaException("Harness ${h.name} is not installed: install it from Harnesses on the home screen.")
        val d = harnesses.get(h.name).descriptor
        if (!d.interactive) throw MiaException("${d.title} has no terminal interface: open the shell and run ${d.command} there (see the harness notes).")
        return listOf(d.command) + d.args + (if (resume) d.resumeArgs else emptyList())
    }

    // ------------------------------------------------------------------ conversation

    /*
     * The agent's memory (the harness conversation) and its repository must agree. A conversation can be continued
     * only if nothing was synced into the agent since it started: the file records the harness of the last
     * conversation opened, and every sync in forgets it.
     */
    private fun conversationFile(p: Project) = File(paths(p).state, "conversation.txt")

    /** Harness whose conversation the agent's repository still matches, or null. */
    fun lastConversation(p: Project): String? =
        runCatching { conversationFile(p).readText().trim() }.getOrNull()?.ifEmpty { null }

    fun rememberConversation(p: Project, harness: String) {
        conversationFile(p).apply { parentFile.mkdirs() }.writeText(harness + "\n")
    }

    fun forgetConversation(p: Project) { conversationFile(p).delete() }

    /**
     * Whether a session with [harness] can continue the previous conversation: same harness and the agent's volumes
     * still there. A harness without [mia.harness.HarnessDescriptor.resumeArgs] opens as usual on the unchanged
     * repository, and the conversation is resumed from inside it.
     */
    fun canResume(p: Project, harness: String, volumeExists: (String) -> Boolean = Docker::volumeExists): Boolean {
        if (lastConversation(p) != harness) return false
        return p.folders.isNotEmpty() && p.folders.all { volumeExists(Volumes.folder(p.name, it.name)) }
    }

    /** Hands the terminal over to the harness (or bash). Call it with the TUI closed. */
    fun runInteractive(p: Project, command: List<String>): Int {
        val workdir = p.folders.firstOrNull()?.agent ?: "/workspace"
        return compose(p).interactive("exec", "-w", workdir, *terminalEnv(System.getenv()).toTypedArray(), "agent", *command.toTypedArray())
    }

    /**
     * The host terminal's capabilities, which docker exec does not pass on: without them the harness sees TERM=xterm
     * and draws with a reduced palette. Only plain names are passed.
     */
    internal fun terminalEnv(env: Map<String, String>): List<String> =
        listOf("TERM", "COLORTERM", "TERM_PROGRAM").mapNotNull { k ->
            env[k]?.takeIf { Regex("^[A-Za-z0-9._+-]{1,64}$").matches(it) }?.let { "-e" to "$k=$it" }
        }.flatMap { listOf(it.first, it.second) }

    fun prepareSyncOut(p: Project, progress: Progress): List<PreparedSyncOut> {
        val stackSensitive = generator.effectiveStacks(p).flatMap { it.first.sensitive }
        return folders(p).map { f ->
            SyncOut(paths(p)).apply { this.stackSensitive = stackSensitive }.prepare(f, progress)
        }
    }

    fun applySyncOut(
        p: Project,
        prepared: List<PreparedSyncOut>,
        commitDecisions: Map<String, CommitDecision>,
        fileDecisions: Map<String, Map<String, FileDecision>>,
        progress: Progress,
    ): List<SyncOut.Result> {
        val out = prepared.map { prep ->
            SyncOut(paths(p)).apply(prep, commitDecisions, fileDecisions[prep.folder.folder.name].orEmpty(), progress, modelCoAuthor(p)?.ident)
        }
        log(p, "sync out: " + out.joinToString { r ->
            "${r.commitOutcomes.values.count { it == mia.sync.CommitOutcome.Applied }} commits applied, ${r.filesApplied} files applied, ${r.filesDeferred} deferred"
        })
        return out
    }

    fun down(p: Project, progress: Progress = Progress {}) {
        if (p.isolation == Isolation.WindowsUser) return
        compose(p).down { progress.step(it) }
        packagesCredentials.clear(paths(p).githubPackagesSecret)
    }

    // ------------------------------------------------------------------ verification

    data class Check(val level: String, val message: String)
    data class VerifyResult(val checks: List<Check>, val ok: Int, val warn: Int, val fail: Int, val raw: String) {
        val passed: Boolean get() = fail == 0 && checks.isNotEmpty()
    }

    fun verify(p: Project): VerifyResult {
        val r = compose(p).execAgent("/usr/local/lib/mia/verify-sandbox.sh")
        val checks = ArrayList<Check>()
        val marks = ArrayList<String>()
        r.out.lineSequence().forEach { line ->
            val parts = line.split('|')
            when {
                parts.size >= 2 && parts[0] in setOf("OK", "FAIL", "WARN") -> checks += Check(parts[0], parts.drop(1).joinToString("|"))
                parts.size >= 2 && parts[0] == "MARK" -> marks += parts[1]
            }
        }
        if (p.network.mode == NetworkMode.OpenLogged && marks.isNotEmpty()) {
            Thread.sleep(1500) // Squid writes the log asynchronously
            val logged = proxyEntries(p).map { it.host }.toSet()
            for (m in marks) {
                checks += if (m in logged) Check("OK", "$m recorded in the proxy log") else Check("FAIL", "$m missing from the proxy log: the log is not reliable")
            }
        }
        if (checks.isEmpty()) checks += Check("FAIL", "Verification did not run: ${r.err.ifBlank { r.out }.trim().take(500)}")
        return VerifyResult(checks, checks.count { it.level == "OK" }, checks.count { it.level == "WARN" }, checks.count { it.level == "FAIL" }, r.out)
    }

    // ------------------------------------------------------------------ network

    fun proxyLogText(p: Project): String {
        val vol = Volumes.proxyLog(p.name)
        if (!Docker.volumeExists(vol)) return ""
        return helper.run(listOf(SyncHelper.Mount(vol, "/log", true)), listOf("cat", "/log/access.log"), SyncHelper.Privilege.Read).out
    }

    fun proxyEntries(p: Project) = ProxyLog.parse(proxyLogText(p))

    // ------------------------------------------------------------------ GitHub Packages gateway


    /**
     * Puts the GitHub Packages credentials where the project's gateway reads them (a compose secret), or empties
     * that file when the project lists no repositories. Compose needs the file to exist either way.
     */
    private fun preparePackages(p: Project) {
        val file = paths(p).githubPackagesSecret
        val g = p.githubPackages
        if (!g.enabled) {
            if (file.exists()) packagesCredentials.clear(file)
            return
        }
        mia.project.GitHubPackages.problems(g).firstOrNull()?.let { throw MiaException("GitHub Packages: $it.") }
        val (c, where) = packagesCredentials.read(g)
        if (c == null) throw MiaException("GitHub Packages: $where. The gateway needs them to download ${g.repos.joinToString()}.")
        packagesCredentials.write(c, file)
    }

    /** Doctor lines for the GitHub Packages credentials: found or not, and where (never the values). */
    fun packagesDoctor(): List<DoctorItem> {
        val using = store.list().filter { it.githubPackages.enabled }
        return using.map { p ->
            val (c, where) = packagesCredentials.read(p.githubPackages)
            DoctorItem(c != null, if (c != null) "GitHub Packages for ${p.name}: credentials found in $where" else "GitHub Packages for ${p.name}: $where")
        }
    }

    /** Checks the credentials of [p] against GitHub from the host. */
    fun testPackages(p: Project): String {
        val g = p.githubPackages
        val (c, where) = packagesCredentials.read(g)
        c ?: throw MiaException(where)
        return packagesCredentials.test(c, g.repos.first())
    }

    fun packagesLogText(p: Project): String {
        val vol = Volumes.packagesLog(p.name)
        if (!Docker.volumeExists(vol)) return ""
        return helper.run(listOf(SyncHelper.Mount(vol, "/log", true)), listOf("cat", "/log/access.log"), SyncHelper.Privilege.Read).out
    }

    fun domainReport(p: Project, since: LocalDateTime? = null): List<DomainStat> = ProxyLog.report(proxyEntries(p), since)

    fun allowlist(p: Project): List<String> = generator.runtimeDomains(p)

    fun setNetworkMode(p: Project, mode: NetworkMode): Project = update(p.copy(network = p.network.copy(mode = mode)), restartProxy = true)

    fun addDomain(p: Project, domain: String): Project {
        val d = Domains.require(domain.trim())
        return update(p.copy(network = p.network.copy(extraDomains = Domains.normalize(p.network.extraDomains + d))), restartProxy = true)
    }

    fun removeDomain(p: Project, domain: String): Project =
        update(p.copy(network = p.network.copy(extraDomains = p.network.extraDomains.filter { it != domain })), restartProxy = true)

    fun promote(p: Project, hosts: Collection<String>): Project {
        hosts.forEach { Domains.require(it) }
        return update(p.copy(network = p.network.copy(extraDomains = Domains.normalize(p.network.extraDomains + hosts))), restartProxy = true)
    }

    private fun update(p: Project, restartProxy: Boolean): Project {
        save(p)
        if (restartProxy && isRunning(p)) compose(p).restartProxy()
        return p
    }

    // ------------------------------------------------------------------ harness
    // Harnesses are global: installed once in the shared volume, with one active version each for every project.
    // The installer runs in its own context (~/.mia/installer), not in a project.

    /** Project name of the installer context: not a valid user project name, so it never collides with one. */
    private val installerName = "_installer"
    private val installerPaths get() = ProjectPaths(File(home.root, "installer"))

    /** The installer context for [name]: no folders, default toolchains, the harness mirror from the global config. */
    private fun installerProject(name: String) =
        Project(name = installerName, harness = HarnessRef(name, null), mirror = Mirror(global.harnessMirror))

    private fun installer(name: String, progress: Progress): Installer {
        val p = installerProject(name)
        generator.write(p, installerPaths)
        harnessStore.ensure()
        progress.step("Checking the images (needed by the installer)…")
        val compose = Compose(installerName, installerPaths)
        buildImages(p, progress, compose)
        return Installer(compose)
    }

    fun latestHarness(name: String, progress: Progress): LatestInfo =
        installer(name, progress).latest(harnesses.get(name).descriptor)

    /**
     * Active version of a harness, shared by every project; null if none was ever installed, or if it is older than
     * the descriptor's minVersion (the next installation then becomes the active one).
     */
    fun activeVersion(name: String): String? = global.harnessVersions[name]?.takeIf { v ->
        runCatching { supported(harnesses.get(name).descriptor, v) }.getOrDefault(true)
    }

    /**
     * Installs a version (the latest if null) in the shared volume. It becomes the active one when [activate] is set
     * or the harness had no active version yet.
     */
    fun installHarness(name: String, version: String?, activate: Boolean, progress: Progress): String {
        val d = harnesses.get(name).descriptor
        version?.let { requireSupported(d, it) }
        val inst = installer(name, progress)
        val v = version ?: inst.latest(d).version
        inst.install(d, v, progress)
        if (activate || activeVersion(name) == null) useHarness(name, v)
        return v
    }

    /** Makes [version] the active one for every project; it takes effect at each project's next session. */
    fun useHarness(name: String, version: String) {
        requireSupported(harnesses.get(name).descriptor, version)
        if (version !in harnessStore.versionsOf(name)) throw MiaException("$name $version is not installed.")
        store.saveGlobal(global.copy(harnessVersions = global.harnessVersions + (name to version)))
    }

    /** Models proposed for each family: the list built into Mia (resources/harnesses/models.txt). */
    val models = mia.harness.ModelCatalog()

    /** Declares the model [name] uses: added as Co-Authored-By to the commits imported from now on. */
    fun setHarnessModel(name: String, model: mia.harness.ModelRef) {
        val d = harnesses.get(name).descriptor
        if (d.ownCoAuthor) throw MiaException("${d.title} adds its own Co-Authored-By line: Mia adds none.")
        if (!mia.harness.ModelRef.valid(model.name, model.email)) throw MiaException("Invalid model '${model.ident}'.")
        store.saveGlobal(global.copy(harnessModels = global.harnessModels + (name to model)))
    }

    /** Families of models the agent of [p] can use: those of its harness, or all of them in desktop mode. */
    fun modelFamiliesOf(p: Project): List<String> = when {
        p.isolation == Isolation.WindowsUser -> models.families.keys.toList()
        else -> p.harness?.name?.let { h -> runCatching { harnesses.get(h).descriptor.modelFamilies }.getOrNull() }.orEmpty()
    }

    /**
     * Whether the commits of [p] must credit a declared model: always, except for a harness that adds its own line
     * (Claude Code) and for sessions with no harness (the shell: the commits are the user's).
     */
    fun modelRequired(p: Project): Boolean = when {
        p.isolation == Isolation.WindowsUser -> true
        else -> p.harness?.name?.let { h -> runCatching { !harnesses.get(h).descriptor.ownCoAuthor }.getOrDefault(false) } ?: false
    }

    /** Co-Authored-By for the commits of [p]: the project's model in desktop mode, else the one declared for its last harness. */
    fun modelCoAuthor(p: Project): mia.harness.ModelRef? {
        if (p.isolation == Isolation.WindowsUser) return p.model
        if (!modelRequired(p)) return null
        return global.harnessModels[p.harness!!.name]
    }

    /** Declares the model of [p]: for the project in desktop mode, for its harness otherwise (every project using it). */
    fun declareModel(p: Project, model: mia.harness.ModelRef): Project {
        if (p.isolation == Isolation.WindowsUser) {
            if (!mia.harness.ModelRef.valid(model.name, model.email)) throw MiaException("Invalid model '${model.ident}'.")
            return p.copy(model = model).also { store.save(it) }
        }
        setHarnessModel(p.harness?.name ?: throw MiaException("${p.name} has no harness to declare a model for."), model)
        return p
    }

    /** Company mirror (npm/PyPI) used to install harnesses; null for the public registries. */
    fun setHarnessMirror(url: String?) {
        val u = url?.trim()?.ifEmpty { null }
        if (u != null && !Regex("""^https?://[^\s"]+$""").matches(u)) throw MiaException("The mirror must be an http(s) URL.")
        store.saveGlobal(global.copy(harnessMirror = u))
    }

    private fun supported(d: HarnessDescriptor, version: String) = d.minVersion == null || Versions.compare(version, d.minVersion) >= 0

    private fun requireSupported(d: HarnessDescriptor, version: String) {
        if (!supported(d, version)) {
            throw MiaException("${d.title} $version is older than ${d.minVersion}, the first version this descriptor installs (the package changed): install the latest instead.")
        }
    }

    /** Installed version just before the active one. */
    fun previousVersion(name: String): String? {
        val d = harnesses.get(name).descriptor
        val vs = harnessStore.versionsOf(name).filter { supported(d, it) }
        val i = vs.indexOf(activeVersion(name))
        return if (i > 0) vs[i - 1] else null
    }

    fun removeHarnessVersion(name: String, version: String) {
        if (activeVersion(name) == version) throw MiaException("$name $version is the active version: switch to another one before removing it.")
        // a session started before a switch may still run an older version: it is in the project's conf
        val running = store.list().filter { locks.holds(it.name) || locks.heldElsewhere(it.name) }.filter {
            File(paths(it).generated, "conf/harness").takeIf { f -> f.isFile }?.readText()?.trim() == "$name/$version"
        }
        if (running.isNotEmpty()) throw MiaException("$name $version is in use by the session of ${running.joinToString { it.name }}: remove it when that session has finished.")
        harnessStore.remove(name, version)
    }

    /** Remembers the harness chosen for a session as the project's default for the next one. */
    fun rememberHarness(p: Project, name: String): Project {
        if (p.harness?.name == name && p.harness.version == null) return p
        val np = p.copy(harness = HarnessRef(name, null))
        store.save(np)
        return np
    }

    /**
     * Earlier Mia versions pinned the harness version in each project: it becomes the global active version (the
     * most recently saved project wins when they disagree) and the projects keep only the harness name.
     */
    private fun moveHarnessVersionsToGlobal() {
        val pinned = store.list().filter { it.harness?.version != null }
        if (pinned.isEmpty()) return
        val byAge = pinned.sortedByDescending { File(paths(it).dir, "project.yaml").lastModified() }
        val versions = global.harnessVersions.toMutableMap()
        byAge.forEach { p -> versions.putIfAbsent(p.harness!!.name, p.harness.version!!) }
        // installs used the project mirror: the most recent one becomes the harness mirror
        val mirror = global.harnessMirror ?: byAge.firstNotNullOfOrNull { it.mirror.url }
        store.saveGlobal(global.copy(harnessVersions = versions, harnessMirror = mirror))
        pinned.forEach { store.save(it.copy(harness = HarnessRef(it.harness!!.name, null))) }
    }

    // ------------------------------------------------------------------ host

    data class DoctorItem(val ok: Boolean?, val message: String)

    fun doctor(): List<DoctorItem> {
        val out = ArrayList<DoctorItem>()
        val (ok, ver) = Docker.available()
        out += DoctorItem(ok, if (ok) "Docker reachable (server $ver)" else "Docker not reachable: $ver" + if (Os.isWsl) wslDockerHint(File("/run/systemd/system").isDirectory) else "")
        if (Os.isWsl) out += wslItems(ok)
        val cv = Docker.composeVersion()
        out += DoctorItem(cv != null, if (cv != null) "docker compose $cv (${Docker.exe})" else "docker compose not available with ${Docker.exe}: install Docker Desktop or Compose v2, or point MIA_DOCKER at a suitable client")
        if (ok) {
            if (Docker.rootless()) out += DoctorItem(true, "Rootless Docker: even root in the containers maps to an unprivileged user")
            else if (Docker.userns()) out += DoctorItem(true, "userns-remap enabled")
            else out += DoctorItem(null, "Docker is not rootless: the mia user (UID 10001) is still unprivileged and has no account on the host")
        }
        if (!Os.isWindows) {
            val r = runCatching { Proc.run(listOf("getent", "passwd", "10001")) }.getOrNull()
            if (r != null && r.ok && r.out.isNotBlank()) out += DoctorItem(false, "UID 10001 exists on the host (${r.out.substringBefore(':')}): choose another agentUid in the project")
            else out += DoctorItem(true, "UID 10001 does not match any host user")
        }
        val git = runCatching { Proc.run(listOf("git", "--version")) }.getOrNull()
        out += DoctorItem(git?.ok == true, if (git?.ok == true) git.out.trim() else "git not found: it is needed to bring back the agent's commits")
        if (Os.isWindows) out += desktopDoctor()
        out += packagesDoctor()
        out += vscodeSettings()
        return out
    }

    /** WSL ("text" mode on Windows): WSL version, where Docker comes from, projects kept on Windows drives. */
    private fun wslItems(dockerOk: Boolean): List<DoctorItem> {
        val items = ArrayList<DoctorItem>()
        if (Os.isWsl1) {
            items += DoctorItem(false, "WSL 1: Docker Engine needs WSL 2. From Windows: wsl --set-version ${Os.wslDistro ?: "<distro>"} 2")
            return items
        }
        items += DoctorItem(true, "WSL 2" + (Os.wslDistro?.let { " (distro $it)" } ?: ""))
        if (dockerOk) {
            val os = runCatching { Proc.run(listOf(Docker.exe, "info", "--format", "{{.OperatingSystem}}"), timeoutSec = 30).out.trim() }.getOrDefault("")
            if (os.contains("Docker Desktop", ignoreCase = true)) {
                items += DoctorItem(null, "Docker comes from Docker Desktop's WSL integration. It works; Docker Engine installed in the distro does the same without Docker Desktop")
            }
        }
        for (p in store.list()) {
            val onWin = p.folders.filter { Os.onWindowsDrive(it.host) }
            if (onWin.isNotEmpty()) items += DoctorItem(null, "${p.name}: " + onWin.joinToString { it.host } + " on a Windows drive: syncs are slow; move the repository into the distro (e.g. ~/src)")
        }
        return items
    }

    private fun vscodeSettings(): List<DoctorItem> {
        val base = if (Os.isWindows) File(System.getenv("APPDATA") ?: return emptyList(), "Code/User/settings.json")
        else File(System.getProperty("user.home"), ".config/Code/User/settings.json")
        if (!base.isFile) return emptyList()
        val t = base.readText()
        val items = ArrayList<DoctorItem>()
        if (!Regex("\"dev\\.containers\\.copyGitConfig\"\\s*:\\s*false").containsMatchIn(t)) items += DoctorItem(null, "VS Code: set \"dev.containers.copyGitConfig\": false if you attach VS Code to the containers")
        if (!Regex("\"dev\\.containers\\.dockerCredentialHelper\"\\s*:\\s*false").containsMatchIn(t)) items += DoctorItem(null, "VS Code: set \"dev.containers.dockerCredentialHelper\": false")
        return items
    }

    // ------------------------------------------------------------------ log

    fun log(p: Project, message: String) {
        val dir = paths(p).sessions.apply { mkdirs() }
        val f = File(dir, LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM")) + ".log")
        f.appendText(LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME) + " " + message + "\n")
    }
}

/** A project folder on a Windows drive seen from WSL (/mnt/c/...). */
internal fun windowsDriveWarning(host: String): String =
    "$host is on a Windows drive: every sync reads its files through WSL's 9P bridge, which is slow with many files, " +
        "and file modes and line endings follow Windows. Keep the repository in the distro (e.g. ~/src/app) and open it " +
        "from Windows as \\\\wsl.localhost\\<distro>\\home\\<you>\\src\\app, or with VS Code's WSL extension."

/** How to start Docker Engine inside WSL, with or without systemd. */
internal fun wslDockerHint(systemd: Boolean): String =
    if (systemd) ". In WSL: sudo systemctl enable --now docker (and add yourself to the docker group: sudo usermod -aG docker \$USER, then reopen the shell)"
    else ". In WSL without systemd: sudo service docker start, or enable systemd (\"[boot]\" with \"systemd=true\" in /etc/wsl.conf, then wsl --shutdown from Windows)"
