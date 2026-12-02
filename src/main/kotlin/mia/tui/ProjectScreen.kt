package mia.tui

import dev.billionaire.button
import dev.billionaire.column
import dev.billionaire.label
import dev.billionaire.listView
import dev.billionaire.radioGroup
import dev.billionaire.render.ButtonVariant
import dev.billionaire.row
import dev.billionaire.tab
import dev.billionaire.tabs
import dev.billionaire.textArea
import dev.billionaire.widgets.Dim
import dev.billionaire.widgets.Label
import dev.billionaire.widgets.LabelStyle
import dev.billionaire.widgets.ListView
import dev.billionaire.widgets.RadioGroup
import dev.billionaire.widgets.TextArea
import dev.billionaire.widgets.Widget
import mia.harness.Domains
import mia.harness.InstalledHarness
import mia.network.DomainStat
import mia.network.ProxyLog
import mia.project.GitMode
import mia.project.NetworkMode
import mia.project.Project
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class ProjectScreen(ui: Ui, private val name: String) : Screen(ui) {
    override val title get() = "Project $name"
    private var p: Project = mia.store.load(name)
    private lateinit var stateLabel: Label
    private lateinit var allowList: ListView<String>
    private lateinit var netRadio: RadioGroup
    private lateinit var harnessList: ListView<InstalledHarness>
    private lateinit var harnessInfo: Label
    private lateinit var harnessLog: TextArea
    private lateinit var sessionLog: TextArea

    override fun build(): Widget = column(spacing = 1, padding = PAD) {
        p = mia.store.load(name)
        header("Project ${p.name}")
        stateLabel = label("Status: …", LabelStyle.Muted)
        tabs {
            height = Dim.Fill()
            tab("Folders", spacing = 1, padding = PAD) {
                listView(p.folders, { "%-14s %s  →  %s   git: %s, %d excludes".format(it.name, it.host, it.agent, if (it.git == GitMode.In) "included" else "excluded", it.exclude.size) }) {
                    title = "Imported folders (host → agent)"
                }
                label("Stacks: " + mia.generator.effectiveStacks(p).joinToString { "${it.first.title} ${it.second}" }.ifEmpty { "none" }, LabelStyle.Muted) { wrap = true }
            }
            tab("Network", spacing = 1, padding = PAD) {
                netRadio = radioGroup(listOf("Allowlist", "Open with logging"), if (p.network.mode == NetworkMode.OpenLogged) 1 else 0) { i ->
                    val mode = if (i == 1) NetworkMode.OpenLogged else NetworkMode.Allowlist
                    if (mode != p.network.mode) changeMode(mode)
                }.also { it.horizontal = true }
                allowList = listView(mia.allowlist(p), { d -> d + (if (d in p.network.extraDomains) "   (added by you)" else "") }) {
                    title = if (p.network.mode == NetworkMode.Allowlist) "Active allowlist" else "Allowlist (not enforced: open network)"
                }
                row(spacing = 2) {
                    button("&Add domain") { addDomain() }
                    button("&Remove") { allowList.selectedItem?.let { removeDomain(it) } }
                    button("&Domain report", ButtonVariant.Primary) { ui.push(DomainReportScreen(ui, p.name, null)) }
                    button("Proxy &log") { showProxyLog() }
                }
            }
            tab("Harness", spacing = 1, padding = PAD) {
                harnessInfo = label("", LabelStyle.Normal) { wrap = true }
                harnessList = listView(emptyList(), { h ->
                    val active = mia.activeVersion(h.name) == h.version
                    "%s %-14s %-14s installed %s".format(if (active) "●" else " ", h.name, h.version, h.installedAt)
                }) { title = "Installed versions (shared by all projects)"; height = Dim.Fixed(8) }
                row(spacing = 2) {
                    button("&Install…", ButtonVariant.Primary) { install() }
                    button("&Update") { update() }
                    button("Use &this one") { harnessList.selectedItem?.let { use(it) } }
                    button("R&ollback") { rollback() }
                    button("Re&move") { harnessList.selectedItem?.let { removeVersion(it) } }
                }
                harnessLog = logArea("Installer output")
            }
            tab("Sessions", spacing = 1, padding = PAD) {
                sessionLog = textArea("") { editable = false; height = Dim.Fill(); title = "Log" }
            }
        }
        row(spacing = 2) {
            button("Start sessio&n", ButtonVariant.Primary) { ui.push(SessionScreen(ui, p.name)) }
            button("&Finish session") { ui.push(ReviewScreen(ui, p.name)) }
            button("&Shell") { shell() }
            button("&Verify") { verify() }
            button("Sto&p") { stop() }
            button("&Edit") { if (!blockedByOtherSession(p.name, "Edit")) ui.push(WizardScreen(ui, mia.store.load(p.name))) }
            button("&Back") { ui.back() }
        }
    }

    override fun onShow() {
        refreshHarness()
        refreshState()
        sessionLog.text = mia.paths(p).sessions.listFiles()?.sortedBy { it.name }?.joinToString("") { it.readText() }?.ifBlank { null }
            ?: "No sessions recorded."
    }

    private fun refreshState() {
        ui.background({ mia.isRunning(p) }, onError = { stateLabel.text = "Status: Docker not reachable" }) { running ->
            val h = p.harness?.let { "${it.name} (last used)" } ?: "chosen at start"
            stateLabel.text = "Status: ${if (running) "● containers running" else "○ stopped"}   ·   network: ${p.network.mode.label}   ·   harness: $h"
        }
    }

    private fun reload() {
        p = mia.store.load(name)
        allowList.items = mia.allowlist(p)
        allowList.title = if (p.network.mode == NetworkMode.Allowlist) "Active allowlist" else "Allowlist (not enforced: open network)"
        refreshState()
    }

    // ------------------------------------------------------------------ network

    private fun changeMode(mode: NetworkMode) {
        val msg = if (mode == NetworkMode.OpenLogged) {
            "Switch to the OPEN network with logging? The agent will be able to reach any domain over HTTP/HTTPS. Every request is still logged, and you can promote domains to the allowlist from the report."
        } else "Go back to the allowlist? Only the listed domains will be reachable."
        ui.confirm("Network mode", msg, yes = "Switch") { ok ->
            if (!ok) { netRadio.selected = if (p.network.mode == NetworkMode.OpenLogged) 1 else 0; return@confirm }
            ui.background({ mia.setNetworkMode(p, mode) }) { reload(); ui.message("Network: ${mode.label}. Proxy restarted if it was running.") }
        }
    }

    private fun addDomain() {
        ui.prompt("Add domain", "Domain (e.g. api.example.com, or .example.com to include subdomains). Every domain is a possible way out for data.") { d ->
            if (d.isEmpty()) return@prompt
            val doAdd = { ui.background({ mia.addDomain(p, d) }) { reload(); ui.message("$d added.") } }
            val risk = Domains.risky(d)
            if (risk != null) ui.confirm("Risky domain", "$risk\n\nAdd $d anyway?", yes = "Add anyway") { if (it) doAdd() }
            else doAdd()
        }
    }

    private fun removeDomain(d: String) {
        if (d !in p.network.extraDomains) {
            ui.alert("System domain", "$d comes from the harness or a stack: to remove it, change the project's harness or stacks.")
            return
        }
        ui.background({ mia.removeDomain(p, d) }) { reload() }
    }

    private fun showProxyLog() {
        ui.background({ mia.proxyLogText(p) }) { text -> ui.showText("Proxy log · ${p.name}", text.ifBlank { "The log is empty." }.lines().takeLast(2000).joinToString("\n")) }
    }

    // ------------------------------------------------------------------ harness
    // Versions are global: the active one of each harness is used by every project from its next session.

    private fun refreshHarness() {
        val d = p.harness?.let { runCatching { mia.harnesses.get(it.name).descriptor }.getOrNull() }
        val versions = mia.global.harnessVersions
        harnessInfo.text = buildString {
            append("The harness is chosen when a session starts. Versions are shared by all projects: ● marks the active one of each harness. ")
            append("Install, Update, Use and Rollback act on the harness of the selected row")
            if (d != null) append(" (default: ${d.title}, the last one used here, active version ${versions[d.name] ?: "none"})")
            append(".")
            d?.notes?.let { append("\n").append(it) }
        }
        ui.background({ mia.harnessStore.installed() }, onError = { harnessList.items = emptyList() }) { list -> harnessList.items = list }
    }

    /** The harness the buttons act on: the selected row, otherwise the last one used in this project. */
    private fun targetHarness(): String? = harnessList.selectedItem?.name ?: p.harness?.name

    private fun out(line: String) = harnessLog.appendLine(line)

    private fun install() {
        if (blockedByOtherSession(p.name, "Installing a harness")) return
        val names = mia.harnesses.all().map { it.descriptor.name }
        ui.choose("Install harness", names, { n -> mia.harnesses.get(n).descriptor.title + "  ($n)" + (mia.activeVersion(n)?.let { "  active $it" } ?: "") }) { n ->
            ui.prompt("Version", "Version of $n to install (empty = latest). It becomes the active one for all projects if $n has none yet.") { v ->
                harnessLog.text = ""
                ui.background({ pr -> mia.installHarness(p, n, v.ifEmpty { null }, activate = false, progress = pr) }, onProgress = ::out) { ver ->
                    ui.message("$n $ver installed (active: ${mia.activeVersion(n)}).", LabelStyle.Success)
                    refreshHarness(); reload()
                }
            }
        }
    }

    private fun update() {
        if (blockedByOtherSession(p.name, "Updating the harness")) return
        val name = targetHarness() ?: return ui.alert("Update", "Select an installed version of the harness to update.")
        val current = mia.activeVersion(name)
        harnessLog.text = ""
        ui.background({ pr -> mia.latestHarness(p, name, pr) }, onProgress = ::out) { latest ->
            if (latest.version == current) { ui.alert("Update", "$name is already at the latest version (${latest.version})."); return@background }
            val age = latest.ageDays()
            val minAge = mia.global.harnessMinAgeDays
            val warn = if (age != null && age < minAge) "\n\nWARNING: this version was published ${age} days ago. It is safer to prefer versions published at least $minAge days ago." else ""
            ui.confirm("Update $name", "Install $name ${latest.version} next to ${current ?: "—"} and make it the active version for all projects?$warn", yes = "Install") { ok ->
                if (!ok) return@confirm
                ui.background({ pr -> mia.installHarness(p, name, latest.version, activate = true, progress = pr) }, onProgress = ::out) { ver ->
                    ui.message("$name $ver active for all projects, from their next session.", LabelStyle.Success); refreshHarness(); reload()
                }
            }
        }
    }

    private fun use(h: InstalledHarness) {
        if (blockedByOtherSession(p.name, "Switching the harness version")) return
        ui.background({ mia.useHarness(p, h.name, h.version) }) {
            ui.message("${h.name} ${h.version} active for all projects, from their next session."); refreshHarness(); reload()
        }
    }

    private fun rollback() {
        val name = targetHarness() ?: return ui.alert("Rollback", "Select an installed version of the harness to roll back.")
        val prev = mia.previousVersion(name) ?: return ui.alert("Rollback", "No version of $name installed before the active one.")
        use(InstalledHarness(name, prev, ""))
    }

    private fun removeVersion(h: InstalledHarness) {
        ui.confirm("Remove", "Remove ${h.name} ${h.version} from the shared volume?", yes = "Remove") { ok ->
            if (ok) ui.background({ mia.removeHarnessVersion(h.name, h.version) }) { refreshHarness() }
        }
    }

    // ------------------------------------------------------------------ containers

    private fun shell() {
        ui.background({ mia.isRunning(p) }) { running ->
            if (!running) ui.alert("Shell", "The containers are not running: start a session.")
            else ui.quit(Exit.Interactive(p, listOf("bash"), Route.ProjectDetail(p.name)))
        }
    }

    private fun verify() {
        ui.background({ pr -> pr.step("Verifying…"); mia.verify(p) }) { r ->
            ui.showText("Sandbox check · ${r.ok} OK, ${r.warn} warnings, ${r.fail} failures", r.checks.joinToString("\n") { "%-6s %s".format(it.level, it.message) })
        }
    }

    private fun stop() {
        if (blockedByOtherSession(p.name, "Stop")) return
        ui.confirm("Stop", "Stop the containers of ${p.name}? The agent's working copies stay in the volumes.", yes = "Stop") { ok ->
            if (ok) ui.background({ pr -> mia.down(p, pr) }) { refreshState(); ui.message("Containers stopped.") }
        }
    }
}

