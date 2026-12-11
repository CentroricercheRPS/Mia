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
import mia.core.Os
import mia.project.Isolation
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
            button("Clean up a&ll") { purge() }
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

    /** Everything Mia keeps in Docker goes: two confirmations, the second typed. */
    private fun purge() {
        ui.confirm(
            "Clean up all",
            "Remove EVERYTHING Mia keeps in Docker? Every project's containers are stopped, and these are deleted:\n" +
                "- the agents' working copies, with the changes not yet brought back to the host;\n" +
                "- the conversations and the harness logins;\n" +
                "- the installed harnesses, the shared caches and the proxy logs;\n" +
                "- every Mia image (rebuilt at the next session).\n\n" +
                "Your folders on the host and the project settings are not touched: the next session copies the folders afresh.",
            yes = "Continue", no = "Cancel",
        ) { ok ->
            if (!ok) return@confirm
            ui.prompt("Clean up all", "This cannot be undone. Type delete to confirm.") { typed ->
                if (typed.trim() != "delete") return@prompt ui.message("Cleanup cancelled.")
                ui.background({ pr -> mia.purgeAll(pr) }) { r ->
                    val msg = "Cleanup done: ${r.volumes} volumes and ${r.images} images removed."
                    if (r.failed.isEmpty()) ui.message(msg, LabelStyle.Success)
                    else ui.alert("Clean up all", "$msg\n\nNot removed (in use by containers outside Mia?):\n" + r.failed.joinToString("\n"))
                    refreshState()
                }
            }
        }
    }

    private fun delete(p: Project) {
        if (blockedByOtherSession(p.name, "Delete")) return
        ui.confirm("Delete project", "Delete project ${p.name}? Its containers are stopped. Your folders on the host are not touched.", yes = "Delete") { ok ->
            if (!ok) return@confirm
            val desktop = p.isolation == Isolation.WindowsUser
            val (what, yes) = if (desktop) {
                "Also delete the agent's folders in ${mia.desktop.projectDir(p)}? Changes not yet brought back will be lost." to "Delete folders"
            } else {
                "Also delete the volumes holding the agent's working copies and its conversations? Changes not yet brought back will be lost. The caches shared with other projects are kept." to "Delete volumes"
            }
            ui.confirm(if (desktop) "Agent folders" else "Agent volumes", what, yes = yes, no = "Keep") { vol ->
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
        header("Diagnostics", "Host checks: Docker, the agent user (Windows desktop mode), git, VS Code settings.")
        lv = listView(listOf("Checking…"), { it }) { title = "Results" }
        row(spacing = 2) {
            if (Os.isWindows) button("Agent &user…") { agentUser() }
            button("&Back") { ui.back() }
        }
        refresh()
        lv.height = Dim.Fill()
    }

    private lateinit var lv: ListView<String>

    private fun refresh() {
        lv.items = listOf("Checking…")
        ui.background({ mia.doctor() }) { items ->
            lv.items = items.map { (if (it.ok == true) "OK   " else if (it.ok == false) "FAIL " else "WARN ") + it.message }
        }
    }

    /** Windows desktop mode: the agent's user, where its folders go, its password, and the script for IT. */
    private fun agentUser() {
        val d = mia.desktop
        val items = listOf("names", "password", "script", "forget")
        fun label(i: String) = when (i) {
            "names" -> "User and folder…   (now: ${d.config.user}, ${d.config.root})"
            "password" -> "Save the password of ${d.config.user}…" + if (d.hasPassword) "   (saved)" else "   (not saved)"
            "script" -> "Script to create ${d.config.user} (run once by an administrator)…"
            else -> "Forget the saved password"
        }
        ui.choose("Agent user (Windows)", items, ::label) { i ->
            when (i) {
                "names" -> ui.prompt("Agent user", "Local Windows user the agent works as (standard user, no admin rights):", d.config.user) { user ->
                    if (user.isEmpty()) return@prompt
                    ui.prompt("Agent folders", "Folder holding the agent's copies. Mia creates it with permissions for you and ${user} only; it must not exist yet, or belong to you.", d.config.root) { root ->
                        if (root.isEmpty()) return@prompt
                        mia.setDesktop(d.config.copy(user = user, root = root))
                        ui.message("Agent user: $user, folders in $root.", LabelStyle.Success)
                        refresh()
                    }
                }
                "password" -> ui.prompt(
                    "Password of ${d.config.user}",
                    "Mia stores it encrypted with Windows (DPAPI): only your Windows account can read it. It is used to run Mia's helper as ${d.config.user}.",
                    password = true,
                ) { pw ->
                    if (pw.isEmpty()) return@prompt
                    val chars = pw.toCharArray()
                    ui.background({ try { d.savePassword(chars) } finally { chars.fill(' ') } }) {
                        ui.message("Password saved.", LabelStyle.Success)
                        refresh()
                    }
                }
                "script" -> ui.background({ d.writeAdminScript() }) { f ->
                    ui.alert(
                        "Script for an administrator",
                        "Saved as $f.\n\nAn administrator runs it once in an elevated PowerShell:\n  powershell -ExecutionPolicy Bypass -File \"$f\"\n\n" +
                            "It creates ${d.config.user} as a local standard user (no admin rights, no domain credentials). " +
                            "Then log in once as ${d.config.user} (Switch user) to create its profile, and save its password here.",
                    )
                }
                else -> { d.forgetPassword(); ui.message("Password forgotten."); refresh() }
            }
        }
    }
}
