package mia.sync

import mia.project.ProjectPaths
import mia.project.ProjectLocks
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SnapshotTest {
    private val dir: File = Files.createTempDirectory("mia-snap").toFile()

    @Test
    fun `the review takes the agent side from the picture, not from the earlier manifest`() {
        val states = listOf(
            FileState("a.txt", base = "h0", host = "h0", agent = "h1"),   // changed again before the picture: h2
            FileState("b.txt", base = "h0", host = "h0", agent = "h1"),   // gone before the picture
            FileState("c.txt", base = "h0", host = "h0", agent = "h0"),   // not listed: untouched
        )
        val out = SyncOut(ProjectPaths(dir)).withPicture(states, setOf("a.txt", "b.txt"), mapOf("a.txt" to "h2", "b.txt" to null))
        assertEquals("h2", out.single { it.path == "a.txt" }.agent)
        assertNull(out.single { it.path == "b.txt" }.agent)
        assertEquals("h0", out.single { it.path == "c.txt" }.agent)
    }

    @Test
    fun `pictured files are hashed like the helper's manifest`() {
        val f = File(dir, "x.txt").apply { writeText("hello\n") }
        // sha256sum of "hello\n"
        assertEquals("5891b5b522d5df086d0ff0b110fbd9d21bb4fc7163af34d08286a2e846f6be03", hashOf(f))
        assertNull(hashOf(File(dir, "missing")))
    }

    @Test
    fun `a review can run while another instance holds the session, but only one review at a time`() {
        val root = Files.createTempDirectory("mia-locks").toFile()
        fun session() = ProjectLocks { File(root, it).apply { mkdirs() } }
        fun review() = ProjectLocks("review") { File(root, it).apply { mkdirs() } }
        val agentAtWork = session()
        assertTrue(agentAtWork.acquire("p"))
        val second = review()
        assertTrue(second.acquire("p"), "the session lock does not block a review")
        assertTrue(review().heldElsewhere("p"), "a third Mia cannot review at the same time")
    }
}

class WrapTextTest {
    @Test
    fun `long warnings are broken at spaces with indented continuation lines`() {
        val lines = mia.tui.wrapText("Your uncommitted changes to a.txt, b.txt clash with the agent's commits", 30)
        assertTrue(lines.all { it.length <= 30 }, lines.toString())
        assertTrue(lines.drop(1).all { it.startsWith("  ") })
        assertEquals("Your uncommitted changes to a.txt, b.txt clash with the agent's commits", lines.joinToString(" ") { it.trim() })
    }
}
