package mia.sync

/** Pure sync logic (no I/O), covered by tests. */

// ------------------------------------------------------------------ sync in (host -> agent)

data class SyncInPlan(
    /** Files to copy from the host (changed only on the host). */
    val copy: List<String>,
    /** Files to delete in the agent (deleted only on the host). */
    val delete: List<String>,
    /** Agent changes never brought back: they stay. */
    val pending: List<FileState>,
    /** Changed on both sides, differently: the user decides. */
    val conflicts: List<FileState>,
    /** Changed on both sides, identically. */
    val converged: List<FileState>,
)

enum class InConflictChoice { Host, Agent }

object SyncInPlanner {
    fun plan(states: List<FileState>): SyncInPlan {
        val copy = ArrayList<String>()
        val delete = ArrayList<String>()
        val pending = ArrayList<FileState>()
        val conflicts = ArrayList<FileState>()
        val converged = ArrayList<FileState>()
        for (s in states) when {
            s.converged -> converged += s
            s.conflict -> conflicts += s
            s.hostChanged -> if (s.host != null) copy += s.path else if (s.agent != null) delete += s.path
            s.agentChanged -> pending += s
        }
        return SyncInPlan(copy, delete, pending, conflicts, converged)
    }

    /** Applies the conflict choices: returns the final (copy, delete) lists. */
    fun resolve(plan: SyncInPlan, choices: Map<String, InConflictChoice>): Pair<List<String>, List<String>> {
        val copy = plan.copy.toMutableList()
        val delete = plan.delete.toMutableList()
        for (c in plan.conflicts) {
            if (choices[c.path] == InConflictChoice.Host) {
                if (c.host != null) copy += c.path else delete += c.path
            }
        }
        return copy to delete
    }

    /** New base: files aligned with the host take the host value; the rest stays as it was (pending changes). */
    fun newBase(base: Manifest, states: List<FileState>, applied: Set<String>): Manifest {
        val out = base.toMutableMap()
        for (s in states) {
            if (s.path in applied || s.converged) {
                if (s.host == null) out.remove(s.path) else out[s.path] = s.host
            }
        }
        return out
    }
}

// ------------------------------------------------------------------ git branches

data class BranchPlan(
    val set: Map<String, String>,
    val delete: List<String>,
    /** Branches with agent commits not yet brought back: they stay. */
    val pending: List<String>,
    /** Branches changed on both sides: they stay with the agent; the commits are reviewed at the end of the session. */
    val diverged: List<String>,
    val newBase: Map<String, String>,
)

object BranchPlanner {
    fun plan(base: Map<String, String>, host: Map<String, String>, agent: Map<String, String>): BranchPlan {
        val set = LinkedHashMap<String, String>()
        val delete = ArrayList<String>()
        val pending = ArrayList<String>()
        val diverged = ArrayList<String>()
        val nb = base.toMutableMap()
        for (b in (base.keys + host.keys + agent.keys).toSortedSet()) {
            val h = host[b]
            val a = agent[b]
            val o = base[b]
            when {
                h == null && a == null -> nb.remove(b)
                a == null -> { set[b] = h!!; nb[b] = h }
                h == null -> when {
                    o == null -> pending += b // new agent branch
                    a == o -> { delete += b; nb.remove(b) } // deleted on the host, untouched by the agent
                    else -> diverged += b
                }
                a == h -> nb[b] = h
                a == o -> { set[b] = h; nb[b] = h }
                h == o -> pending += b
                else -> diverged += b
            }
        }
        return BranchPlan(set, delete, pending, diverged, nb)
    }
}

// ------------------------------------------------------------------ sync out (agent -> host)

enum class FileKind { Added, Modified, Deleted }

