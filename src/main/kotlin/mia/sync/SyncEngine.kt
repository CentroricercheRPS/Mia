package mia.sync

import mia.core.MiaException
import mia.git.HostGit
import mia.project.GitMode
import mia.project.ProjectPaths
import java.io.File
import java.nio.file.Files

/** Progress reporting for the TUI. */
fun interface Progress {
    fun step(message: String)
}

// ====================================================================== SYNC IN

class PreparedSyncIn(
    val folder: AgentFolder,
    val base: Manifest,
    val states: List<FileState>,
    val plan: SyncInPlan,
)

class SyncIn(private val paths: ProjectPaths) {

    fun prepare(f: AgentFolder, progress: Progress): PreparedSyncIn {
        if (!f.hostDir.isDirectory) throw MiaException("Host folder not found: ${f.hostDir}")
        progress.step("${f.folder.name}: preparing the volume")
        f.ensureVolume()
        progress.step("${f.folder.name}: comparing host and agent")
        val base = ManifestIO.load(paths.manifest(f.folder.name))
        val host = f.hostManifest()
        val agent = f.agentManifest()
        val states = ThreeWay.compare(base, host, agent)
        return PreparedSyncIn(f, base, states, SyncInPlanner.plan(states))
    }

    data class Result(val copied: Int, val deleted: Int, val pending: Int, val branchNotes: List<String>)

    fun apply(p: PreparedSyncIn, choices: Map<String, InConflictChoice>, progress: Progress): Result {
        val f = p.folder
        val (copy, delete) = SyncInPlanner.resolve(p.plan, choices)
        val notes = ArrayList<String>()

        // .git before the files: on the first sync the agent receives the full history
        if (f.folder.git == GitMode.In && f.hostHasGit) {
            notes += syncGit(f, hasPendingFiles = p.plan.pending.isNotEmpty() || choices.values.any { it == InConflictChoice.Agent }, progress)
        }

        progress.step("${f.folder.name}: copying ${copy.size} files, deleting ${delete.size}")
        f.copyToAgent(copy)
        f.deleteInAgent(delete)
        if (mia.core.Os.isWindows) f.chmodxInAgent(executables(f, copy))

        val newBase = SyncInPlanner.newBase(p.base, p.states, (copy + delete).toSet())
        ManifestIO.save(paths.manifest(f.folder.name), newBase)
        val pending = p.plan.pending.size + choices.values.count { it == InConflictChoice.Agent }
        return Result(copy.size, delete.size, pending, notes)
    }

    /** On Windows file permissions are lost: restore the executable bit from git or from typical names. */
    private fun executables(f: AgentFolder, copied: List<String>): List<String> {
        if (copied.isEmpty()) return emptyList()
        val set = copied.toSet()
        val fromGit = if (f.hostHasGit) {
            HostGit(f.hostDir).git("ls-files", "-s").out.lineSequence()
                .filter { it.startsWith("100755 ") }
                .map { it.substringAfter('\t') }
                .filter { it in set }
                .toList()
        } else emptyList()
        val byName = copied.filter { p ->
            val n = p.substringAfterLast('/')
            n.endsWith(".sh") || n in setOf("gradlew", "mvnw", "configure")
        }
        return (fromGit + byName).distinct()
    }

