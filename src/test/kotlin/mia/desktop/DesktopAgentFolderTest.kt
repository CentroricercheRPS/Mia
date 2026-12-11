package mia.desktop

import mia.core.Os
import mia.core.Proc
import mia.project.FolderBinding
import mia.project.Isolation
import mia.project.Project
import mia.project.ProjectPaths
import mia.sync.CommitDecision
import mia.sync.CommitOutcome
import mia.sync.FileDecision
import mia.sync.Progress
import mia.sync.SyncIn
import mia.sync.SyncOut
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Desktop mode end to end, with the helper running as the current user: the same script that, in Mia, runs as
 * the agent's Windows user. Windows only (PowerShell).
 */
class DesktopAgentFolderTest {
    private val tmp: File = Files.createTempDirectory("mia-desktop").toFile()
    private val env = mapOf(
        "GIT_AUTHOR_NAME" to "Mia (agent)", "GIT_AUTHOR_EMAIL" to "agent@mia.invalid",
        "GIT_COMMITTER_NAME" to "Mia (agent)", "GIT_COMMITTER_EMAIL" to "agent@mia.invalid",
    )

    @AfterTest
    fun cleanup() {
        // junctions first, so that deleting the tree never enters them
        tmp.walkTopDown().filter { DesktopAgentFolder.isLink(it.toPath()) }.toList().forEach { Files.delete(it.toPath()) }
        tmp.deleteRecursively()
    }

    private fun git(dir: File, vararg args: String): String {
        val r = Proc.run(listOf("git", "-C", dir.path) + args, env = env)
        check(r.ok) { "git ${args.joinToString(" ")}: ${r.err}" }
        return r.out.trim()
    }

    private fun write(dir: File, path: String, text: String) = File(dir, path).apply { parentFile.mkdirs() }.writeText(text)

    private val quiet = Progress {}

    @Test
    fun `sync in, agent work and review go through the helper`() {
        if (!Os.isWindows) return
        val host = File(tmp, "host").apply { mkdirs() }
        git(host, "init", "-q", "-b", "main")
        git(host, "config", "core.autocrlf", "false")
        git(host, "config", "user.name", "User")
        git(host, "config", "user.email", "user@example.com")
        git(host, "config", "credential.helper", "store")
        git(host, "remote", "add", "origin", "https://someone:secret-token@example.com/repo.git")
        write(host, "README.md", "hello\n")
        write(host, "src/a.txt", "A\n")
        write(host, ".gitignore", "build/\n")
        git(host, "add", ".")
        git(host, "commit", "-q", "-m", "first")
        write(host, ".env", "PASSWORD=x\n")
        write(host, "build/out.bin", "junk\n")

        val agentDir = File(tmp, "agent-root/proj/app")
        File(tmp, "agent-root/proj").mkdirs()
        val script = HelperScript.install(File(tmp, "mia-agent.ps1"))
        val runner = SameUserRunner(script)
        val folder = FolderBinding("app", host.path, "/workspace/app")
        val project = Project("proj", listOf(folder), isolation = Isolation.WindowsUser)
        val paths = ProjectPaths(File(tmp, "proj"))
        val f = DesktopAgentFolder(project, folder, runner, runner, agentDir.path, paths.work("app"), emptyList())

        // --- sync in
        val sin = SyncIn(paths)
        val prepared = sin.prepare(f, quiet)
        assertEquals(setOf(".gitignore", "README.md", "src/a.txt"), prepared.plan.copy.toSet())
        sin.apply(prepared, emptyMap(), quiet)
        assertEquals("A\n", File(agentDir, "src/a.txt").readText())
        assertFalse(File(agentDir, ".env").exists(), "excluded secrets never reach the agent")
        assertFalse(File(agentDir, "build").exists(), "ignored files never reach the agent")
        val cfg = File(agentDir, ".git/config").readText()
        assertFalse("credential" in cfg, cfg)
        assertFalse("secret-token" in cfg, cfg)
        assertTrue("https://example.com/repo.git" in cfg, cfg)

        // --- the agent works: a commit, an uncommitted file, and a junction to the host folder
        write(agentDir, "src/a.txt", "A2\n")
        git(agentDir, "commit", "-q", "-am", "change a")
        write(agentDir, "new.txt", "N\n")
        val junction = File(agentDir, "peek")
        val mk = Proc.run(listOf("cmd.exe", "/d", "/c", "mklink", "/J", junction.path, host.path))
        check(mk.ok) { mk.out + mk.err }

        // --- review
        val sout = SyncOut(paths)
        val review = sout.prepare(f, quiet)
        assertEquals(listOf("change a"), review.commits.map { it.info.subject })
        assertEquals(listOf("new.txt"), review.files.map { it.path }, "the junction is never followed into the host folder")
        assertTrue("+N" in f.snapshotDiff("new.txt", review.snapshot))

        val result = sout.apply(
            review,
            review.commits.associate { it.info.sha to CommitDecision.Accept(it.info.message) },
            review.files.associate { it.path to FileDecision.Apply },
            SyncOut.AuthorMode.KeepAgent,
            quiet,
        )
        assertEquals(listOf(CommitOutcome.Applied), result.commitOutcomes.values.toList(), result.commitErrors.toString())
        assertEquals("A2\n", File(host, "src/a.txt").readText())
        assertEquals("N\n", File(host, "new.txt").readText())
        assertFalse(File(host, "peek").exists())
    }