data class FileItem(
    val state: FileState,
    val sensitive: Boolean,
) {
    val path: String get() = state.path
    val kind: FileKind get() = when {
        state.agent == null -> FileKind.Deleted
        state.host == null && state.base == null -> FileKind.Added
        state.host == null -> FileKind.Added
        else -> FileKind.Modified
    }

    /** Also changed on the host during the session. */
    val conflict: Boolean get() = state.hostChanged && state.host != state.agent
}

enum class FileDecision {
    /** Brings the agent's version to the host. */
    Apply,

    /** Discards the agent's change (at the next start the agent receives the host version). */
    Reject,

    /** Defers: stays pending in the agent. */
    Defer,

    /** Conflict: keeps the host version and saves the agent's version as <file>.agent. */
    KeepBoth,
}

sealed interface CommitDecision {
    data class Accept(val message: String) : CommitDecision
    data object Reject : CommitDecision
    data object Defer : CommitDecision
}

enum class CommitOutcome { Applied, AlreadyPresent, Rejected, Deferred, Failed, Skipped }

object SyncOutPlanner {
    /**
     * Files to review: changed in the agent relative to the base. With git, files in the commits under review
     * ([committed]) are reviewed as commits, so a committed file is listed only if no such commit touches it: an
     * earlier review may have brought the agent's uncommitted version to the host, and the agent then deleted or
     * reverted it without a commit (a removed untracked file, a `git checkout`). Not listing it would leave that
     * version on the host for good. With [committed] unknown (null) only [uncommitted] files are listed.
     */
    fun files(states: List<FileState>, uncommitted: Set<String>?, sensitive: SensitivePaths, committed: Set<String>? = null): List<FileItem> =
        states.filter {
            it.agentChanged && !it.converged &&
                (uncommitted == null || it.path in uncommitted || (committed != null && it.path !in committed))
        }.map { FileItem(it, sensitive.isSensitive(it.path)) }

    /**
     * New base after sync out: every file changed by the agent takes the agent's value (applied or discarded),
     * except deferred files and files touched by deferred or unapplied commits.
     */
    fun newBase(base: Manifest, states: List<FileState>, deferred: Set<String>): Manifest {
        val out = base.toMutableMap()
        for (s in states) {
            if (!s.agentChanged || s.path in deferred) continue
            if (s.agent == null) out.remove(s.path) else out[s.path] = s.agent
        }
        return out
    }

    /**
     * New git base of a branch: the last commit of the prefix of already decided commits (applied, present or rejected).
     * Everything after it stays pending. With no commits to review the base becomes the branch tip.
     */
    fun branchBase(commits: List<String>, outcomes: Map<String, CommitOutcome>, tip: String, oldBase: String?): String? {
        if (commits.isEmpty()) return tip
        var last = oldBase
        for (c in commits) {
            when (outcomes[c]) {
                CommitOutcome.Applied, CommitOutcome.AlreadyPresent, CommitOutcome.Rejected, CommitOutcome.Skipped -> last = c
                else -> return last
            }
        }
        return tip
    }

    /**
     * Message with a Co-Authored-By trailer for [agentIdent] ("Name <email>"): the agent when the user becomes the
     * author, the model declared for the harness. Not added if the message already credits that email.
     */
    fun withCoAuthor(message: String, agentIdent: String): String {
        val trailer = "Co-Authored-By: $agentIdent"
        val email = agentIdent.substringAfterLast('<', "").substringBefore('>').trim()
        val credited = message.lines().any { line ->
            val l = line.trim()
            l.equals(trailer, ignoreCase = true) ||
                (email.isNotEmpty() && l.startsWith("Co-Authored-By:", ignoreCase = true) && l.contains("<$email>", ignoreCase = true))
        }
        if (credited) return message
        val body = message.trimEnd()
        val lastPara = body.substringAfterLast("\n\n", body)
        val hasTrailers = lastPara.lines().all { Regex("^[A-Za-z-]+: .+").matches(it) }
        return if (hasTrailers && body.contains("\n\n")) "$body\n$trailer\n" else "$body\n\n$trailer\n"
    }
}