    private fun syncGit(f: AgentFolder, hasPendingFiles: Boolean, progress: Progress): List<String> {
        val host = HostGit(f.hostDir)
        val gitBaseFile = paths.gitBase(f.folder.name)
        val notes = ArrayList<String>()
        if (!f.agentHasGit()) {
            progress.step("${f.folder.name}: copying the git history")
            f.copyGitDir(host.autocrlf())
            GitBaseIO.save(gitBaseFile, GitBase(host.branches()))
            return notes
        }
        progress.step("${f.folder.name}: updating branches from the host")
        val r = f.agentGit("fetch", "--no-tags", "--no-write-fetch-head", "--force", "--prune", "/host", "+refs/heads/*:refs/remotes/mia-host/*", write = true, withHost = true)
        if (!r.ok) throw MiaException("Updating the branches in the agent failed: ${r.err.trim().take(800)}")
        val hostRefs = f.agentRefs("refs/remotes/mia-host/")
        val agentRefs = f.agentRefs("refs/heads/")
        val base = GitBaseIO.load(gitBaseFile)
        val plan = BranchPlanner.plan(base.branches, hostRefs, agentRefs)

        val agentHead = f.agentHeadBranch()
        val hostHead = host.currentBranch()
        var headMoved = false
        for ((b, sha) in plan.set) {
            f.agentGit("update-ref", "refs/heads/$b", sha, write = true)
            if (b == agentHead) headMoved = true
        }
        for (b in plan.delete) if (b != agentHead) f.agentGit("update-ref", "-d", "refs/heads/$b", write = true)

        // the agent follows the host branch, unless it has pending work
        val agentHeadPending = agentHead != null && (agentHead in plan.pending || agentHead in plan.diverged)
        if (hostHead != null && hostHead != agentHead && !agentHeadPending && !hasPendingFiles && hostRefs.containsKey(hostHead)) {
            f.agentGit("symbolic-ref", "HEAD", "refs/heads/$hostHead", write = true)
            headMoved = true
        } else if (hostHead != null && hostHead != agentHead) {
            notes += "${f.folder.name}: the agent stays on '$agentHead' (pending work), the host is on '$hostHead'"
        }
        if (headMoved) f.agentGit("reset", "-q", write = true)
        removeTraces(f)
        f.chownGit()
        plan.diverged.forEach { notes += "${f.folder.name}: branch '$it' changed both on the host and in the agent: the agent's commits will be reviewed at the end of the session" }
        GitBaseIO.save(gitBaseFile, GitBase(plan.newBase))
        return notes
    }

    /**
     * A sync in starts a new conversation: the agent should see the host's history as its own, with no trace of
     * the commits Mia rewrote while bringing them back (reflog, unreachable objects) nor of the import itself.
     * Branches, and the stash, are kept: work still pending stays reachable.
     */
    private fun removeTraces(f: AgentFolder) {
        val imported = f.agentRefs("refs/remotes/mia-host/").keys
        if (imported.isNotEmpty()) {
            val stdin = imported.joinToString("") { "delete refs/remotes/mia-host/$it\n" } + "delete ORIG_HEAD\n"
            f.agentGit("update-ref", "--stdin", write = true, input = stdin.toByteArray(Charsets.UTF_8))
        }
        // the stash keeps its entries in its reflog: expiring it would drop them
        val refs = f.agentGit("for-each-ref", "--format=%(refname)").out.lines().filter { it.isNotBlank() && it != "refs/stash" }
        f.agentGit("reflog", "expire", "--expire=now", "--expire-unreachable=now", "HEAD", *refs.toTypedArray(), write = true)
        f.agentGit("gc", "--quiet", "--prune=now", write = true)
    }
}

// ====================================================================== SYNC OUT

data class CommitItem(
    val branch: String,
    val info: HostGit.CommitInfo,
    val stat: String,
)

class PreparedSyncOut(
    val folder: AgentFolder,
    val base: Manifest,
    val states: List<FileState>,
    val files: List<FileItem>,
    val commits: List<CommitItem>,
    /** branch -> commits to review (in order). */
    val branchCommits: Map<String, List<String>>,
    val branchTips: Map<String, String>,
    val skippedMerges: List<String>,
    /** Picture of the agent's changed files taken when the review opened: diffs and copies come from here. */
    val snapshot: File,
) {
    val isEmpty: Boolean get() = files.isEmpty() && commits.isEmpty()
}

class SyncOut(private val paths: ProjectPaths) {

