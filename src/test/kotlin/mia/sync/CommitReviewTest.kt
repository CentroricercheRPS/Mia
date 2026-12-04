package mia.sync

import mia.git.HostGit
import mia.project.ProjectPaths
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Commit review on real git repositories: the "agent repository" here is a local clone; in Mia it lives in
 * a volume and the commits arrive as a bundle, exactly as in this test.
 */
class CommitReviewTest {
    private val tmp: File = Files.createTempDirectory("mia-test").toFile()
    private val env = mapOf(
        "GIT_AUTHOR_NAME" to "User", "GIT_AUTHOR_EMAIL" to "user@example.com",
        "GIT_COMMITTER_NAME" to "User", "GIT_COMMITTER_EMAIL" to "user@example.com",
        "GIT_CONFIG_GLOBAL" to File(tmp, "gitconfig").path, "GIT_CONFIG_NOSYSTEM" to "1",
    )

    @AfterTest
    fun cleanup() { tmp.deleteRecursively() }

    private fun git(dir: File, vararg args: String, extraEnv: Map<String, String> = emptyMap()): String {
        val r = mia.core.Proc.run(listOf("git", "-C", dir.path) + args, env = env + extraEnv)
        check(r.ok) { "git ${args.joinToString(" ")}: ${r.err}" }
        return r.out.trim()
    }

    private fun commitFile(dir: File, name: String, content: String, msg: String, agent: Boolean = false) {
        File(dir, name).apply { parentFile.mkdirs() }.writeText(content)
        git(dir, "add", name)
        val e = if (agent) mapOf("GIT_AUTHOR_NAME" to "Mia (agent)", "GIT_AUTHOR_EMAIL" to "agent@mia.invalid", "GIT_COMMITTER_NAME" to "Mia (agent)", "GIT_COMMITTER_EMAIL" to "agent@mia.invalid") else emptyMap()
        git(dir, "commit", "-q", "-m", msg, extraEnv = e)
    }

    private data class Setup(val host: File, val agent: File, val hg: HostGit, val items: List<CommitItem>)

    private fun setup(): Setup {
        File(tmp, "gitconfig").writeText("[init]\n\tdefaultBranch = main\n[user]\n\tname = User\n\temail = user@example.com\n")
        val host = File(tmp, "host").apply { mkdirs() }
        git(host, "init", "-q")
        // local config: HostGit uses the user's real config, which on Windows often has core.autocrlf=true
        git(host, "config", "core.autocrlf", "false")
        git(host, "config", "user.name", "User")
        git(host, "config", "user.email", "user@example.com")
        commitFile(host, "README.md", "hello\n", "first")
        val agent = File(tmp, "agent")
        mia.core.Proc.run(listOf("git", "clone", "-q", host.path, agent.path), env = env).let { check(it.ok) { it.err } }
        commitFile(agent, "a.txt", "A\n", "add a", agent = true)
        commitFile(agent, "b.txt", "B\n", "add b", agent = true)
        commitFile(agent, "a.txt", "A2\n", "change a", agent = true)

        // the bundle that, in Mia, the helper creates from the volume
        val bundle = File(tmp, "agent.bundle")
        git(agent, "bundle", "create", bundle.path, "--branches")
        val hg = HostGit(host)
        val refs = hg.fetchBundle(bundle)
        assertEquals(setOf("main"), refs.keys)
        val base = git(host, "rev-parse", "main")
        val list = hg.revList("$base..refs/remotes/agent/main")
        assertEquals(3, list.size)
        return Setup(host, agent, hg, list.map { CommitItem("main", hg.commit(it), hg.stat(it)) })
    }

    private fun syncOut() = SyncOut(ProjectPaths(File(tmp, "proj")))

    @Test
    fun `accept with edited message and reject`() {
        val s = setup()
        val (c1, c2, c3) = s.items
        val decisions = mapOf(
            c1.info.sha to CommitDecision.Accept("Add file a\n\nrevised message\n"),
            c2.info.sha to CommitDecision.Reject,
            c3.info.sha to CommitDecision.Accept(c3.info.message),
        )
        val outcomes = LinkedHashMap<String, CommitOutcome>()
        val errors = ArrayList<String>()
        syncOut().applyBranch(s.hg, "main", s.items, decisions, SyncOut.AuthorMode.KeepAgent, "Mia (agent) <agent@mia.invalid>", outcomes, errors)

        assertEquals(listOf(CommitOutcome.Applied, CommitOutcome.Rejected, CommitOutcome.Applied), s.items.map { outcomes[it.info.sha] })
        assertTrue(errors.isEmpty(), errors.toString())
        val log = git(s.host, "log", "--format=%an|%s", "main")
        assertEquals(listOf("Mia (agent)|change a", "Mia (agent)|Add file a", "User|first"), log.lines())
        assertEquals("revised message", git(s.host, "log", "-1", "--skip=1", "--format=%b", "main"))
        assertEquals("A2", File(s.host, "a.txt").readText().trim())
        assertFalse(File(s.host, "b.txt").exists(), "the rejected commit's file must not arrive")
        // no working tree file touched beyond the commits; no worktree left behind
        assertEquals("", git(s.host, "status", "--porcelain"))
        assertEquals(1, git(s.host, "worktree", "list").lines().size)

        val base = SyncOutPlanner.branchBase(s.items.map { it.info.sha }, outcomes, s.items.last().info.sha, null)
        assertEquals(s.items.last().info.sha, base)
    }

