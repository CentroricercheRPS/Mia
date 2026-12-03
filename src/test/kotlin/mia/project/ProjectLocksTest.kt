package mia.project

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProjectLocksTest {
    private val root: File = Files.createTempDirectory("mia-locks").toFile()
    private fun locks() = ProjectLocks { File(root, it).apply { mkdirs() } }

    @Test
    fun `a second instance cannot take a project another holds`() {
        val a = locks()
        val b = locks()
        assertTrue(a.acquire("p"))
        assertTrue(a.acquire("p"), "re-entrant in the same instance")
        assertFalse(b.acquire("p"))
        assertTrue(b.heldElsewhere("p"))
        assertEquals(ProcessHandle.current().pid(), b.holder("p")?.first, "the other instances can tell which process holds it")
        assertFalse(a.heldElsewhere("p"), "its own lock does not block it")
        assertTrue(b.acquire("q"), "other projects stay free")
        a.release("p")
        assertFalse(b.heldElsewhere("p"))
        assertTrue(b.acquire("p"))
    }

    @Test
    fun `releaseAllExcept keeps only the given projects`() {
        val a = locks()
        val b = locks()
        a.acquire("p"); a.acquire("q")
        a.releaseAllExcept(setOf("q"))
        assertFalse(a.holds("p"))
        assertTrue(a.holds("q"))
        assertTrue(b.acquire("p"))
        assertFalse(b.acquire("q"))
    }

    @Test
    fun `a project without a folder is never reported as locked`() {
        assertFalse(ProjectLocks { File(root, "missing-$it") }.heldElsewhere("x"))
    }
}