    fun prepare(f: AgentFolder, progress: Progress): PreparedSyncOut {
        progress.step("${f.folder.name}: reading the agent's changes")
        val base = ManifestIO.load(paths.manifest(f.folder.name))
        val host = f.hostManifest()
        val agent = f.agentManifest()
        val states = ThreeWay.compare(base, host, agent)
        val sensitive = SensitivePaths(stackSensitive)

        val useGit = f.folder.git == GitMode.In && f.hostHasGit && f.agentHasGit()
        val commits = ArrayList<CommitItem>()
        val branchCommits = LinkedHashMap<String, List<String>>()
        val tips = LinkedHashMap<String, String>()
        val merges = ArrayList<String>()
        var committed: MutableSet<String>? = null
        if (useGit) {
            progress.step("${f.folder.name}: importing the agent's commits (bundle)")
            val hg = HostGit(f.hostDir)
            val bundle = File(paths.work(f.folder.name), "agent.bundle")
            if (f.bundle(bundle)) {
                val inCommits = HashSet<String>().also { committed = it }
                val agentBranches = hg.fetchBundle(bundle)
                val gitBase = GitBaseIO.load(paths.gitBase(f.folder.name))
                val seen = HashSet<String>()
                for ((b, tip) in agentBranches) {
                    tips[b] = tip
                    val oldBase = gitBase.branches[b]
                    val range = if (oldBase != null && hg.hasCommit(oldBase)) listOf("$oldBase..refs/remotes/agent/$b")
                    else listOf("refs/remotes/agent/$b", "--not", "--branches")
                    val list = hg.revList(*range.toTypedArray())
                    val mine = ArrayList<String>()
                    for (sha in list) {
                        if (!seen.add(sha)) continue
                        val info = hg.commit(sha)
                        if (info.isMerge) {
                            merges += "${info.short} ${info.subject}"; mine += sha
                            inCommits += hg.changedPaths("$sha^1", sha)
                            continue
                        }
                        inCommits += hg.changedPathsOf(sha)
                        mine += sha
                        commits += CommitItem(b, info, hg.stat(sha))
                    }
                    branchCommits[b] = mine
                }
            }
        }
        val uncommitted = if (useGit) f.agentUncommitted() else null
        val listed = SyncOutPlanner.files(states, uncommitted, sensitive, committed)
        // the agent may be working: the review shows and applies a picture of the files, taken now
        val snapshot = File(paths.work(f.folder.name), "snapshot")
        progress.step("${f.folder.name}: taking a picture of ${listed.size} changed files")
        val pictured = f.snapshot(listed.filter { it.kind != FileKind.Deleted }.map { it.path }, snapshot)
        val atPicture = withPicture(states, listed.map { it.path }.toSet(), pictured)
        val files = SyncOutPlanner.files(atPicture, uncommitted, sensitive, committed)
        return PreparedSyncOut(f, base, atPicture, files, commits, branchCommits, tips, merges, snapshot)
    }

    /**
     * The agent side of the [listed] files as in the picture ([pictured]: path to hash, null or missing if the file
     * is not there): a file the agent changed again between the manifest and the picture is reviewed as pictured.
     */
    internal fun withPicture(states: List<FileState>, listed: Set<String>, pictured: Map<String, String?>): List<FileState> =
        states.map { s -> if (s.path in listed) s.copy(agent = pictured[s.path]) else s }

    var stackSensitive: List<String> = emptyList()

    data class Result(
        val commitOutcomes: Map<String, CommitOutcome>,
        val commitErrors: List<String>,
        val filesApplied: Int,
        val filesRejected: Int,
        val filesDeferred: Int,
        val keptBoth: List<String>,
        val commitNotes: List<String> = emptyList(),
    )

    enum class AuthorMode { KeepAgent, MeWithCoAuthor }

