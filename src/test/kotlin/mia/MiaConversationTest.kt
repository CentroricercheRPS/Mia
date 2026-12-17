package mia

import mia.core.MiaHome
import mia.harness.ModelCatalog
import mia.harness.ModelRef
import mia.project.FolderBinding
import mia.project.GlobalConfig
import mia.project.HarnessRef
import mia.project.Project
import mia.project.ProjectStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MiaConversationTest {
    private val home = MiaHome(Files.createTempDirectory("mia-home").toFile())
    private val store = ProjectStore(home)
    private val p = Project(name = "p", folders = listOf(FolderBinding("app", "/home/u/app", "/workspace/app")), harness = HarnessRef("claude-code"))
    private val volumes = { _: String -> true }

    private fun mia(): Mia {
        store.save(p)
        store.saveGlobal(GlobalConfig(harnessVersions = mapOf("claude-code" to "2.1.0", "codex" to "0.60.0")))
        return Mia(home)
    }

    @Test
    fun `the previous conversation can be continued only with the same harness and no sync since`() {
        val mia = mia()
        assertFalse(mia.canResume(p, "claude-code", volumes), "no conversation opened yet")

        mia.rememberConversation(p, "claude-code")
        assertEquals("claude-code", mia.lastConversation(p))
        assertTrue(mia.canResume(p, "claude-code", volumes))
        assertFalse(mia.canResume(p, "codex", volumes), "another harness starts a new conversation")
        assertFalse(mia.canResume(p, "claude-code") { false }, "the agent's volumes are gone")

        // a sync in changes the agent's repository: the conversation no longer matches it
        mia.forgetConversation(p)
        assertNull(mia.lastConversation(p))
        assertFalse(mia.canResume(p, "claude-code", volumes))
    }

    @Test
    fun `a harness without resume arguments can continue too, opening as usual`() {
        val mia = mia()
        mia.rememberConversation(p, "qwen-code")
        assertTrue(mia.canResume(p, "qwen-code", volumes))
    }

    @Test
    fun `an active version older than the descriptor's minVersion counts as not installed`() {
        val mia = mia()
        val oc = p.copy(harness = HarnessRef("opencode"))
        store.saveGlobal(GlobalConfig(harnessVersions = mapOf("opencode" to "1.19.6")))
        assertNull(mia.generator.resolveHarness(oc).harness?.version, "opencode 1.x was another package")
        assertNull(mia.activeVersion("opencode"), "the next installation becomes the active version")
        assertTrue(runCatching { mia.useHarness("opencode", "1.19.6") }.exceptionOrNull()?.message.orEmpty().contains("older than 2.0.0"))
        store.saveGlobal(GlobalConfig(harnessVersions = mapOf("opencode" to "2.4.4")))
        assertEquals("2.4.4", mia.generator.resolveHarness(oc).harness?.version)
    }

    @Test
    fun `the host terminal's colours reach the harness, plain names only`() {
        val env = mapOf("TERM" to "xterm-256color", "COLORTERM" to "truecolor", "TERM_PROGRAM" to "x; rm -rf /", "HOME" to "/home/u")
        assertEquals(listOf("-e", "TERM=xterm-256color", "-e", "COLORTERM=truecolor"), mia().terminalEnv(env))
    }

    @Test
    fun `the cleanup takes Mia's volumes and never someone else's`() {
        val all = listOf(
            "mia-p-f-app" to "mia.project=p",
            "mia-hstate-codex" to "mia.harness=codex",
            "mia-cache-m2" to "mia.kind=cache",
            "mia-p-proxylog" to "com.docker.compose.project=mia-p,com.docker.compose.volume=proxylog",
            "mia-old-f-x" to "",                    // a project deleted without its volumes, unlabelled
            "mia-gone-f-x" to "mia.project=gone",   // a project deleted without its volumes, labelled
            "mia-data" to "",                       // not Mia's: same prefix, no labels
            "postgres" to "com.docker.compose.project=shop",
        )
        assertEquals(
            listOf("mia-p-f-app", "mia-hstate-codex", "mia-cache-m2", "mia-p-proxylog", "mia-old-f-x", "mia-gone-f-x"),
            mia().purgeTargets(all, setOf("mia-old-f-x")),
        )
    }

    @Test
    fun `resuming adds the harness's resume arguments`() {
        val mia = mia()
        assertEquals(listOf("claude"), mia.harnessCommand(p))
        assertEquals(listOf("claude", "--continue"), mia.harnessCommand(p, resume = true))
        assertEquals(listOf("codex", "resume", "--last"), mia.harnessCommand(p.copy(harness = HarnessRef("codex")), resume = true))
    }

    @Test
    fun `models come from the built-in list, by the harness's families, and must be declared`() {
        val mia = mia()
        assertTrue(mia.models.modelsOf(listOf("gpt")).isNotEmpty())
        assertFalse(java.io.File(mia.home.root, "models.txt").exists(), "the list is not a user file")
        val parsed = ModelCatalog.parse(
            """
            # comment
            [gpt] noreply@openai.com
            GPT-9
            GPT-9 <noreply@openai.com>
            [gemini] noreply@google.com
            Gemini 9 Pro
            [other]
            Model X <x@example.com>
            no email here
            """.trimIndent(),
        )
        assertEquals(listOf("GPT-9"), parsed.families.getValue("gpt").models.map { it.name }, "duplicates are dropped")
        assertEquals(1, parsed.problems.size, parsed.problems.toString())
        val catalog = ModelCatalog("[gpt] noreply@openai.com\nGPT-9\n[gemini] noreply@google.com\nGemini 9 Pro\n")
        assertEquals(listOf("GPT-9", "Gemini 9 Pro"), catalog.modelsOf(listOf("gpt", "gemini", "missing")).map { it.name })

        val codex = p.copy(harness = HarnessRef("codex"))
        assertEquals(listOf("gpt"), mia.modelFamiliesOf(codex))
        assertTrue(mia.modelRequired(codex))
        assertEquals(null, mia.modelCoAuthor(codex))
        val gpt9 = ModelRef("GPT-9", "noreply@openai.com")
        mia.declareModel(codex, gpt9)
        assertEquals(gpt9, mia.modelCoAuthor(codex))

        assertFalse(mia.modelRequired(p), "Claude Code credits itself")
        assertEquals(null, mia.modelCoAuthor(p))
        assertFailsWith<Exception> { mia.setHarnessModel("claude-code", gpt9) }
        assertFalse(mia.modelRequired(p.copy(harness = null)), "a shell session: the commits are the user's")
    }

    @Test
    fun `in WSL, folders on Windows drives are recognized and explained`() {
        for (p in listOf("/mnt/c", "/mnt/c/", "/mnt/d/src/app", "/mnt/C/x")) assertTrue(mia.core.Os.onWindowsDrive(p), p)
        for (p in listOf("/home/u/src/app", "/mnt", "/mnt/wsl/x", "/mnt/cdrom", "/srv/mnt/c")) assertFalse(mia.core.Os.onWindowsDrive(p), p)
        val w = windowsDriveWarning("/mnt/c/src/app")
        assertTrue("9P" in w && "\\\\wsl.localhost\\" in w, w)
        assertTrue("systemctl enable --now docker" in wslDockerHint(true))
        assertTrue("systemd=true" in wslDockerHint(false) && "service docker start" in wslDockerHint(false))
    }
}
