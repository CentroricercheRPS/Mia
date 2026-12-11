package mia.desktop

import mia.core.MiaException
import mia.core.Proc
import mia.core.ProcResult
import mia.git.HostGit
import mia.project.FolderBinding
import mia.project.GitMode
import mia.project.Project
import mia.sync.AgentFolder
import mia.sync.Manifest
import mia.sync.ManifestIO
import mia.sync.SyncFilter
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/**
 * Desktop mode: the agent's copy is a folder that only the agent's Windows user (and the user) can open.
 * Mia never reads, writes or runs git in it: [agent] runs the helper as the agent's user, so a link or a git
 * setting planted by the agent cannot make Mia act on the user's files. The host folder is the user's own, and
 * Mia handles it directly ([host] runs the same helper as the user, so both sides list files the same way).
 */
class DesktopAgentFolder(
    override val project: Project,
    override val folder: FolderBinding,
    private val agent: AgentRunner,
    private val host: AgentRunner,
    /** The agent's copy, e.g. C:\mia-agent\<project>\<folder>. */
    val agentDir: String,
    /** Mia's work folder for this folder (bundles, temporary copies), under ~/.mia. */
    val work: File,
    stackExcludes: List<String>,
    /** Creates the project's folder in the agent root, with its permissions, before the agent's copy. */
    private val prepareParent: () -> Unit = {},
) : AgentFolder {
    override val hostDir: File = File(folder.host)
    private val filter = ExcludeFilter(SyncFilter.patterns(folder, stackExcludes))

    init {
        work.mkdirs()
    }

    override fun ensureVolume() {
        prepareParent()
        agent.run("mkroot", agentDir).orThrow("Preparing the agent's folder (${folder.name})")
    }

    // ------------------------------------------------------------------ manifests

    /** "git" lists with git ls-files, "gitignore" applies .gitignore without a repository, "all" walks the folder. */
    private fun modes(): List<String> {
        val ignore = if (folder.respectGitignore && folder.git == GitMode.Exclude) "gitignore" else "all"
        return if (folder.respectGitignore && hostHasGit) listOf("git", ignore) else listOf(ignore)
    }

    private fun manifest(runner: AgentRunner, root: String, what: String): Manifest {
        // in git mode, a copy without .git (first sync, or git excluded) is listed with the fallback mode
        val listed = runner.run("list", root, modes()).orThrow("Listing $what (${folder.name})")
        val candidates = listed.text.split('\u0000').filter { it.length > 2 }
            .map { it.substring(2) }
            .filter { safe(it) && !filter.excluded(it) }
        if (candidates.isEmpty()) return emptyMap()
        val hashed = runner.run("hash", root, input = nul(candidates)).orThrow("Reading $what (${folder.name})")
        return ManifestIO.parse(hashed.text).filterKeys { safe(it) }
    }

    override fun hostManifest(): Manifest = manifest(host, hostDir.path, "host files")

    override fun agentManifest(): Manifest = manifest(agent, agentDir, "agent files")

    // ------------------------------------------------------------------ files

    override fun copyToAgent(paths: Collection<String>) {
        if (paths.isEmpty()) return
        for (batch in batches(paths.filter { safe(it) })) {
            val frames = Frames.encode(batch.asSequence().map { p -> Frames.Entry(p, readHostFile(p)) })
            agent.run("put", agentDir, input = frames).orThrow("Copy to the agent (${folder.name})")
        }
    }

    /** The host file's bytes; null for a link, a folder or a missing file (never followed). */
    private fun readHostFile(p: String): ByteArray? {
        val f = File(hostDir, p).toPath()
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || isLink(f)) return null
        return Files.readAllBytes(f)
    }

    /** Groups paths so that one "put" carries at most about 64 MB. */
    private fun batches(paths: List<String>): List<List<String>> {
        val res = ArrayList<List<String>>()
        var cur = ArrayList<String>()
        var size = 0L
        for (p in paths) {
            val len = File(hostDir, p).length()
            if (cur.isNotEmpty() && size + len > 64L * 1024 * 1024) { res += cur; cur = ArrayList(); size = 0 }
            cur += p; size += len
        }
        if (cur.isNotEmpty()) res += cur
        return res
    }

    override fun deleteInAgent(paths: Collection<String>) {
        if (paths.isEmpty()) return
        agent.run("delete", agentDir, input = nul(paths)).orThrow("Deletion in the agent")
    }

    /** Windows has no executable bit. */
    override fun chmodxInAgent(paths: Collection<String>) {}

    override fun snapshot(paths: Collection<String>, dir: File): Map<String, String?> {
        dir.deleteRecursively()
        dir.mkdirs()
        if (paths.isEmpty()) return emptyMap()
        val wanted = paths.toSet()
        val r = agent.run("get", agentDir, input = nul(paths)).orThrow("Taking a picture of the agent's changes (${folder.name})")
        val hashes = HashMap<String, String?>()
        for (e in Frames.decode(r.out)) {
            if (e.path !in wanted || !safe(e.path)) continue
            val data = e.data
            if (data == null) { hashes[e.path] = null; continue }
            val target = File(dir, e.path)
            target.parentFile.mkdirs()
            target.writeBytes(data)
            hashes[e.path] = sha256(data)
        }
        return paths.associateWith { hashes[it] }
    }

    override fun copyToHost(paths: Collection<String>, snapshot: File) {
        for (p in paths) {
            if (!safe(p)) continue
            val src = File(snapshot, p)
            if (!src.isFile) continue
            val dst = File(hostDir, p)
            requireNoLinks(p)
            dst.parentFile.mkdirs()
            if (dst.exists() && !dst.canWrite()) dst.setWritable(true)
            src.copyTo(dst, overwrite = true)
        }
    }

    override fun deleteInHost(paths: Collection<String>) {
        for (p in paths) {
            if (!safe(p)) continue
            requireNoLinks(p)
            val f = File(hostDir, p)
            if (Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)) f.delete()
            var d = f.parentFile
            while (d != null && d != hostDir && d.isDirectory && d.list()?.isEmpty() == true) {
                d.delete()
                d = d.parentFile
            }
        }
    }

    /** Applied changes never go through a link or junction in the host folder. */
    private fun requireNoLinks(p: String) {
        var cur = hostDir.toPath()
        for (part in p.split('/')) {
            cur = cur.resolve(part)
            if (isLink(cur)) throw MiaException("${folder.name}: '$p' goes through a link on the host: not written")
        }
    }

    override fun snapshotDiff(path: String, snapshot: File): String = fileDiff(path, File(snapshot, path))

    override fun diff(path: String): String {
        val dir = File(work, "diff")
        snapshot(listOf(path), dir)
        return fileDiff(path, File(dir, path))
    }

    /** Unified diff host -> [agentFile] with git diff --no-index, between two of the user's own files. */
    private fun fileDiff(path: String, agentFile: File): String {
        val a = File(hostDir, path).takeIf { it.isFile }?.path ?: "/dev/null"
        val b = agentFile.takeIf { it.isFile }?.path ?: "/dev/null"
        val r = Proc.run(
            listOf("git", "-c", "core.quotepath=false", "-c", "core.autocrlf=false", "diff", "--no-index", "--no-color", "--", a, b),
            cwd = work,
            env = mapOf("GIT_CONFIG_NOSYSTEM" to "1", "GIT_CONFIG_GLOBAL" to nullDevice()),
        )
        if (r.code > 1) return r.err
        val lines = r.out.lines()
        val body = lines.dropWhile { !it.startsWith("@@") && !it.startsWith("Binary files") }
        if (body.firstOrNull()?.startsWith("Binary files") == true) {
            return "(binary file: ${File(hostDir, path).takeIf { it.isFile }?.length() ?: 0} -> ${agentFile.takeIf { it.isFile }?.length() ?: 0} bytes)"
        }
        if (body.isEmpty()) return ""
        return (listOf("--- host/$path", "+++ agent/$path") + body).joinToString("\n")
    }

    // ------------------------------------------------------------------ git

    override fun agentGit(vararg args: String, write: Boolean, input: ByteArray?): ProcResult =
        agent.run("git", agentDir, args.toList(), input).toProc()

    override fun fetchHostBranches(): ProcResult {
        val bundle = File(work, "host.bundle")
        bundle.delete()
        val hg = HostGit(hostDir)
        if (hg.branches().isEmpty()) return ProcResult(0, "", "")
        val made = hg.git("bundle", "create", bundle.path, "--branches")
        if (!made.ok) return made
        return try {
            agent.run("fetch-bundle", agentDir, listOf("+refs/heads/*:refs/remotes/mia-host/*"), bundle.readBytes()).toProc()
        } finally {
            bundle.delete()
        }
    }

    override fun agentHasGit(): Boolean = agentGit("rev-parse", "--git-dir").ok

    /**
     * The host's .git is copied into Mia's work folder and sanitized there; only then does it reach the agent,
     * which never sees the credentials it held, not even for a moment.
     */
    override fun copyGitDir(autocrlf: String?) {
        val src = File(hostDir, ".git")
        val tmp = File(work, "git-copy")
        tmp.deleteRecursively()
        val files = if (src.isDirectory) {
            src.walkTopDown().onEnter { !isLink(it.toPath()) }.filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }.toList()
        } else listOfNotNull(src.takeIf { it.isFile })
        val rels = if (src.isDirectory) files.map { ".git/" + it.relativeTo(src).invariantSeparatorsPath } else files.map { ".git" }
        for ((f, rel) in files.zip(rels)) {
            val dst = File(tmp, rel)
            dst.parentFile.mkdirs()
            f.copyTo(dst, overwrite = true)
        }
        GitSanitizer.sanitize(File(tmp, ".git/config"), autocrlf)
        try {
            for (batch in rels.chunked(500)) {
                val frames = Frames.encode(batch.asSequence().map { Frames.Entry(it, File(tmp, it).readBytes()) })
                agent.run("put", agentDir, input = frames).orThrow("Copying the git history to the agent (${folder.name})")
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** Files written by the helper already belong to the agent's user. */
    override fun chownGit() {}

    override fun bundle(out: File): Boolean {
        val r = agent.run("git", agentDir, listOf("bundle", "create", "-", "--branches"))
        if (!r.ok || r.out.isEmpty()) return false
        out.parentFile.mkdirs()
        out.writeBytes(r.out)
        return true
    }

    /** Removes the agent's copy (project deletion). */
    fun removeAgentCopy() {
        agent.run("rmtree", agentDir).orThrow("Removing the agent's folder (${folder.name})")
    }

    companion object {
        /** A relative '/'-separated path with no "..", drive, stream or backslash. */
        fun safe(p: String): Boolean =
            p.isNotEmpty() && !p.startsWith("/") && !p.contains('\\') && !p.contains(':') && !p.contains('\u0000') &&
                p.split('/').none { it.isEmpty() || it == "." || it == ".." }

        internal fun nul(paths: Collection<String>): ByteArray = paths.joinToString("") { it + "\u0000" }.toByteArray(Charsets.UTF_8)

        internal fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

        /** A symbolic link or, on Windows, a junction or other reparse point. */
        internal fun isLink(p: java.nio.file.Path): Boolean {
            if (Files.isSymbolicLink(p)) return true
            val a = runCatching { Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()
                ?: return false
            if (a.isOther) return true
            return runCatching {
                val dos = Files.getAttribute(p, "dos:attributes", LinkOption.NOFOLLOW_LINKS) as Int
                dos and 0x400 != 0 // FILE_ATTRIBUTE_REPARSE_POINT
            }.getOrDefault(false)
        }

        private fun nullDevice() = if (mia.core.Os.isWindows) "NUL" else "/dev/null"
    }
}

/** Removes credentials and commands from a copy of the host's git configuration (as mia-sync.sh's sanitize-git). */
object GitSanitizer {
    private val keys = listOf(
        "credential.helper", "core.fsmonitor", "core.hooksPath", "core.sshCommand", "core.askPass", "core.editor",
        "core.pager", "diff.external", "gpg.program", "sequence.editor", "include.path",
    )

    fun sanitize(cfg: File, autocrlf: String?) {
        if (!cfg.isFile) return
        fun git(vararg a: String) = Proc.run(listOf("git", "config", "--file", cfg.path) + a, env = mapOf("GIT_CONFIG_NOSYSTEM" to "1"))
        keys.forEach { git("--unset-all", it) }
        val sections = git("--name-only", "--get-regexp", "^(credential|includeif|filter|url)\\.").out.lineSequence()
            .filter { it.isNotBlank() }.map { it.trim().substringBeforeLast('.') }.toSortedSet()
        sections.forEach { git("--remove-section", it) }
        git("--get-regexp", "^remote\\..*\\.(url|pushurl)$").out.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val key = line.substringBefore(' ')
            val url = line.substringAfter(' ')
            val clean = url.replace(Regex("^([a-z+]+://)[^/@]+@"), "$1")
            if (clean != url) git(key, clean)
        }
        if (autocrlf != null) git("core.autocrlf", autocrlf)
    }
}