    fun apply(
        p: PreparedSyncOut,
        commitDecisions: Map<String, CommitDecision>,
        fileDecisions: Map<String, FileDecision>,
        authorMode: AuthorMode,
        progress: Progress,
        /** "Name <email>" of the model declared for the harness: a Co-Authored-By line on every imported commit. */
        modelIdent: String? = null,
    ): Result {
        val f = p.folder
        val outcomes = LinkedHashMap<String, CommitOutcome>()
        val errors = ArrayList<String>()
        val notes = ArrayList<String>()
        val deferredPaths = HashSet<String>()
        val hg = HostGit(f.hostDir)

        // --- 1. commit
        if (p.commits.isNotEmpty()) {
            val byBranch = p.commits.groupBy { it.branch }
            for ((branch, items) in byBranch) {
                progress.step("${f.folder.name}: applying commits on '$branch'")
                applyBranch(hg, branch, items, commitDecisions, authorMode, f.project.gitAuthorName + " <" + f.project.gitAuthorEmail + ">", outcomes, errors, p.base, notes, modelIdent)
            }
        }
        // skipped merges and undecided commits
        for ((_, list) in p.branchCommits) for (sha in list) if (sha !in outcomes) {
            outcomes[sha] = if (p.commits.any { it.info.sha == sha }) CommitOutcome.Deferred else CommitOutcome.Skipped
        }
        // new git base; files of commits still pending stay pending in the manifest too
        val gitBaseFile = paths.gitBase(f.folder.name)
        if (p.branchTips.isNotEmpty()) {
            val old = GitBaseIO.load(gitBaseFile).branches
            val nb = old.toMutableMap()
            for ((b, tip) in p.branchTips) {
                val list = p.branchCommits[b].orEmpty()
                val newB = SyncOutPlanner.branchBase(list, outcomes, tip, old[b])
                if (newB != null) nb[b] = newB else nb.remove(b)
                if (newB != tip) {
                    val from = newB ?: list.firstOrNull()?.let { "$it~1" }
                    if (from != null) deferredPaths += runCatching { hg.changedPaths(from, "refs/remotes/agent/$b") }.getOrDefault(emptyList())
                    list.filter { outcomes[it] == CommitOutcome.Deferred || outcomes[it] == CommitOutcome.Failed }
                        .forEach { deferredPaths += hg.changedPathsOf(it) }
                }
            }
            GitBaseIO.save(gitBaseFile, GitBase(nb))
        }

        // --- 2. file
        val toCopy = ArrayList<String>()
        val toDelete = ArrayList<String>()
        val keptBoth = ArrayList<String>()
        var rejected = 0
        for (item in p.files) {
            when (fileDecisions[item.path] ?: FileDecision.Defer) {
                FileDecision.Apply -> if (item.kind == FileKind.Deleted) toDelete += item.path else toCopy += item.path
                FileDecision.Reject -> rejected++
                FileDecision.Defer -> deferredPaths += item.path
                FileDecision.KeepBoth -> {
                    if (item.kind != FileKind.Deleted) {
                        val target = File(f.hostDir, item.path + ".agent")
                        val src = File(p.snapshot, item.path)
                        val ok = src.isFile && runCatching { target.parentFile.mkdirs(); src.copyTo(target, overwrite = true) }.isSuccess
                        if (ok) keptBoth += item.path + ".agent" else errors += "${item.path}: copying .agent failed"
                    }
                }
            }
        }
        // files not shown in review (e.g. inside commits) and without a decision are left untouched
        progress.step("${f.folder.name}: writing ${toCopy.size} files to the host, deleting ${toDelete.size}")
        f.copyToHost(toCopy, p.snapshot)
        f.deleteInHost(toDelete)

        // --- 3. base
        ManifestIO.save(paths.manifest(f.folder.name), SyncOutPlanner.newBase(p.base, p.states, deferredPaths))
        return Result(outcomes, errors, toCopy.size + toDelete.size, rejected, p.files.count { (fileDecisions[it.path] ?: FileDecision.Defer) == FileDecision.Defer }, keptBoth, notes)
    }

