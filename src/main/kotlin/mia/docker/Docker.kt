package mia.docker

import mia.core.MiaException
import mia.core.MiaHome
import mia.core.Os
import mia.core.Proc
import mia.core.ProcResult
import mia.gen.Volumes
import mia.project.ProjectPaths
import java.io.File
import java.security.MessageDigest

object Docker {
    /**
     * docker executable: MIA_DOCKER if set; otherwise, on Windows, Docker Desktop's one when the docker in the PATH
     * lacks "docker compose" (e.g. an old client installed by Chocolatey).
     */
    val exe: String by lazy {
        System.getenv("MIA_DOCKER")?.takeIf { it.isNotBlank() } ?: run {
            val programFiles = System.getenv("ProgramFiles") ?: "C:\\Program Files"
            val desktop = java.io.File(programFiles, "Docker\\Docker\\resources\\bin\\docker.exe")
            val pathHasCompose = runCatching { Proc.run(listOf("docker", "compose", "version"), timeoutSec = 30).ok }.getOrDefault(false)
            if (Os.isWindows && !pathHasCompose && desktop.isFile) desktop.path else "docker"
        }
    }

    fun composeVersion(): String? = runCatching { Proc.run(listOf(exe, "compose", "version", "--short"), timeoutSec = 30) }.getOrNull()?.takeIf { it.ok }?.out?.trim()

    fun available(): Pair<Boolean, String> {
        val r = runCatching { Proc.run(listOf(Docker.exe, "version", "--format", "{{.Server.Version}}"), timeoutSec = 30) }
            .getOrElse { return false to (it.message ?: "docker not found") }
        return if (r.ok) true to r.out.trim() else false to r.err.trim().lineSequence().firstOrNull().orEmpty()
    }

    fun volumeExists(name: String): Boolean = Proc.run(listOf(Docker.exe, "volume", "inspect", name), timeoutSec = 60).ok

    fun createVolume(name: String, labels: Map<String, String> = emptyMap()) {
        if (volumeExists(name)) return
        val cmd = mutableListOf(Docker.exe, "volume", "create")
        labels.forEach { (k, v) -> cmd += listOf("--label", "$k=$v") }
        cmd += name
        Proc.run(cmd, timeoutSec = 60).orThrow("Creating volume $name")
    }

    fun removeVolume(name: String): ProcResult = Proc.run(listOf(Docker.exe, "volume", "rm", name), timeoutSec = 120)

    /** Every local volume: name to its labels as docker prints them ("k=v,k2=v2"). */
    fun volumes(): List<Pair<String, String>> =
        Proc.run(listOf(Docker.exe, "volume", "ls", "--format", "{{.Name}}\t{{.Labels}}"), timeoutSec = 60).orThrow("Listing the volumes")
            .out.lines().filter { it.isNotBlank() }.map { it.substringBefore('\t').trim() to it.substringAfter('\t', "").trim() }

    /** Tags ("repo:tag") of the local images of a repository. */
    fun imageTags(repository: String): List<String> =
        Proc.run(listOf(Docker.exe, "images", "--format", "{{.Repository}}:{{.Tag}}", repository), timeoutSec = 60)
            .out.lines().map { it.trim() }.filter { it.startsWith("$repository:") && !it.endsWith(":<none>") }

    fun imageExists(tag: String): Boolean = Proc.run(listOf(Docker.exe, "image", "inspect", tag), timeoutSec = 60).ok

    /** Removes an image tag; fails harmlessly (ignored) when a container still uses it. */
    fun removeImage(tag: String): ProcResult = Proc.run(listOf(Docker.exe, "rmi", tag), timeoutSec = 120)

    fun rootless(): Boolean =
        Proc.run(listOf(Docker.exe, "info", "--format", "{{json .SecurityOptions}}"), timeoutSec = 30).out.contains("rootless")

    fun userns(): Boolean =
        Proc.run(listOf(Docker.exe, "info", "--format", "{{json .SecurityOptions}}"), timeoutSec = 30).out.contains("userns")
}

/** docker compose on a project's generated configuration. */
class Compose(private val project: String, private val paths: ProjectPaths) {
    private val file: File get() = File(paths.generated, "compose.yaml")

    fun base(): List<String> = listOf(Docker.exe, "compose", "-f", file.path, "-p", Volumes.composeProject(project))

    fun run(vararg args: String, timeoutSec: Long = 3600): ProcResult = Proc.run(base() + args, timeoutSec = timeoutSec)

    fun stream(vararg args: String, onLine: (String) -> Unit): Int = Proc.stream(base() + args, onLine = onLine)

    fun interactive(vararg args: String): Int = Proc.interactive(base() + args)

    fun isRunning(): Boolean {
        if (!file.isFile) return false
        val r = run("ps", "--status", "running", "-q", "agent", timeoutSec = 30)
        return r.ok && r.out.isNotBlank()
    }

    /**
     * Builds the images (service to tag) that are not there yet. Tags are hashes of the build context, so an
     * existing tag is already up to date: no build at every start.
     */
    fun buildMissing(images: Map<String, String>, onLine: (String) -> Unit): Int {
        val missing = images.filterValues { !Docker.imageExists(it) }.keys
        if (missing.isEmpty()) return 0
        return stream("--profile", "install", "build", *missing.toTypedArray(), onLine = onLine)
    }

