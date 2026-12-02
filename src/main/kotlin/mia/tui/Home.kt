package mia.tui

import dev.billionaire.button
import dev.billionaire.column
import dev.billionaire.label
import dev.billionaire.listView
import dev.billionaire.render.ButtonVariant
import dev.billionaire.row
import dev.billionaire.widgets.Dim
import dev.billionaire.widgets.LabelStyle
import dev.billionaire.widgets.ListView
import dev.billionaire.widgets.Widget
import mia.project.Project

class HomeScreen(ui: Ui) : Screen(ui) {
    override val title = "Projects"
    private lateinit var list: ListView<Project>
    private val running = HashMap<String, Boolean>()

    override fun build(): Widget = column(spacing = 1, padding = PAD) {
        header("Mia", "Isolated environments for agents: folders synced with rsync, controlled network, harness of your choice.")
        list = listView(mia.store.list(), { p ->
            val state = when (running[p.name]) { true -> "● in session"; false -> "○ stopped"; null -> "…" }
            val h = p.harness?.let { "last: ${it.name}" } ?: "harness chosen at start"
            "%-24s %-14s network: %-15s %s · %d folders".format(p.name, state, p.network.mode.label, h, p.folders.size)
        }) {
            title = "Projects"
            mono = true
            onActivate = { _, p -> open(p) }
        }
        row(spacing = 2) {
            button("&New project", ButtonVariant.Primary) { ui.push(WizardScreen(ui, null)) }
            button("&Open") { list.selectedItem?.let { open(it) } }
            button("&Delete") { list.selectedItem?.let { delete(it) } }
            button("&Harnesses") { ui.push(HarnessScreen(ui)) }
            button("Dia&gnostics") { ui.push(DoctorScreen(ui)) }
            button("&Quit") { ui.quit() }
        }
        if (mia.store.list().isEmpty()) label("No projects yet: create the first one with New project.", LabelStyle.Muted)
    }.also { refreshState() }

    private fun open(p: Project) = ui.push(ProjectScreen(ui, p.name))

    private fun refreshState() {
        val projects = mia.store.list()
        ui.background({ projects.associate { it.name to mia.isRunning(it) } }, onError = {}) { m ->
            running.putAll(m)
            list.items = mia.store.list()
        }
    }

    private fun delete(p: Project) {
        if (blockedByOtherSession(p.name, "Delete")) return
        ui.confirm("Delete project", "Delete project ${p.name}? Its containers are stopped. Your folders on the host are not touched.", yes = "Delete") { ok ->
            if (!ok) return@confirm
            ui.confirm("Agent volumes", "Also delete the volumes holding the agent's working copies and its conversations? Changes not yet brought back will be lost. The caches shared with other projects are kept.", yes = "Delete volumes", no = "Keep") { vol ->
                ui.background({ mia.deleteProject(p, vol) }) {
                    ui.message("Project ${p.name} deleted.")
                    list.items = mia.store.list()
                }
            }
        }
    }
}

class DoctorScreen(ui: Ui) : Screen(ui) {
    override val title = "Host diagnostics"

    override fun build(): Widget = column(spacing = 1, padding = PAD) {
        header("Diagnostics", "Host checks: Docker, agent user, git, VS Code settings.")
        val lv = listView(listOf("Checking…"), { it }) { title = "Results" }
        row { button("&Back") { ui.back() } }
        ui.background({ mia.doctor() }) { items ->
            lv.items = items.map { (if (it.ok == true) "OK   " else if (it.ok == false) "FAIL " else "WARN ") + it.message }
        }
        lv.height = Dim.Fill()
    }
}