    internal fun applyBranch(
        hg: HostGit,
        branch: String,
        items: List<CommitItem>,
        decisions: Map<String, CommitDecision>,
        authorMode: AuthorMode,
        agentIdent: String,
        outcomes: MutableMap<String, CommitOutcome>,
        errors: MutableList<String>,
        base: Manifest = emptyMap(),
        notes: MutableList<String> = ArrayList(),
        modelIdent: String? = null,
    ) {
        val accepted = items.filter { decisions[it.info.sha] is CommitDecision.Accept }
        items.forEach { c ->
            when (decisions[c.info.sha]) {
                is CommitDecision.Reject -> outcomes[c.info.sha] = CommitOutcome.Rejected
                is CommitDecision.Defer, null -> outcomes[c.info.sha] = CommitOutcome.Deferred
                else -> {}
            }
        }
        if (accepted.isEmpty()) return

        val current = hg.currentBranch()
        val exists = hg.branches().containsKey(branch)
        var worktree: File? = null
        val workDir: File = when {
            current == branch -> hg.dir
            exists -> {
                val wt = Files.createTempDirectory("mia-wt-").toFile().also { it.delete() }
                val r = hg.git("worktree", "add", "--quiet", wt.path, branch)
                if (!r.ok) { fail(accepted, outcomes, errors, "branch '$branch': ${r.err.trim()}"); return }
                worktree = wt; wt
            }
            else -> {
                val firstParent = accepted.first().info.parents.firstOrNull()
                val start = firstParent?.takeIf { hg.hasCommit(it) } ?: hg.headCommit() ?: run { fail(accepted, outcomes, errors, "no starting commit for '$branch'"); return }
                val wt = Files.createTempDirectory("mia-wt-").toFile().also { it.delete() }
                val r = hg.git("worktree", "add", "--quiet", "-b", branch, wt.path, start)
                if (!r.ok) { fail(accepted, outcomes, errors, "branch '$branch': ${r.err.trim()}"); return }
                worktree = wt; wt
            }
        }
        val g = HostGit(workDir)
        if (workDir == hg.dir && !g.git("diff", "--cached", "--quiet").ok) {
            fail(accepted, outcomes, errors, "branch '$branch': your repository has staged changes. Commit or unstage them, then finish the session again.")
            return
        }
        // uncommitted host changes to files the commits touch (often the very ones the agent received at the start and
        // then committed): git refuses to overwrite them, so they are set aside and put back afterwards
        val stashed = if (workDir == hg.dir) {
            val touched = accepted.flatMap { hg.changedPathsOf(it.info.sha) }.toSet()
            g.dirtyPaths().filter { it in touched }.sorted()
        } else emptyList()
        // those still as the last sync or review left them: an earlier state of the agent's work, not edits of yours
        val unchanged = stashed.filter { path -> base[path]?.let { it == hashOf(File(g.dir, path)) } == true }.toSet()
        if (stashed.isNotEmpty()) {
            val r = g.git("stash", "push", "--quiet", "--include-untracked", "-m", STASH_MESSAGE, "--", *stashed.toTypedArray())
            if (!r.ok) {
                fail(accepted, outcomes, errors, "branch '$branch': you have uncommitted changes to ${stashed.joinToString()} and setting them aside failed (${gitReason(r)}). Commit or stash them, then finish the session again.")
                return
            }
        }
        try {
            var stopped = false
            for (c in accepted) {
                val sha = c.info.sha
                if (stopped) { outcomes[sha] = CommitOutcome.Failed; continue }
                val msg = (decisions[sha] as CommitDecision.Accept).message
                val pick = g.git("cherry-pick", "--no-commit", "--allow-empty", sha)
                if (!pick.ok) {
                    g.git("cherry-pick", "--abort").takeIf { !it.ok }?.let { g.git("reset", "--merge") }
                    outcomes[sha] = CommitOutcome.Failed
                    errors += "${c.info.short} \"${c.info.subject}\" cannot be applied on '$branch' (${gitReason(pick)}): it conflicts with the branch, " +
                        "or depends on commits that were not accepted. Stopped applying this branch; its remaining commits stay pending for the next review."
                    stopped = true
                    continue
                }
                if (g.git("diff", "--cached", "--quiet").ok) {
                    g.git("cherry-pick", "--quit")
                    g.git("reset", "-q")
                    outcomes[sha] = CommitOutcome.AlreadyPresent
                    continue
                }
                // without CHERRY_PICK_HEAD the commit uses the given author (or the user), not the original one
                g.git("cherry-pick", "--quit")
                val coAuthors = listOfNotNull(agentIdent.takeIf { authorMode == AuthorMode.MeWithCoAuthor }, modelIdent)
                val finalMsg = coAuthors.fold(msg) { m, who -> SyncOutPlanner.withCoAuthor(m, who) }
                val args = mutableListOf("commit", "--quiet", "--cleanup=whitespace", "-F", "-")
                if (authorMode == AuthorMode.KeepAgent) {
                    args += listOf("--author", "${c.info.authorName} <${c.info.authorEmail}>", "--date", c.info.authorDate)
                }
                val r = g.git(*args.toTypedArray(), input = finalMsg.toByteArray(Charsets.UTF_8))
                if (!r.ok) {
                    g.git("reset", "--merge")
                    outcomes[sha] = CommitOutcome.Failed
                    errors += "${c.info.short}: commit failed on '$branch': ${r.err.trim().take(300)}"
                    stopped = true
                } else {
                    g.git("cherry-pick", "--quit")
                    outcomes[sha] = CommitOutcome.Applied
                }
            }
        } finally {
            worktree?.let { hg.git("worktree", "remove", "--force", it.path); it.deleteRecursively() }
            if (stashed.isNotEmpty()) restoreStash(g, stashed, unchanged, errors, notes)
        }
    }