/** Report of the domains contacted (from the proxy log), with promotion to the allowlist. */
class DomainReportScreen(ui: Ui, private val name: String, private val since: LocalDateTime?) : Screen(ui) {
    override val title = "Contacted domains · $name"
    private val marked = LinkedHashSet<String>()
    private lateinit var list: ListView<DomainStat>
    private var allow: List<String> = emptyList()

    override fun build(): Widget = column(spacing = 1, padding = PAD) {
        val p = mia.store.load(name)
        allow = mia.allowlist(p)
        header("Domains contacted by the agent", (if (since != null) "Since the session started at ${since.format(DateTimeFormatter.ofPattern("HH:mm dd/MM"))}. " else "") +
            "Enter marks/unmarks a domain; Promote adds the marked ones to the project's allowlist.")
        list = listView(emptyList(), { s ->
            val mark = if (s.host in marked) "[x]" else "[ ]"
            val inAllow = if (ProxyLog.covered(s.host, allow)) "in allowlist" else "NEW"
            "%s %-40s %6d req. %5d denied %9s  %-12s last %s".format(
                mark, s.host.take(40), s.requests, s.denied, bytes(s.bytes), inAllow,
                s.last?.format(DateTimeFormatter.ofPattern("dd/MM HH:mm")) ?: "-",
            )
        }) {
            mono = true
            title = "Domains"
            onActivate = { _, s -> if (!marked.add(s.host)) marked.remove(s.host); list.items = list.items }
        }
        row(spacing = 2) {
            button("&Promote marked", ButtonVariant.Primary) { promote(marked.toList()) }
            button("Mark all &new") {
                list.items.filter { !ProxyLog.covered(it.host, allow) }.forEach { marked += it.host }
                list.items = list.items
            }
            button("&Refresh") { load() }
            button("&Back") { ui.back() }
        }
    }

