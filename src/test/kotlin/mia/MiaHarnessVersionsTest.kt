package mia

import mia.core.MiaHome
import mia.project.FolderBinding
import mia.project.GlobalConfig
import mia.project.HarnessRef
import mia.project.Mirror
import mia.project.Project
import mia.project.ProjectStore
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith

class MiaHarnessVersionsTest {
    private val home = MiaHome(Files.createTempDirectory("mia-home").toFile())
    private val store = ProjectStore(home)

    private fun project(name: String, harness: HarnessRef?, mirror: String? = null) =
        Project(name = name, folders = listOf(FolderBinding("app", "/home/u/app", "/workspace/app")), harness = harness, mirror = Mirror(mirror))

    @Test
    fun `versions pinned in old projects move to the global configuration`() {
        store.saveGlobal(GlobalConfig(harnessVersions = mapOf("codex" to "0.60.0")))
        store.save(project("old", HarnessRef("claude-code", "2.1.0"), mirror = "https://old.example/npm/"))
        File(home.projectDir("old"), "project.yaml").setLastModified(1_000_000_000_000)
        store.save(project("recent", HarnessRef("claude-code", "2.1.5"), mirror = "https://nexus.example/npm/"))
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
        // installs used the project mirror: the most recent one becomes the harness mirror
        assertEquals("https://nexus.example/npm/", mia.global.harnessMirror)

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

    @Test
    fun `the install mirror is global and must be a URL`() {
        val mia = Mia(home)
        mia.setHarnessMirror(" https://nexus.example/npm/ ")
        assertEquals("https://nexus.example/npm/", mia.global.harnessMirror)
        assertFailsWith<Exception> { mia.setHarnessMirror("nexus.example") }
        mia.setHarnessMirror("")
        assertNull(mia.global.harnessMirror)
    }
}