    /**
     * Puts back the changes set aside before applying the commits. Changes the agent's commits already contain merge
     * cleanly. On a clash the files are left as in the branch. If none of them was edited on the host since the last
     * sync or review ([unchanged]: they held an earlier state of the agent's own work, which its commit supersedes),
     * the stash is dropped; otherwise it stays, and nothing of yours is lost.
     */
    private fun restoreStash(g: HostGit, paths: List<String>, unchanged: Set<String>, errors: MutableList<String>, notes: MutableList<String>) {
        if (g.git("stash", "pop", "--quiet").ok) return
        for (p in paths) {
            g.git("reset", "-q", "--", p)
            if (g.git("cat-file", "-e", "HEAD:$p").ok) g.git("checkout", "-q", "HEAD", "--", p) else File(g.dir, p).delete()
        }
        val yours = paths.filter { it !in unchanged }
        if (yours.isEmpty()) {
            g.git("stash", "drop", "--quiet")
            notes += "${paths.joinToString()}: the uncommitted version on the host came from an earlier review or sync and was " +
                "not edited since; the agent's commit replaces it."
        } else {
            errors += "Your uncommitted changes to ${yours.joinToString()} clash with the agent's commits: they are saved in the git stash " +
                "(\"$STASH_MESSAGE\"). Run git stash pop in the repository and resolve the conflicts."
        }
    }

    /** The lines of git's output that say why it failed. */
    private fun gitReason(r: mia.core.ProcResult): String {
        val lines = (r.err + "\n" + r.out).lines().map { it.trim() }.filter { it.isNotEmpty() }
        // "error: Your local changes to the following files would be overwritten by merge:" is followed by the files
        val i = lines.indexOfFirst { it.contains("would be overwritten") }
        val files = if (i < 0) emptyList() else lines.drop(i + 1).takeWhile { !it.contains(':') && !it.startsWith("Please") && it != "Aborting" }
        val main = lines.filter { it.startsWith("CONFLICT") || it.startsWith("error:") || it.startsWith("fatal:") } - "fatal: cherry-pick failed"
        return (main.take(3) + files.take(5)).joinToString("; ").ifEmpty { lines.firstOrNull() ?: "unknown error" }
    }

    private companion object {
        const val STASH_MESSAGE = "mia: uncommitted changes set aside while applying the agent's commits"
    }

    private fun fail(items: List<CommitItem>, outcomes: MutableMap<String, CommitOutcome>, errors: MutableList<String>, msg: String) {
        items.forEach { outcomes[it.info.sha] = CommitOutcome.Failed }
        errors += msg
    }
}
