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
import mia.network.DomainStat
import mia.network.ProxyLog
import mia.project.GitMode
import mia.project.Isolation
import mia.project.NetworkMode
import mia.project.Project
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class ProjectScreen(ui: Ui, private val name: String) : Screen(ui) {
    override val projectName get() = name
    override val title get() = "Project $name"
    private var p: Project = mia.store.load(name)
    private lateinit var stateLabel: Label
    private lateinit var allowList: ListView<String>
    private lateinit var netRadio: RadioGroup
    private lateinit var sessionLog: TextArea

    override fun build(): Widget = column(spacing = 1, padding = PAD) {
        p = mia.store.load(name)
        // another Mia is running a session here: only what works alongside it is offered
        val busy = mia.locks.heldElsewhere(p.name)
        header("Project ${p.name}")
        if (busy) label("Another Mia instance is running a session on ${p.name}: Review shows the agent's changes so far, Shell opens a shell in the running agent. Start, Stop and Edit come back when that session ends.", LabelStyle.Warning) { wrap = true }
        stateLabel = label("Status: …", LabelStyle.Muted)
        tabs {
            height = Dim.Fill()
            tab("Folders", spacing = 1, padding = PAD) {
                listView(p.folders, { "%-14s %s  →  %s   git: %s, %d excludes".format(it.name, it.host, it.agent, if (it.git == GitMode.In) "included" else "excluded", it.exclude.size) }) {
                    title = "Imported folders (host → agent)"
                }
                label("Stacks: " + mia.generator.effectiveStacks(p).joinToString { "${it.first.title} ${it.second}" }.ifEmpty { "none" }, LabelStyle.Muted) { wrap = true }
            }
            if (p.isolation != Isolation.WindowsUser) tab("Network", spacing = 1, padding = PAD) {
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
                    if (p.githubPackages.enabled) {
                        button("Pac&kages log") { showPackagesLog() }
                        button("&Test token") { testPackages() }
                    }
                }
            }
            tab("Sessions", spacing = 1, padding = PAD) {
                sessionLog = textArea("") { editable = false; height = Dim.Fill(); title = "Log" }
            }
        }
        row(spacing = 2) {
            if (!busy) button("Start sessio&n", ButtonVariant.Primary) { ui.push(SessionScreen(ui, p.name)) }
            button("&Review", if (busy) ButtonVariant.Primary else ButtonVariant.Default) { ui.push(ReviewScreen(ui, p.name)) }
            button("&Shell") { shell() }
            button("&Verify") { verify() }
            if (!busy) button("Sto&p") { stop() }
            if (!busy) button("&Edit") { if (!blockedByOtherSession(p.name, "Edit")) ui.push(WizardScreen(ui, mia.store.load(p.name))) }
            button("&Back") { ui.back() }
        }
    }

    override fun onShow() {
        refreshState()
        sessionLog.text = mia.paths(p).sessions.listFiles()?.sortedBy { it.name }?.joinToString("") { it.readText() }?.ifBlank { null }
            ?: "No sessions recorded."
    }

    private fun refreshState() {
        if (desktop) {
            stateLabel.text = "Isolation: separate Windows user (${mia.desktop.config.user})   ·   network: not filtered"
            return
        }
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
            ui.alert("System domain", "$d comes from the harness (the last one used) or a stack: it changes with the harness chosen at start, or with the stacks (Edit).")
            return
        }
        ui.background({ mia.removeDomain(p, d) }) { reload() }
    }

    private fun showProxyLog() {
        ui.background({ mia.proxyLogText(p) }) { text -> ui.showText("Proxy log · ${p.name}", text.ifBlank { "The log is empty." }.lines().takeLast(2000).joinToString("\n")) }
    }

    private fun showPackagesLog() {
        ui.background({ mia.packagesLogText(p) }) { text ->
            ui.showText("GitHub Packages gateway log · ${p.name}", text.ifBlank { "The log is empty: the gateway runs only during a session." }.lines().takeLast(2000).joinToString("\n"))
        }
    }

    /** Checks from the host that GitHub accepts the credentials the gateway will use (never shown). */
    private fun testPackages() {
        ui.background({ mia.testPackages(p) }) { ui.alert("GitHub Packages", it) }
    }

    // ------------------------------------------------------------------ containers

    private val desktop: Boolean get() = p.isolation == Isolation.WindowsUser

    private fun shell() {
        if (desktop) {
            return ui.alert("Shell", "This project uses a separate Windows user: switch user to ${mia.desktop.config.user} and open ${p.folders.joinToString { mia.desktop.agentDir(p, it) }}.")
        }
        ui.background({ mia.isRunning(p) }) { running ->
            if (!running) ui.alert("Shell", "The containers are not running: start a session.")
            else ui.quit(Exit.Interactive(p, listOf("bash"), Route.ProjectDetail(p.name)))
        }
    }

    private fun verify() {
        ui.background({ pr -> pr.step("Verifying…"); if (desktop) mia.verifyDesktop(p) else mia.verify(p) }) { r ->
            ui.showText("Sandbox check · ${r.ok} OK, ${r.warn} warnings, ${r.fail} failures", r.checks.joinToString("\n") { "%-6s %s".format(it.level, it.message) })
        }
    }

    private fun stop() {
        if (desktop) return ui.message("Nothing to stop: the agent works in its own Windows session.")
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
