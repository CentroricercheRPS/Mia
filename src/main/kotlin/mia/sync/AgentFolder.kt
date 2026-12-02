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

    /** agent -> host: ONLY while applying approved changes. */
    fun copyToHost(paths: Collection<String>) {
        if (paths.isEmpty()) return
        val own = Os.hostUidGid?.let { "${it.first}:${it.second}" } ?: "-"
        val perms = if (Os.isWindows) "windows" else "keep"
        requireOk(
            helper.run(listOf(volumeMount(volume, true), hostMount(hostDir, false)), listOf("copy", "/agent", "/host", own, perms), Privilege.Write, nulList(paths)),
            "Copy to the host (${folder.name})",
        )
    }

    fun deleteInHost(paths: Collection<String>) {
        if (paths.isEmpty()) return
        requireOk(helper.run(listOf(hostMount(hostDir, false)), listOf("delete", "/host"), Privilege.Write, nulList(paths)), "Deletion on the host")
    }

    /** Writes the content of an agent file to [out] (for "keep both"). */
    fun readAgentFile(path: String, out: File): ProcResult {
        // rsync the single file into a temporary host folder, then copy it under the chosen name
        val tmpDir = File(work, "out").apply { deleteRecursively(); mkdirs() }
        val r = helper.run(
            listOf(volumeMount(volume, true), SyncHelper.Mount(Os.dockerPath(tmpDir), "/out", false)),
            listOf("copy", "/agent", "/out", Os.hostUidGid?.let { "${it.first}:${it.second}" } ?: "-", "keep"),
            Privilege.Write,
            nulList(listOf(path)),
        )
        val f = File(tmpDir, path)
        if (r.ok && f.isFile) { out.parentFile.mkdirs(); f.copyTo(out, overwrite = true) }
        tmpDir.deleteRecursively()
        return r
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
