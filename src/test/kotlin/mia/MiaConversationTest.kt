package mia

import mia.core.MiaHome
import mia.project.FolderBinding
import mia.project.GlobalConfig
import mia.project.HarnessRef
import mia.project.Project
import mia.project.ProjectStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun `resuming adds the harness's resume arguments`() {
        val mia = mia()
        assertEquals(listOf("claude"), mia.harnessCommand(p))
        assertEquals(listOf("claude", "--continue"), mia.harnessCommand(p, resume = true))
        assertEquals(listOf("codex", "resume", "--last"), mia.harnessCommand(p.copy(harness = HarnessRef("codex")), resume = true))
    }
}
