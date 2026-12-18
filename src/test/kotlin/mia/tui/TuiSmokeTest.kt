package mia.tui

import dev.billionaire.App
import dev.billionaire.AppConfig
import dev.billionaire.BackendPreference
import dev.billionaire.core.Key
import dev.billionaire.core.KeyEvent
import dev.billionaire.testing.Offscreen
import mia.Mia
import mia.core.MiaHome
import mia.core.Proc
import mia.core.ProcResult
import mia.project.FolderBinding
import mia.project.HarnessRef
import mia.project.Project
import mia.project.StackSelection
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Screens build and render without a terminal (Docker is simulated as unavailable). */
class TuiSmokeTest {
    private val home = MiaHome(Files.createTempDirectory("mia-tui").toFile())
    private val mia = Mia(home)

    @BeforeTest
    fun setUp() {
        Proc.interceptor = { cmd -> if (cmd.first().contains("docker")) ProcResult(1, "", "docker not available in the test") else null }
        val host = Files.createTempDirectory("host").toFile()
        mia.save(
            Project(
                name = "demo",
                folders = listOf(FolderBinding("app", host.path, "/workspace/app")),
                stacks = listOf(StackSelection("java")),
                harness = HarnessRef("claude-code", null),
            ),
        )
    }

    @AfterTest
    fun tearDown() { Proc.interceptor = null }

    private fun render(screen: (Ui) -> Screen, before: (Screen) -> Unit = {}, after: (Screen) -> Unit = {}) {
        val app = App("Mia", Ui.theme("dark"), AppConfig(backend = BackendPreference.Text))
        val ui = Ui(app, mia)
        val backend = Offscreen.textBackend(140, 40)
        val root = ui.rootWidget(HomeScreen(ui))
        val s = screen(ui)
        ui.push(s)
        before(s)
        Offscreen.render(app, backend, root)
        after(s)
        Offscreen.render(app, backend)
        // -Dmia.screenshots=<dir> saves the screens as PNG files (to check the layout)
        System.getProperty("mia.screenshots")?.let { dir ->
            Offscreen.savePng(Offscreen.cellsToImage(backend.buffer, app.theme), java.io.File(dir, s.javaClass.simpleName + "-" + System.nanoTime() + ".png"))
        }
    }

    @Test
    fun `all main screens build`() {
        val screens = listOf<(Ui) -> Screen>(
            { HomeScreen(it) },
            { WizardScreen(it, null) },
            { WizardScreen(it, mia.store.load("demo")) },
            { ProjectScreen(it, "demo") },
            { DoctorScreen(it) },
            { HarnessScreen(it) },
            { DomainReportScreen(it, "demo", null) },
            { SessionScreen(it, "demo") },
            { ReviewScreen(it, "demo") },
        )
        for (s in screens) render(s)
        assertTrue(true)
    }

    @Test
    fun `host folder opens a folder chooser and fills the form`() {
        val chosen = Files.createTempDirectory("chooser").resolve("My Repo").also { Files.createDirectories(it) }
        lateinit var wizard: WizardScreen
        render({ WizardScreen(it, null).also { w -> wizard = w } }, before = { s ->
            val w = s as WizardScreen
            w.tabView.selectedIndex = 1
            w.fHost.text = chosen.toString()
        }, after = { (it as WizardScreen).fHost.browse() })
        val app = wizard.fHost.attachedApp!!
        assertTrue(app.dialogOpen, "Browse opens the chooser")
        // Tab to the name field, Enter with nothing typed: selects the folder being shown
        app.dispatch(KeyEvent(Key.Tab))
        app.dispatch(KeyEvent(Key.Enter))
        assertFalse(app.dialogOpen)
        assertEquals(chosen.toAbsolutePath().normalize().toString(), wizard.fHost.text)
        assertEquals("my-repo", wizard.fName.text)
        assertEquals("/workspace/my-repo", wizard.fAgent.text)
    }

    @Test
    fun `session offers to install a missing harness`() {
        lateinit var session: SessionScreen
        render({ SessionScreen(it, "demo").also { s -> session = s } }, after = { (it as SessionScreen).askInstall("codex", null, "codex is not installed yet.") })
        val texts = generateSequence(listOf<dev.billionaire.widgets.Widget>(session.actions)) { level -> level.flatMap { it.children }.takeIf { it.isNotEmpty() } }
            .flatten().filterIsInstance<dev.billionaire.widgets.Button>().map { it.label }.toList()
        assertTrue(texts.any { it.contains("Install codex") }, "buttons: $texts")
        assertTrue(texts.any { it.contains("shell only") }, "buttons: $texts")
    }

    @Test
    fun `leaving the review while its containers check runs does not strand the project screen`() {
        val app = App("Mia", Ui.theme("dark"), AppConfig(backend = BackendPreference.Text))
        val ui = Ui(app, mia)
        val backend = Offscreen.textBackend(140, 40)
        val root = ui.rootWidget(HomeScreen(ui))
        ui.push(ProjectScreen(ui, "demo"))
        val review = ReviewScreen(ui, "demo")
        ui.push(review)
        Offscreen.render(app, backend, root)
        @Suppress("UNCHECKED_CAST")
        val queue = App::class.java.getDeclaredField("queue").apply { isAccessible = true }.get(app) as java.util.concurrent.LinkedBlockingQueue<Any>
        fun drain() = repeat(20) {
            Thread.sleep(25)
            while (true) {
                when (val x = queue.poll() ?: break) {
                    is Runnable -> x.run()
                    is dev.billionaire.core.Event -> app.dispatch(x)
                }
            }
            Offscreen.render(app, backend)
        }
        drain()
        while (app.dialogOpen) { app.dispatch(KeyEvent(Key.Escape, 0, false, false, false)); drain() }
        // Done, then back to the project list before the check of the containers ends
        ReviewScreen::class.java.getDeclaredMethod("finish").apply { isAccessible = true }.invoke(review)
        ui.back()
        ui.back()
        drain()
        assertFalse(ui.hasProjectScreen(), "the late check must not reopen the project over the list")
        assertEquals("Mia", app.title)
        ui.push(ProjectScreen(ui, "demo"))
        assertEquals("demo · Mia", app.title, "the terminal title names the project")
        ui.back()
        assertFalse(ui.hasProjectScreen())
        assertEquals("Mia", app.title)
    }
}
