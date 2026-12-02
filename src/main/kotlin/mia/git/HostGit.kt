package mia.git

import mia.core.MiaException
import mia.core.Proc
import mia.core.ProcResult
import java.io.File

/**
 * Git in the USER's repository on the host. It never runs in the agent's copy: agent data
 * arrives only as bundles (git objects), so no agent configuration or hook ever runs on the host.
 */
class HostGit(val dir: File) {
    fun git(vararg args: String, input: ByteArray? = null, env: Map<String, String> = emptyMap()): ProcResult =
        Proc.run(listOf("git", "-C", dir.path) + args, input = input, env = env + mapOf("GIT_TERMINAL_PROMPT" to "0"))

    fun ok(vararg args: String): String = git(*args).orThrow("git ${args.firstOrNull().orEmpty()}").out

    val isRepo: Boolean get() = File(dir, ".git").exists() && git("rev-parse", "--git-dir").ok

    fun currentBranch(): String? = git("symbolic-ref", "--short", "-q", "HEAD").out.trim().ifEmpty { null }

    fun headCommit(): String? = git("rev-parse", "-q", "--verify", "HEAD^{commit}").out.trim().ifEmpty { null }

    /** Local branches: name -> commit. */
    fun branches(): Map<String, String> = refs("refs/heads/")

    fun refs(prefix: String): Map<String, String> =
        git("for-each-ref", "--format=%(objectname) %(refname)", prefix).out.lineSequence()
            .filter { it.isNotBlank() }
            .associate { line -> line.substringAfter(' ').removePrefix(prefix) to line.substringBefore(' ') }

    fun hasCommit(sha: String): Boolean = git("cat-file", "-e", "$sha^{commit}").ok

    fun autocrlf(): String? = git("config", "--get", "core.autocrlf").out.trim().ifEmpty { null }

    fun userIdent(): String? {
        val n = git("config", "--get", "user.name").out.trim()
        val e = git("config", "--get", "user.email").out.trim()
        return if (n.isNotEmpty() && e.isNotEmpty()) "$n <$e>" else null
    }

    /** Imports a bundle's branches into refs/remotes/agent/<name>. The bundle is data only. */
    fun fetchBundle(bundle: File): Map<String, String> {
        git("bundle", "verify", bundle.path).orThrow("Verifying the agent bundle")
        git("fetch", "--no-tags", "--no-write-fetch-head", "--prune", "--force", bundle.path, "+refs/heads/*:refs/remotes/agent/*")
            .orThrow("Importing the agent branches")
        return refs("refs/remotes/agent/")
    }

    data class CommitInfo(
        val sha: String,
        val parents: List<String>,
        val authorName: String,
        val authorEmail: String,
        val authorDate: String,
        val message: String,
    ) {
        val subject: String get() = message.lineSequence().firstOrNull().orEmpty()
        val isMerge: Boolean get() = parents.size > 1
        val short: String get() = sha.take(8)
    }

    fun revList(vararg args: String): List<String> =
        git("rev-list", "--reverse", "--topo-order", *args).orThrow("git rev-list").out.lines().filter { it.isNotBlank() }

    fun commit(sha: String): CommitInfo {
        val sep = "\u001f"
        val out = ok("show", "-s", "--format=%H$sep%P$sep%an$sep%ae$sep%aI$sep%B", sha)
        val parts = out.split(sep, limit = 6)
        if (parts.size < 6) throw MiaException("Commit $sha is unreadable")
        return CommitInfo(parts[0], parts[1].split(' ').filter { it.isNotBlank() }, parts[2], parts[3], parts[4], parts[5].trimEnd() + "\n")
    }

    fun stat(sha: String): String = git("show", "--no-ext-diff", "--no-textconv", "--format=", "--stat=120", sha).out

    fun patch(sha: String): String = git("show", "--no-ext-diff", "--no-textconv", "--format=fuller", "--stat", "-p", sha).out

    fun changedPaths(from: String, to: String): List<String> =
        git("diff", "--name-only", "--no-renames", from, to).out.lines().filter { it.isNotBlank() }

    fun changedPathsOf(sha: String): List<String> =
        git("show", "--name-only", "--no-renames", "--format=", sha).out.lines().filter { it.isNotBlank() }

    /** Paths with uncommitted changes (index, working tree or untracked). */
    fun dirtyPaths(): Set<String> =
        git("status", "--porcelain=v1", "-z", "--untracked-files=all", "--no-renames").out
            .split('\u0000').filter { it.length > 3 }.map { it.substring(3) }.toSet()
}
