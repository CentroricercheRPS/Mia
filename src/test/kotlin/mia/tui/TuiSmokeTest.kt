package mia.tui

import dev.billionaire.App
import dev.billionaire.AppConfig
import dev.billionaire.BackendPreference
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

    private fun render(screen: (Ui) -> Screen) {
        val app = App("Mia", Ui.theme("dark"), AppConfig(backend = BackendPreference.Text))
        val ui = Ui(app, mia)
        val backend = Offscreen.textBackend(140, 40)
        val root = ui.rootWidget(HomeScreen(ui))
        val s = screen(ui)
        ui.push(s)
        Offscreen.render(app, backend, root)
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
            { DomainReportScreen(it, "demo", null) },
            { SessionScreen(it, "demo") },
            { ReviewScreen(it, "demo") },
        )
        for (s in screens) render(s)
        assertTrue(true)
    }
}