    @Test
    fun `user as author with co-authored-by`() {
        val s = setup()
        val c1 = s.items.first()
        val outcomes = LinkedHashMap<String, CommitOutcome>()
        syncOut().applyBranch(s.hg, "main", listOf(c1), mapOf(c1.info.sha to CommitDecision.Accept(c1.info.message)), SyncOut.AuthorMode.MeWithCoAuthor, "Mia (agent) <agent@mia.invalid>", outcomes, ArrayList())
        assertEquals(CommitOutcome.Applied, outcomes[c1.info.sha])
        assertEquals("User", git(s.host, "log", "-1", "--format=%an", "main"))
        assertTrue(git(s.host, "log", "-1", "--format=%B", "main").contains("Co-Authored-By: Mia (agent) <agent@mia.invalid>"))
    }

    @Test
    fun `the declared model is credited in both author modes`() {
        for (mode in SyncOut.AuthorMode.entries) {
            File(tmp, "host").deleteRecursively(); File(tmp, "agent").deleteRecursively()
            val s = setup()
            val c1 = s.items.first()
            val outcomes = LinkedHashMap<String, CommitOutcome>()
            syncOut().applyBranch(s.hg, "main", listOf(c1), mapOf(c1.info.sha to CommitDecision.Accept(c1.info.message)), mode,
                "Mia (agent) <agent@mia.invalid>", outcomes, ArrayList(), modelIdent = "GPT-5 <noreply@openai.com>")
            assertEquals(CommitOutcome.Applied, outcomes[c1.info.sha])
            val body = git(s.host, "log", "-1", "--format=%B", "main")
            assertTrue(body.contains("Co-Authored-By: GPT-5 <noreply@openai.com>"), "$mode: $body")
            assertEquals(mode == SyncOut.AuthorMode.MeWithCoAuthor, body.contains("Co-Authored-By: Mia (agent)"), "$mode: $body")
        }
    }

    @Test
    fun `commit depending on a rejected one stops without dirtying the repository`() {
        val s = setup()
        val (c1, c2, c3) = s.items
        // c3 changes a.txt created by c1: once c1 is rejected, c3 cannot be applied
        val decisions = mapOf(c1.info.sha to CommitDecision.Reject, c2.info.sha to CommitDecision.Accept(c2.info.message), c3.info.sha to CommitDecision.Accept(c3.info.message))
        val outcomes = LinkedHashMap<String, CommitOutcome>()
        val errors = ArrayList<String>()
        syncOut().applyBranch(s.hg, "main", s.items, decisions, SyncOut.AuthorMode.KeepAgent, "x <x@y>", outcomes, errors)
        assertEquals(CommitOutcome.Applied, outcomes[c2.info.sha])
        assertEquals(CommitOutcome.Failed, outcomes[c3.info.sha])
        assertEquals(1, errors.size)
        assertEquals("", git(s.host, "status", "--porcelain"))
        assertFalse(File(s.host, "a.txt").exists())
        val base = SyncOutPlanner.branchBase(s.items.map { it.info.sha }, outcomes, c3.info.sha, null)
        assertEquals(c2.info.sha, base) // c3 stays pending
    }

    @Test
    fun `inactive branch uses a temporary worktree`() {
        val s = setup()
        git(s.host, "switch", "-q", "-c", "other")
        val c1 = s.items.first()
        val outcomes = LinkedHashMap<String, CommitOutcome>()
        syncOut().applyBranch(s.hg, "main", listOf(c1), mapOf(c1.info.sha to CommitDecision.Accept(c1.info.message)), SyncOut.AuthorMode.KeepAgent, "x <x@y>", outcomes, ArrayList())
        assertEquals(CommitOutcome.Applied, outcomes[c1.info.sha])
        assertEquals("other", s.hg.currentBranch())
        assertEquals("add a", git(s.host, "log", "-1", "--format=%s", "main"))
        assertFalse(File(s.host, "a.txt").exists(), "the active branch's working tree does not change")
        assertEquals(1, git(s.host, "worktree", "list").lines().size)
    }

    /** One agent commit on README.md over [initial], imported as in Mia; the host keeps [initial] committed. */
    private fun readmeCommit(initial: String, agentContent: String): Pair<Setup, CommitItem> {
        val s = setup()
        commitFile(s.host, "README.md", initial, "readme")
        git(s.agent, "pull", "-q", "--no-rebase", "--no-edit", "origin", "main")
        File(s.agent, "README.md").writeText(agentContent)
        git(s.agent, "commit", "-q", "-am", "agent readme")
        val bundle = File(tmp, "agent2.bundle")
        git(s.agent, "bundle", "create", bundle.path, "--branches")
        s.hg.fetchBundle(bundle)
        return s to CommitItem("main", s.hg.commit(git(s.agent, "rev-parse", "HEAD")), "")
    }

