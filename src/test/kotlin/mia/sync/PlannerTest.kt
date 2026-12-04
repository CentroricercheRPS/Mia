package mia.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlannerTest {
    private val base = mapOf("a" to "1", "b" to "1", "c" to "1", "d" to "1", "e" to "1")

    // host: changes a, deletes b, adds n; agent: changes c, deletes d; both change e (differently) and f (identically)
    private val host = mapOf("a" to "2", "c" to "1", "d" to "1", "e" to "H", "n" to "1", "f" to "X")
    private val agent = mapOf("a" to "1", "b" to "1", "c" to "2", "e" to "A", "f" to "X")

    @Test
    fun `sync in copies host changes and keeps agent changes`() {
        val states = ThreeWay.compare(base, host, agent)
        val plan = SyncInPlanner.plan(states)
        assertEquals(listOf("a", "n"), plan.copy.sorted())
        assertEquals(listOf("b"), plan.delete)
        assertEquals(listOf("c", "d"), plan.pending.map { it.path }.sorted())
        assertEquals(listOf("e"), plan.conflicts.map { it.path })
        assertEquals(listOf("f"), plan.converged.map { it.path })
    }

    @Test
    fun `conflict choices and new base`() {
        val states = ThreeWay.compare(base, host, agent)
        val plan = SyncInPlanner.plan(states)
        val (copyH, _) = SyncInPlanner.resolve(plan, mapOf("e" to InConflictChoice.Host))
        assertTrue("e" in copyH)
        val (copyA, _) = SyncInPlanner.resolve(plan, mapOf("e" to InConflictChoice.Agent))
        assertTrue("e" !in copyA)

        val nb = SyncInPlanner.newBase(base, states, (copyA + plan.delete).toSet())
        assertEquals("2", nb["a"]) // aligned with the host
        assertNull(nb["b"]) // deleted
        assertEquals("1", nb["c"]) // pending agent change: base unchanged
        assertEquals("1", nb["e"]) // conflict kept by the agent: stays pending
        assertEquals("X", nb["f"]) // converged
    }

    @Test
    fun `first sync with an empty volume copies everything`() {
        val h = mapOf("x" to "1", "y/z" to "2")
        val plan = SyncInPlanner.plan(ThreeWay.compare(emptyMap(), h, emptyMap()))
        assertEquals(listOf("x", "y/z"), plan.copy)
        assertTrue(plan.conflicts.isEmpty())
    }

    @Test
    fun `sync out proposes only agent changes, filtered by git`() {
        val states = ThreeWay.compare(base, host, agent)
        val sens = SensitivePaths(listOf("pom.xml"))
        val all = SyncOutPlanner.files(states, null, sens)
        assertEquals(listOf("c", "d", "e"), all.map { it.path })
        assertTrue(all.first { it.path == "e" }.conflict)
        assertEquals(FileKind.Deleted, all.first { it.path == "d" }.kind)
        val onlyUncommitted = SyncOutPlanner.files(states, setOf("c"), sens)
        assertEquals(listOf("c"), onlyUncommitted.map { it.path })
        val knownCommits = SyncOutPlanner.files(states, setOf("c"), sens, committed = setOf("d", "e"))
        assertEquals(listOf("c"), knownCommits.map { it.path }, "files in the commits under review are reviewed as commits")
    }

    @Test
    fun `changes an earlier review brought to the host and the agent undid without a commit are listed`() {
        // an earlier review applied: tmp.txt (new, untracked), m.txt (edited), gone.txt (deleted); base = agent then
        val base = mapOf("tmp.txt" to "t1", "m.txt" to "m1", "kept.txt" to "k0")
        val host = mapOf("tmp.txt" to "t1", "m.txt" to "m1", "kept.txt" to "k0")
        // the agent then removed tmp.txt, ran `git checkout m.txt gone.txt`; none of it shows in git status
        val agent = mapOf("m.txt" to "m0", "gone.txt" to "g0", "kept.txt" to "k0")
        val files = SyncOutPlanner.files(ThreeWay.compare(base, host, agent), emptySet(), SensitivePaths(emptyList()), committed = emptySet())
        assertEquals(mapOf("gone.txt" to FileKind.Added, "m.txt" to FileKind.Modified, "tmp.txt" to FileKind.Deleted), files.associate { it.path to it.kind })
    }

    @Test
    fun `a file the agent committed after an earlier review is left to its commit`() {
        val base = mapOf("tmp.txt" to "t1")
        val agent = mapOf("tmp.txt" to "t2")
        val files = SyncOutPlanner.files(ThreeWay.compare(base, base, agent), emptySet(), SensitivePaths(emptyList()), committed = setOf("tmp.txt"))
        assertTrue(files.isEmpty())
    }

    @Test
    fun `new base after sync out respects deferred files`() {
        val states = ThreeWay.compare(base, host, agent)
        val nb = SyncOutPlanner.newBase(base, states, deferred = setOf("d"))
        assertEquals("2", nb["c"]) // applied or rejected: base = agent
        assertEquals("1", nb["d"]) // deferred: unchanged
        assertEquals("A", nb["e"])
        assertEquals("1", nb["a"]) // files changed only on the host: the base does not change
    }

    @Test
    fun `branch base stops at the first deferred commit`() {
        val commits = listOf("c1", "c2", "c3")
        val o = mapOf("c1" to CommitOutcome.Applied, "c2" to CommitOutcome.Deferred, "c3" to CommitOutcome.Applied)
        assertEquals("c1", SyncOutPlanner.branchBase(commits, o, "tip", "old"))
        assertEquals("tip", SyncOutPlanner.branchBase(commits, commits.associateWith { CommitOutcome.Rejected }, "tip", "old"))
        assertEquals("old", SyncOutPlanner.branchBase(commits, mapOf("c1" to CommitOutcome.Failed), "tip", "old"))
        assertEquals("tip", SyncOutPlanner.branchBase(emptyList(), emptyMap(), "tip", "old"))
    }

    @Test
    fun `branch plan`() {
        val base = mapOf("main" to "m1", "feat" to "f1", "old" to "o1", "agentdel" to "d1", "both" to "b1")
        val host = mapOf("main" to "m2", "feat" to "f1", "both" to "b2", "new" to "n1", "agentdel" to "d1")
        val agent = mapOf("main" to "m1", "feat" to "f2", "old" to "o1", "both" to "b3", "mine" to "x1")
        val p = BranchPlanner.plan(base, host, agent)
        assertEquals(mapOf("main" to "m2", "new" to "n1", "agentdel" to "d1"), p.set)
        assertEquals(listOf("old"), p.delete)
        assertEquals(listOf("feat", "mine").sorted(), p.pending.sorted())
        assertEquals(listOf("both"), p.diverged)
        assertEquals("m2", p.newBase["main"])
        assertEquals("f1", p.newBase["feat"])
        assertNull(p.newBase["old"])
        assertEquals("b1", p.newBase["both"])
    }

    @Test
    fun `trailer co-authored-by`() {
        val m = SyncOutPlanner.withCoAuthor("Title\n\nBody\n", "Mia (agent) <agent@mia.invalid>")
        assertEquals("Title\n\nBody\n\nCo-Authored-By: Mia (agent) <agent@mia.invalid>\n", m)
        val again = SyncOutPlanner.withCoAuthor(m, "Mia (agent) <agent@mia.invalid>")
        assertEquals(m, again)
        val withTrailers = SyncOutPlanner.withCoAuthor("Title\n\nRefs: #1\n", "X <x@y>")
        assertEquals("Title\n\nRefs: #1\nCo-Authored-By: X <x@y>\n", withTrailers)
    }

    @Test
    fun `a model already credited by the harness is not added twice`() {
        val msg = "Fix\n\nCo-authored-by: gpt-5-codex <NoReply@OpenAI.com>\n"
        assertEquals(msg, SyncOutPlanner.withCoAuthor(msg, "GPT-5 <noreply@openai.com>"))
        val two = SyncOutPlanner.withCoAuthor(SyncOutPlanner.withCoAuthor("Fix\n", "Mia (agent) <agent@mia.invalid>"), "GPT-5 <noreply@openai.com>")
        assertEquals("Fix\n\nCo-Authored-By: Mia (agent) <agent@mia.invalid>\nCo-Authored-By: GPT-5 <noreply@openai.com>\n", two)
    }

    @Test
    fun `models are typed as name and company address`() {
        assertEquals(mia.harness.ModelRef("Kimi K2", "noreply@moonshot.ai"), mia.harness.ModelRef.parse(" Kimi K2 <noreply@moonshot.ai> "))
        assertEquals(null, mia.harness.ModelRef.parse("GPT-5"))
        assertEquals(null, mia.harness.ModelRef.parse("GPT-5 <not an address>"))
        assertEquals(null, mia.harness.ModelRef.parse("x\ny <a@b.com>"), "no line breaks: it ends up in a commit message")
    }
    @Test
    fun `manifest from helper output rejects dangerous paths`() {
        val m = ManifestIO.parse("abc\t./src/A.kt\nL:../x\tlink\nzzz\t../outside\nyyy\t/absolute\n")
        assertEquals(mapOf("src/A.kt" to "abc", "link" to "L:../x"), m)
    }

    @Test
    fun `sensitive files`() {
        val s = SensitivePaths(mia.stack.JavaStack.sensitive)
        assertTrue(s.isSensitive("pom.xml"))
        assertTrue(s.isSensitive("module/build.gradle.kts"))
        assertTrue(s.isSensitive(".github/workflows/ci.yml"))
        assertTrue(s.isSensitive("gradle/wrapper/gradle-wrapper.properties"))
        assertTrue(s.isSensitive("scripts/deploy.sh"))
        assertTrue(!s.isSensitive("src/main/java/App.java"))
    }

    @Test
    fun `rsync filter`() {
        val f = mia.project.FolderBinding("app", "/x", "/workspace/app", git = mia.project.GitMode.Exclude)
        val rules = SyncFilter.rules(f, listOf("target/"))
        assertTrue(rules.contains("- /.git/"))
        assertTrue(rules.contains("- *.pem"))
        assertTrue(rules.contains("- target/"))
        assertTrue(rules.contains(":- .gitignore"))
        val g = SyncFilter.rules(f.copy(git = mia.project.GitMode.In), emptyList())
        assertTrue(!g.contains(":- .gitignore"))
        // secrets come before the .gitignore merge (first matching rule wins)
        assertTrue(rules.indexOf("- .env") < rules.indexOf(":- .gitignore"))
    }
}
