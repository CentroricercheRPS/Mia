package mia.sync

import mia.core.Os
import mia.core.ProcResult
import mia.docker.Docker
import mia.docker.SyncHelper
import mia.docker.SyncHelper.Companion.hostMount
import mia.docker.SyncHelper.Companion.nulList
import mia.docker.SyncHelper.Companion.requireOk
import mia.docker.SyncHelper.Companion.volumeMount
import mia.docker.SyncHelper.Companion.workMount
import mia.docker.SyncHelper.Privilege
import mia.gen.Volumes
import mia.project.FolderBinding
import mia.project.Project
import java.io.File

/** Operations on an imported folder (the host folder and the agent volume), performed through the helper. */
class AgentFolder(
    val project: Project,
    val folder: FolderBinding,
    private val helper: SyncHelper,
    /** Host work folder (filters, bundles), mounted read-only in the helper. */
    val work: File,
    stackExcludes: List<String>,
) {
    val volume: String = Volumes.folder(project.name, folder.name)
    val hostDir: File = File(folder.host)
    private val filterFile = File(work, "filter.rules")
    private val owner = "${project.agentUid}:${project.agentGid}"

    init {
        work.mkdirs()
        filterFile.writeText(SyncFilter.rules(folder, stackExcludes))
    }

    val hostHasGit: Boolean get() = File(hostDir, ".git").exists()

    fun ensureVolume() {
        if (!Docker.volumeExists(volume)) {
            Docker.createVolume(volume, mapOf("mia.project" to project.name, "mia.folder" to folder.name))
            requireOk(helper.run(listOf(volumeMount(volume, false)), listOf("init-volume", "/agent", "${project.agentUid}", "${project.agentGid}"), Privilege.Write), "Volume preparation")
        }
    }

    private val mode: String get() = SyncFilter.mode(folder, hostHasGit)

    fun hostManifest(): Manifest {
        val r = helper.run(listOf(hostMount(hostDir, true), workMount(work)), listOf("manifest", "/host", "/mia-work/filter.rules", mode), Privilege.Read)
        return ManifestIO.parse(requireOk(r, "Reading host files (${folder.name})").out)
    }

    fun agentManifest(): Manifest {
        if (!Docker.volumeExists(volume)) return emptyMap()
        val r = helper.run(listOf(volumeMount(volume, true), workMount(work)), listOf("manifest", "/agent", "/mia-work/filter.rules", mode), Privilege.Read)
        return ManifestIO.parse(requireOk(r, "Reading agent files (${folder.name})").out)
    }

    /** host -> agent: copies [paths] into the volume, owned by mia. */
    fun copyToAgent(paths: Collection<String>) {
        if (paths.isEmpty()) return
        val perms = if (Os.isWindows) "windows" else "keep"
        requireOk(
            helper.run(listOf(hostMount(hostDir, true), volumeMount(volume, false)), listOf("copy", "/host", "/agent", owner, perms), Privilege.Write, nulList(paths)),
            "Copy to the agent (${folder.name})",
        )
    }

    fun deleteInAgent(paths: Collection<String>) {
        if (paths.isEmpty()) return
        requireOk(helper.run(listOf(volumeMount(volume, false)), listOf("delete", "/agent"), Privilege.Write, nulList(paths)), "Deletion in the agent")
    }

    fun chmodxInAgent(paths: Collection<String>) {
        if (paths.isEmpty()) return
        helper.run(listOf(volumeMount(volume, false)), listOf("chmodx", "/agent"), Privilege.Write, nulList(paths))
    }

    private val hostOwner: String get() = Os.hostUidGid?.let { "${it.first}:${it.second}" } ?: "-"
    private val hostPerms: String get() = if (Os.isWindows) "windows" else "keep"

    /**
     * Copies [paths] from the volume into [dir] (emptied first), so the review works on a fixed picture while the
     * agent keeps writing: what you see in the diff is what reaches the host. Returns the hash of each copied file
     * as the manifest computes it (null: gone from the volume meanwhile).
     */
    fun snapshot(paths: Collection<String>, dir: File): Map<String, String?> {
        dir.deleteRecursively()
        dir.mkdirs()
        if (paths.isEmpty()) return emptyMap()
        requireOk(
            helper.run(listOf(volumeMount(volume, true), SyncHelper.Mount(Os.dockerPath(dir), "/snap", false)), listOf("copy", "/agent", "/snap", hostOwner, hostPerms), Privilege.Write, nulList(paths)),
            "Taking a picture of the agent's changes (${folder.name})",
        )
        return paths.associateWith { hashOf(File(dir, it)) }
    }

    /** agent -> host: ONLY while applying approved changes, and from the review's picture, not from the live volume. */
    fun copyToHost(paths: Collection<String>, snapshot: File) {
        if (paths.isEmpty()) return
        requireOk(
            helper.run(listOf(SyncHelper.Mount(Os.dockerPath(snapshot), "/snap", true), hostMount(hostDir, false)), listOf("copy", "/snap", "/host", hostOwner, hostPerms), Privilege.Write, nulList(paths)),
            "Copy to the host (${folder.name})",
        )
    }

    /** Diff of a file between the host and the review's picture. */
    fun snapshotDiff(path: String, snapshot: File): String {
        val r = helper.run(
            listOf(hostMount(hostDir, true), SyncHelper.Mount(Os.dockerPath(snapshot), "/snap", true)),
            listOf("diff", "/host/$path", "/snap/$path", path),
            Privilege.Read,
        )
        return r.out.ifBlank { r.err }
    }

    fun deleteInHost(paths: Collection<String>) {
        if (paths.isEmpty()) return
        requireOk(helper.run(listOf(hostMount(hostDir, false)), listOf("delete", "/host"), Privilege.Write, nulList(paths)), "Deletion on the host")
    }

    /** Unified host -> agent diff of a file. */
    fun diff(path: String): String {
        val r = helper.run(
            listOf(hostMount(hostDir, true), volumeMount(volume, true)),
            listOf("diff", "/host/$path", "/agent/$path", path),
            Privilege.Read,
        )
        return r.out.ifBlank { r.err }
    }

    // ------------------------------------------------------------------ git in the volume (via the helper)

    fun agentGit(vararg args: String, write: Boolean = false, withHost: Boolean = false, input: ByteArray? = null): ProcResult {
        val mounts = mutableListOf(volumeMount(volume, !write))
        if (withHost) mounts += hostMount(hostDir, true)
        return helper.run(mounts, listOf("git", "/agent") + args, if (write) Privilege.Write else Privilege.Read, input = input)
    }

    fun agentHasGit(): Boolean = Docker.volumeExists(volume) && agentGit("rev-parse", "--git-dir").ok

    fun agentRefs(prefix: String): Map<String, String> =
        agentGit("for-each-ref", "--format=%(objectname) %(refname)", prefix).out.lineSequence()
            .filter { it.isNotBlank() }
            .associate { it.substringAfter(' ').removePrefix(prefix) to it.substringBefore(' ') }

    fun agentHeadBranch(): String? = agentGit("symbolic-ref", "--short", "-q", "HEAD").out.trim().ifEmpty { null }

    /** Files with uncommitted changes in the agent (working tree and index vs HEAD, plus new files). */
    fun agentUncommitted(): Set<String> {
        val r = agentGit("status", "--porcelain=v1", "-z", "--untracked-files=all", "--no-renames")
        if (!r.ok) return emptySet()
        return r.out.split('\u0000').filter { it.length > 3 }.map { it.substring(3) }.toSet()
    }

    /** Copies the host's whole .git into the volume (first sync) and sanitizes it. */
    fun copyGitDir(autocrlf: String?) {
        val list = hostDir.resolve(".git").walkTopDown().filter { it.isFile }.map { ".git/" + it.relativeTo(hostDir.resolve(".git")).invariantSeparatorsPath }.toList()
        copyToAgent(list)
        sanitizeGit(autocrlf)
    }

    fun sanitizeGit(autocrlf: String?) {
        requireOk(helper.run(listOf(volumeMount(volume, false)), listOfNotNull("sanitize-git", "/agent", autocrlf), Privilege.Write), "Sanitizing the agent's git configuration")
        helper.run(listOf(volumeMount(volume, false)), listOf("chown-git", "/agent", "${project.agentUid}", "${project.agentGid}"), Privilege.Write)
    }

    fun chownGit() {
        helper.run(listOf(volumeMount(volume, false)), listOf("chown-git", "/agent", "${project.agentUid}", "${project.agentGid}"), Privilege.Write)
    }

    /** Bundle of all agent branches (data only) written to [out]. */
    fun bundle(out: File): Boolean {
        val r = helper.runToFile(listOf(volumeMount(volume, true)), listOf("git", "/agent", "bundle", "create", "-", "--branches"), Privilege.Read, out)
        return r.ok && out.length() > 0
    }
}

/** Hash of a file as the helper's manifest computes it: sha256 of the content, "L:<target>" for a link, null if absent. */
internal fun hashOf(f: File): String? {
    val p = f.toPath()
    return when {
        java.nio.file.Files.isSymbolicLink(p) -> "L:" + java.nio.file.Files.readSymbolicLink(p).toString().replace(File.separatorChar, '/')
        f.isFile -> java.security.MessageDigest.getInstance("SHA-256").let { md ->
            f.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }
        else -> null
    }
}