    private fun applyOne(s: Setup, c: CommitItem): Pair<CommitOutcome?, List<String>> {
        val outcomes = LinkedHashMap<String, CommitOutcome>()
        val errors = ArrayList<String>()
        syncOut().applyBranch(s.hg, "main", listOf(c), mapOf(c.info.sha to CommitDecision.Accept(c.info.message)), SyncOut.AuthorMode.KeepAgent, "x <x@y>", outcomes, errors)
        return outcomes[c.info.sha] to errors
    }

    @Test
    fun `uncommitted host changes the agent committed do not block the commit`() {
        // the user's work in progress went into the agent at the start, and the agent committed it with its own change
        val (s, c) = readmeCommit("one\ntwo\n", "one\nuser wip\ntwo\nagent\n")
        File(s.host, "README.md").writeText("one\nuser wip\ntwo\n")
        val (outcome, errors) = applyOne(s, c)
        assertEquals(CommitOutcome.Applied, outcome, errors.toString())
        assertTrue(errors.isEmpty(), errors.toString())
        assertEquals("one\nuser wip\ntwo\nagent\n", File(s.host, "README.md").readText())
        assertEquals("", git(s.host, "status", "--porcelain"))
        assertEquals("", git(s.host, "stash", "list"))
    }

    @Test
    fun `uncommitted host changes elsewhere in the file are kept`() {
        val (s, c) = readmeCommit("1\n2\n3\n4\n5\n6\n7\n8\n", "1\n2\n3\n4\n5\n6\n7\n8 agent\n")
        File(s.host, "README.md").writeText("1 user\n2\n3\n4\n5\n6\n7\n8\n")
        val (outcome, errors) = applyOne(s, c)
        assertEquals(CommitOutcome.Applied, outcome, errors.toString())
        assertEquals("1\n2\n3\n4\n5\n6\n7\n8 agent\n", git(s.host, "show", "HEAD:README.md") + "\n")
        assertEquals("1 user\n2\n3\n4\n5\n6\n7\n8 agent\n", File(s.host, "README.md").readText(), "the user's change is still uncommitted")
        assertEquals("", git(s.host, "stash", "list"))
    }

    @Test
    fun `clashing uncommitted host changes stay in the stash`() {
        val (s, c) = readmeCommit("one\n", "agent\n")
        File(s.host, "README.md").writeText("user\n")
        val (outcome, errors) = applyOne(s, c)
        assertEquals(CommitOutcome.Applied, outcome)
        assertTrue(errors.single().contains("git stash pop"), errors.toString())
        assertEquals("agent\n", File(s.host, "README.md").readText())
        assertEquals("", git(s.host, "status", "--porcelain"))
        assertEquals("user\n", git(s.host, "show", "stash@{0}:README.md") + "\n")
    }

    @Test
    fun `an earlier version brought by a review and not edited since gives way to the agent's commit`() {
        // an earlier review applied the agent's uncommitted "agent v1"; the agent then rewrote the line and committed
        val (s, c) = readmeCommit("one\n", "agent v2\n")
        val readme = File(s.host, "README.md").apply { writeText("agent v1\n") }
        val outcomes = LinkedHashMap<String, CommitOutcome>()
        val errors = ArrayList<String>()
        val notes = ArrayList<String>()
        syncOut().applyBranch(
            s.hg, "main", listOf(c), mapOf(c.info.sha to CommitDecision.Accept(c.info.message)), SyncOut.AuthorMode.KeepAgent, "x <x@y>",
            outcomes, errors, base = mapOf("README.md" to hashOf(readme)!!), notes = notes,
        )
        assertEquals(CommitOutcome.Applied, outcomes[c.info.sha])
        assertTrue(errors.isEmpty(), errors.toString())
        assertTrue(notes.single().contains("README.md"), notes.toString())
        assertEquals("agent v2\n", readme.readText())
        assertEquals("", git(s.host, "status", "--porcelain"))
        assertEquals("", git(s.host, "stash", "list"), "nothing of the user's to keep")
    }

    @Test
    fun `refuses when there are staged changes`() {
        val s = setup()
        File(s.host, "README.md").writeText("user change\n")
        git(s.host, "add", "README.md")
        val c1 = s.items.first()
        val outcomes = LinkedHashMap<String, CommitOutcome>()
        val errors = ArrayList<String>()
        syncOut().applyBranch(s.hg, "main", listOf(c1), mapOf(c1.info.sha to CommitDecision.Accept(c1.info.message)), SyncOut.AuthorMode.KeepAgent, "x <x@y>", outcomes, errors)
        assertEquals(CommitOutcome.Failed, outcomes[c1.info.sha])
        assertTrue(errors.single().contains("staged changes"))
        assertEquals("first", git(s.host, "log", "-1", "--format=%s"))
    }
}