    fun up(onLine: (String) -> Unit): Int = stream("up", "-d", "--no-build", "--remove-orphans", "agent", "proxy", onLine = onLine)

    fun down(onLine: (String) -> Unit = {}): Int = stream("--profile", "install", "down", "--remove-orphans", onLine = onLine)

    fun restartProxy(): ProcResult = run("restart", "proxy", timeoutSec = 120)

    fun execAgent(vararg cmd: String): ProcResult = run("exec", "-T", "agent", *cmd)

    fun cat(service: String, path: String): String = run("exec", "-T", service, "cat", path, timeoutSec = 60).out
}

/**
 * The helper container (rsync, git) used to copy data between host folders and agent volumes.
 * It runs with no network and no capabilities, except the few needed to write files with the right owner.
 */
class SyncHelper(private val home: MiaHome) {
    @Volatile private var built: String? = null

    /** The helper image, built if missing (checked again after [forget], e.g. once a cleanup removed it). */
    val image: String get() = built ?: ensureImage().also { built = it }

    /** The image may have been removed: the next use checks it again. */
    fun forget() { built = null }

    private fun resource(name: String) = javaClass.getResource("/sync/$name")!!.readBytes()

    private fun ensureImage(): String {
        val dockerfile = resource("Dockerfile")
        val script = resource("mia-sync.sh")
        val hash = MessageDigest.getInstance("SHA-256").digest(dockerfile + script).joinToString("") { "%02x".format(it) }.take(12)
        val tag = "$REPO:$hash"
        if (Proc.run(listOf(Docker.exe, "image", "inspect", tag), timeoutSec = 60).ok) return tag
        val dir = File(home.imagesDir, "sync").apply { mkdirs() }
        File(dir, "Dockerfile").writeBytes(dockerfile)
        // LF line endings even if the source was checked out on Windows
        File(dir, "mia-sync.sh").writeText(String(script, Charsets.UTF_8).replace("\r\n", "\n"))
        Proc.run(listOf(Docker.exe, "build", "-t", tag, dir.path), timeoutSec = 1800).orThrow("Building helper image $tag")
        // helpers of previous Mia versions are no longer used
        Docker.imageTags(REPO).filter { it != tag }.forEach { Docker.removeImage(it) }
        return tag
    }

    data class Mount(val source: String, val target: String, val readOnly: Boolean)

    enum class Privilege {
        /** root with DAC_OVERRIDE: reads everything, writes only to stdout. */
        Read,

        /** root with CHOWN/DAC_OVERRIDE/FOWNER: writes with the correct owner. */
        Write,
    }

    fun run(
        mounts: List<Mount>,
        args: List<String>,
        privilege: Privilege,
        input: ByteArray? = null,
        timeoutSec: Long = 3600,
    ): ProcResult = Proc.run(command(mounts, args, privilege), input = input, timeoutSec = timeoutSec)

    /** Like [run], but stdout (binary, e.g. a git bundle) goes to [out]. */
    fun runToFile(mounts: List<Mount>, args: List<String>, privilege: Privilege, out: File): ProcResult =
        Proc.runToFile(command(mounts, args, privilege), out)

    private fun command(mounts: List<Mount>, args: List<String>, privilege: Privilege): List<String> {
        val cmd = mutableListOf(
            Docker.exe, "run", "--rm", "-i",
            "--network", "none",
            "--cap-drop", "ALL",
            "--security-opt", "no-new-privileges",
            "--pids-limit", "512",
            "--memory", "2g",
        )
        when (privilege) {
            Privilege.Read -> cmd += listOf("--cap-add", "DAC_OVERRIDE")
            Privilege.Write -> cmd += listOf("--cap-add", "CHOWN", "--cap-add", "DAC_OVERRIDE", "--cap-add", "FOWNER")
        }
        for (m in mounts) {
            val isVolume = !m.source.contains('/') && !m.source.contains('\\')
            val spec = buildString {
                append(if (isVolume) "type=volume" else "type=bind")
                append(",source=").append(m.source)
                append(",target=").append(m.target)
                if (m.readOnly) append(",readonly")
            }
            cmd += listOf("--mount", spec)
        }
        cmd += image
        cmd += args
        return cmd
    }

    companion object {
        const val REPO = "mia-sync"

        fun hostMount(dir: File, readOnly: Boolean) = Mount(Os.dockerPath(dir), "/host", readOnly)
        fun volumeMount(volume: String, readOnly: Boolean) = Mount(volume, "/agent", readOnly)
        fun workMount(dir: File) = Mount(Os.dockerPath(dir), "/mia-work", true)

        fun nulList(paths: Collection<String>): ByteArray =
            paths.joinToString("") { "$it\u0000" }.toByteArray(Charsets.UTF_8)

        fun requireOk(r: ProcResult, what: String): ProcResult {
            if (!r.ok) throw MiaException("$what failed: ${r.err.ifBlank { r.out }.trim().take(1500).ifBlank { "exit code ${r.code}, no output" }}")
            return r
        }
    }
}