    @Test
    fun `the helper rejects paths outside the folder and does not write through links`() {
        if (!Os.isWindows) return
        val root = File(tmp, "agent").apply { mkdirs() }
        val outside = File(tmp, "outside").apply { mkdirs() }
        val runner = SameUserRunner(HelperScript.install(File(tmp, "mia-agent.ps1")))
        Proc.run(listOf("cmd.exe", "/d", "/c", "mklink", "/J", File(root, "j").path, outside.path)).let { check(it.ok) { it.err } }
        val frames = Frames.encode(sequenceOf(
            Frames.Entry("../escape.txt", "x".toByteArray()),
            Frames.Entry("j/inside.txt", "x".toByteArray()),
            Frames.Entry("C:/abs.txt", "x".toByteArray()),
            Frames.Entry("ok/fine.txt", "fine".toByteArray()),
        ))
        val r = runner.run("put", root.path, input = frames)
        assertTrue(r.ok, r.err)
        assertFalse(File(tmp, "escape.txt").exists())
        assertFalse(File(outside, "inside.txt").exists())
        assertEquals("fine", File(root, "ok/fine.txt").readText())
        val listed = runner.run("list", root.path, listOf("all")).text.split('\u0000').filter { it.isNotEmpty() }.toSet()
        assertEquals(setOf("F ok/fine.txt", "L j"), listed)
        val got = Frames.decode(runner.run("get", root.path, input = "j/x\u0000ok/fine.txt\u0000".toByteArray()).out)
        assertNull(got.first { it.path == "j/x" }.data)
    }


    @Test
    fun `the launcher relays binary data and odd paths to the helper`() {
        if (!Os.isWindows) return
        // an empty user: the launcher starts the helper without credentials, as the current user
        val setup = DesktopSetup(mia.core.MiaHome(File(tmp, "home")), mia.project.DesktopConfig(root = File(tmp, "r").path))
        val runner = CredentialRunner(HelperScript.install(File(tmp, "mia-agent.ps1")), "", setup.credFile, setup.installLauncher())
        val root = File(tmp, "it's a root & dir").apply { mkdirs() }
        val blob = ByteArray(300_000) { (it * 31).toByte() }
        runner.run("put", root.path, input = Frames.encode(sequenceOf(Frames.Entry("d/bin.dat", blob)))).let { assertTrue(it.ok, "${it.code}: ${it.err}") }
        val back = Frames.decode(runner.run("get", root.path, input = "d/bin.dat\u0000".toByteArray()).out)
        assertTrue(blob.contentEquals(back.single().data))
        val probe = runner.run("probe", root.path, listOf(System.getProperty("user.home"), File(tmp, "nope").path)).text
        assertTrue("writable\t${root.path}" in probe, probe)
        assertTrue("missing\t${File(tmp, "nope").path}" in probe, probe)
    }
    @Test
    fun `frames from the helper are checked`() {
        val ok = Frames.encode(sequenceOf(Frames.Entry("a", "1".toByteArray()), Frames.Entry("b", null)))
        assertEquals(listOf("a", "b"), Frames.decode(ok).map { it.path })
        assertFailsWith<mia.core.MiaException> { Frames.decode(ok.copyOf(ok.size - 3)) }
        assertFalse(DesktopAgentFolder.safe("../x"))
        assertFalse(DesktopAgentFolder.safe("a\\b"))
        assertFalse(DesktopAgentFolder.safe("x:stream"))
        assertTrue(DesktopAgentFolder.safe("a/b.txt"))
    }

    @Test
    fun `exclusions follow rsync rules`() {
        val f = ExcludeFilter(listOf("/.git/", ".git", "*.agent", ".env", ".env.*", "node_modules/", "/dist", "docs/*.tmp", "id_rsa*"))
        assertTrue(f.excluded(".env"))
        assertTrue(f.excluded("sub/.env.local"))
        assertTrue(f.excluded("a/node_modules/x/y.js"))
        assertFalse(f.excluded("node_modules"), "a file named like a dir-only pattern stays")
        assertTrue(f.excluded("dist/app.js"))
        assertFalse(f.excluded("src/dist/app.js"), "anchored patterns match only at the root")
        assertTrue(f.excluded("docs/a.tmp"))
        assertTrue(f.excluded("x/docs/a.tmp"))
        assertFalse(f.excluded("docs/sub/a.tmp"))
        assertTrue(f.excluded("keys/id_rsa.pub"))
        assertTrue(f.excluded("a.txt.agent"))
        assertFalse(f.excluded("src/main.kt"))
    }
}