    override fun onShow() = load()

    private fun load() {
        ui.background({ mia.domainReport(mia.store.load(name), since) }) { stats ->
            list.items = stats
            if (stats.isEmpty()) ui.message("No requests recorded.")
        }
    }

    private fun promote(hosts: List<String>) {
        if (hosts.isEmpty()) return ui.alert("Promote", "No domains marked.")
        val risky = hosts.mapNotNull { h -> Domains.risky(h)?.let { "$h: $it" } }
        val msg = "Add to the allowlist:\n${hosts.joinToString("\n") { "  $it" }}" + (if (risky.isNotEmpty()) "\n\nWARNING:\n${risky.joinToString("\n")}" else "")
        ui.confirm("Promote to allowlist", msg, yes = "Add") { ok ->
            if (!ok) return@confirm
            ui.background({ mia.promote(mia.store.load(name), hosts.filter { Domains.valid(it) }) }) { np ->
                allow = mia.allowlist(np); marked.clear(); list.items = list.items
                ui.message("Allowlist updated (${hosts.size} domains).")
            }
        }
    }

    private fun bytes(b: Long): String = when {
        b > 1 shl 30 -> "%.1f GB".format(b / (1 shl 30).toDouble())
        b > 1 shl 20 -> "%.1f MB".format(b / (1 shl 20).toDouble())
        b > 1 shl 10 -> "%.1f KB".format(b / 1024.0)
        else -> "$b B"
    }
}

/** Start time of the last session (for the end-of-session summary of new domains). */
object SessionMarker {
    private fun file(mia: mia.Mia, p: Project) = File(mia.paths(p).state, "session-start.txt")
    fun mark(mia: mia.Mia, p: Project) { file(mia, p).apply { parentFile.mkdirs() }.writeText(LocalDateTime.now().toString()) }
    fun get(mia: mia.Mia, p: Project): LocalDateTime? = runCatching { LocalDateTime.parse(file(mia, p).readText().trim()) }.getOrNull()
}
