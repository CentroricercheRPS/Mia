package mia

import mia.core.MiaHome
import mia.project.FolderBinding
import mia.project.GlobalConfig
import mia.project.HarnessRef
import mia.project.Project
import mia.project.ProjectStore
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MiaHarnessVersionsTest {
    private val home = MiaHome(Files.createTempDirectory("mia-home").toFile())
    private val store = ProjectStore(home)

    private fun project(name: String, harness: HarnessRef?) =
        Project(name = name, folders = listOf(FolderBinding("app", "/home/u/app", "/workspace/app")), harness = harness)

    @Test
    fun `versions pinned in old projects move to the global configuration`() {
        store.saveGlobal(GlobalConfig(harnessVersions = mapOf("codex" to "0.60.0")))
        store.save(project("old", HarnessRef("claude-code", "2.1.0")))
        File(home.projectDir("old"), "project.yaml").setLastModified(1_000_000_000_000)
        store.save(project("recent", HarnessRef("claude-code", "2.1.5")))
        store.save(project("other", HarnessRef("codex", "0.50.0")))
        store.save(project("none", null))

        val mia = Mia(home)

        // the most recently saved project wins; an existing global version is kept
        assertEquals(mapOf("codex" to "0.60.0", "claude-code" to "2.1.5"), mia.global.harnessVersions)
        assertEquals(HarnessRef("claude-code", null), store.load("old").harness)
        assertEquals(HarnessRef("claude-code", null), store.load("recent").harness)
        assertEquals(HarnessRef("codex", null), store.load("other").harness)
        assertNull(store.load("none").harness)
        assertEquals("2.1.5", mia.activeVersion("claude-code"))

        // running again changes nothing
        Mia(home)
        assertEquals(mapOf("codex" to "0.60.0", "claude-code" to "2.1.5"), store.loadGlobal().harnessVersions)
    }

    @Test
    fun `the harness chosen for a session becomes the project default`() {
        store.save(project("p", HarnessRef("claude-code")))
        val mia = Mia(home)
        val np = mia.rememberHarness(store.load("p"), "codex")
        assertEquals(HarnessRef("codex"), np.harness)
        assertEquals(HarnessRef("codex"), store.load("p").harness)
    }
}
