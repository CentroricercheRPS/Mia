package mia.tui

import dev.billionaire.button
import dev.billionaire.checkBox
import dev.billionaire.column
import dev.billionaire.label
import dev.billionaire.listView
import dev.billionaire.pathField
import dev.billionaire.radioGroup
import dev.billionaire.render.ButtonVariant
import dev.billionaire.row
import dev.billionaire.slider
import dev.billionaire.tab
import dev.billionaire.tabs
import dev.billionaire.textArea
import dev.billionaire.textField
import dev.billionaire.widgets.CheckBox
import dev.billionaire.widgets.Dim
import dev.billionaire.widgets.Label
import dev.billionaire.widgets.LabelStyle
import dev.billionaire.widgets.ListView
import dev.billionaire.widgets.PathField
import dev.billionaire.widgets.PathMode
import dev.billionaire.widgets.RadioGroup
import dev.billionaire.widgets.TextArea
import dev.billionaire.widgets.TextField
import dev.billionaire.widgets.Widget
import mia.core.MiaException
import mia.core.Os
import mia.core.Names
import mia.harness.Domains
import mia.project.FolderBinding
import mia.project.GitMode
import mia.project.HarnessRef
import mia.project.GitHubPackages
import mia.project.Mirror
import mia.project.NetworkConfig
import mia.project.NetworkMode
import mia.project.Isolation
import mia.project.Project
import mia.project.ProjectStore
import mia.project.Resources
import mia.project.StackSelection
import mia.stack.StackRegistry
import java.io.File

/** Creating and editing a project. */
class WizardScreen(ui: Ui, private val existing: Project?) : Screen(ui) {
    override val title = if (existing == null) "New project" else "Edit ${existing.name}"

    private val folders = existing?.folders?.toMutableList() ?: mutableListOf()
    private lateinit var name: TextField
    private lateinit var folderList: ListView<FolderBinding>
    internal lateinit var fHost: PathField
    internal lateinit var fAgent: TextField
    internal lateinit var fName: TextField
    private lateinit var fGit: RadioGroup
    private lateinit var fExclude: TextArea
    private lateinit var fGitignore: CheckBox
    private val stackChecks = LinkedHashMap<String, Pair<CheckBox, TextField>>()
    private var isoRadio: RadioGroup? = null
    private lateinit var harnessRadio: RadioGroup
    private lateinit var harnessNotes: Label
    private lateinit var netRadio: RadioGroup
    private lateinit var extraDomains: TextArea
    private lateinit var cpu: dev.billionaire.widgets.Slider
    private lateinit var mem: dev.billionaire.widgets.Slider
    private lateinit var resLabel: Label
    private lateinit var mirror: TextField
    private lateinit var packages: TextArea
    private lateinit var summary: Label
    internal lateinit var tabView: dev.billionaire.widgets.TabView
    private val harnessNames = listOf<String?>(null) + mia.harnesses.all().map { it.descriptor.name }

    override fun build(): Widget = column(spacing = 1, padding = PAD) {
        header(title)
        tabView = tabs {
            height = Dim.Fill()
            onChange = { if (it == 6) summary.text = summaryText() }
            tab("1 Project", spacing = 1, padding = PAD) {
                label("Project name (lowercase letters, digits and hyphens). It becomes the name of the containers and volumes.") { wrap = true }
                name = textField(existing?.name ?: "", "e.g. billing") { enabled = existing == null }
                label("The project folder is ${mia.home.projectsDir}${File.separator}<name>: it holds the configuration, sync state and logs.", LabelStyle.Muted) { wrap = true }
                if (Os.isWindows) {
                    label("How the agent is isolated from you:")
                    isoRadio = radioGroup(
                        listOf(
                            "Container (Docker): network through Mia's proxy, harness in a terminal",
                            "Separate Windows user: graphical apps too, the agent cannot touch your files; network NOT filtered",
                        ),
                        if (existing?.isolation == Isolation.WindowsUser) 1 else 0,
                    )
                    label(
                        "With a separate Windows user you work as ${mia.desktop.config.user} in its own session (Switch user), on copies of your folders; " +
                            "changes come back only through the review. Harness, Network and Resources do not apply. Set up the user under Diagnostics → Agent user.",
                        LabelStyle.Muted,
                    ) { wrap = true }
                }
            }
            tab("2 Folders", spacing = 1, padding = PAD) {
                label("Host folders to import. At the start of a session they are copied into the agent with rsync; at the end, changes come back only after you confirm them.", LabelStyle.Muted) { wrap = true }
                folderList = listView(folders, { "%-14s %s  →  %s  [git: %s]".format(it.name, it.host, it.agent, if (it.git == GitMode.In) "included" else "excluded") }) {
                    title = "Imported folders"
                    height = Dim.Fixed(7)
                    onSelect = { _, f -> load(f) }
                }
                row(spacing = 1) {
                    label("Host folder    ")
                    fHost = pathField(PathMode.Directory, placeholder = (if (Os.isWindows) "C:\\projects\\app" else System.getProperty("user.home") + "/src/app") + "   (Browse… or Ctrl+O)") {
                        width = Dim.Fill()
                        dialogTitle = "Host folder to import"
                        onPicked = { picked(it.toFile()) }
                    }
                }
                row(spacing = 1) { label("In the agent   "); fAgent = textField("", "/workspace/app") { width = Dim.Fill() } }
                row(spacing = 1) { label("Short name     "); fName = textField("", "app") { width = Dim.Fill() } }
                row(spacing = 2) {
                    label("Git:")
                    fGit = radioGroup(listOf(".git goes in, commits come back only after review", "exclude .git"), 0) { }.also { it.horizontal = true }
                }
                fGitignore = checkBox("Respect .gitignore (ignored files are not copied)", true)
                label("Excludes (one per line, rsync syntax: *.pem, target/, /config/local.yml):", LabelStyle.Muted)
                fExclude = textArea(FolderBinding.DEFAULT_EXCLUDES.joinToString("\n")) { height = Dim.Fill(); title = "Excludes" }
                row(spacing = 2) {
                    button("&Add/Update", ButtonVariant.Primary) { addFolder() }
                    button("&Remove") { folderList.selectedItem?.let { folders.remove(it); folderList.items = folders.toList() } }
                    button("C&lear fields") { clearFolderForm() }
                }
            }
            tab("3 Stacks", spacing = 1, padding = PAD) {
                label("Every toolchain is already in the agent image. Choosing a stack opens its registries in the allowlist and adds its caches, settings and review rules. A version other than the default builds a variant of the image.", LabelStyle.Muted) { wrap = true }
                for (s in StackRegistry.all) {
                    val sel = existing?.stacks?.firstOrNull { it.name == s.name }
                    row(spacing = 2) {
                        val cb = checkBox("%-26s".format(s.title), sel != null)
                        label("version:")
                        val v = textField(sel?.version ?: s.defaultVersion, s.versions.joinToString("/")) { width = Dim.Fixed(10) }
                        label("(${s.versions.joinToString(", ")})", LabelStyle.Muted)
                        stackChecks[s.name] = cb to v
                    }
                }
                button("Detect from &folders") { detect() }
            }
            tab("4 Harness", spacing = 1, padding = PAD) {
                label("Default harness: proposed when a session starts, and you can pick another one each time (the last one used becomes the default). Harnesses live in a shared read-only volume, with one active version each for all projects.", LabelStyle.Muted) { wrap = true }
                val titles = harnessNames.map { n -> n?.let { mia.harnesses.get(it).descriptor.title + "  ($it)" } ?: "None (choose at start)" }
                harnessRadio = radioGroup(titles, harnessNames.indexOf(existing?.harness?.name).coerceAtLeast(0)) { updateNotes() }
                harnessNotes = label("", LabelStyle.Muted) { wrap = true }
            }
            tab("5 Network", spacing = 1, padding = PAD) {
                netRadio = radioGroup(
                    listOf(
                        "Allowlist: only the harness and stack domains plus the ones you add (recommended)",
                        "Open with logging: all HTTP/HTTPS traffic allowed, every domain recorded",
                    ),
                    if (existing?.network?.mode == NetworkMode.OpenLogged) 1 else 0,
                )
                label(
                    "Either way the agent sits on an internal network and the proxy is its only way out: no traffic escapes the log. " +
                        "Protocols that cannot go through an HTTP proxy (git over ssh, raw TCP) do not work. " +
                        "With the open network, use the domain report to build an allowlist afterwards.",
                    LabelStyle.Muted,
                ) { wrap = true }
                label("Extra domains (one per line; .example.com includes subdomains):")
                extraDomains = textArea(existing?.network?.extraDomains?.joinToString("\n") ?: "") { height = Dim.Fill() }
                label(
                    "GitHub Packages (Maven), one OWNER/REPO per line, optionally followed by the Maven repository id: downloads go through a gateway " +
                        "that adds your token, read from ~/.gradle/gradle.properties (gh_user, gh_token). The token never enters the sandbox; " +
                        "the agent can read only the repositories listed here.",
                    LabelStyle.Muted,
                ) { wrap = true }
                packages = textArea(existing?.githubPackages?.let { g -> g.repos.joinToString("\n") { r -> r + (g.maven.entries.firstOrNull { it.value.equals(r, true) }?.let { " ${it.key}" } ?: "") } } ?: "") { height = Dim.Fixed(4) }
            }
            tab("6 Resources", spacing = 1, padding = PAD) {
                val r = existing?.resources ?: Resources()
                resLabel = label("")
                row(spacing = 2) { label("CPU      "); cpu = slider(r.cpus.toDouble(), 1.0, 16.0) { updateRes() }.also { it.step = 1.0; it.width = Dim.Fill() } }
                row(spacing = 2) { label("RAM (GB) "); mem = slider(r.memoryGb.toDouble(), 1.0, 64.0) { updateRes() }.also { it.step = 1.0; it.width = Dim.Fill() } }
                label("Company repository (Nexus/Artifactory, optional): replaces the public registries in the allowlist.", LabelStyle.Muted) { wrap = true }
                mirror = textField(existing?.mirror?.url ?: "", "https://nexus.example.internal/repository/public/")
            }
            tab("7 Summary", spacing = 1, padding = PAD) {
                summary = label("") { wrap = true; mono = true }
            }
        }
        row(spacing = 2) {
            button(if (existing == null) "&Create project" else "&Save", ButtonVariant.Primary) { save() }
            button("Cancel") { ui.back() }
        }
    }.also { updateNotes(); updateRes() }

    private fun load(f: FolderBinding) {
        fHost.text = f.host; fAgent.text = f.agent; fName.text = f.name
        fGit.selected = if (f.git == GitMode.In) 0 else 1
        fGitignore.checked = f.respectGitignore
        fExclude.text = f.exclude.joinToString("\n")
    }

    /** After choosing a host folder: suggest the short name and the agent path if still empty. */
    private fun picked(dir: File) {
        if (fName.text.isBlank()) fName.text = runCatching { Names.slug(dir.name) }.getOrDefault("")
        if (fAgent.text.isBlank() && fName.text.isNotBlank()) fAgent.text = "/workspace/${fName.text.trim()}"
        if (!File(dir, ".git").exists()) fGit.selected = 1
    }

    private fun clearFolderForm() {
        fHost.text = ""; fAgent.text = ""; fName.text = ""; fGit.selected = 0; fGitignore.checked = true
        fExclude.text = FolderBinding.DEFAULT_EXCLUDES.joinToString("\n")
    }

    private fun addFolder() {
        try {
            val host = fHost.text.trim().trim('"')
            if (host.isEmpty()) throw MiaException("Enter the host folder.")
            val dir = File(host)
            val nm = fName.text.trim().ifEmpty { Names.slug(dir.name) }
            val agent = fAgent.text.trim().ifEmpty { "/workspace/$nm" }
            val f = FolderBinding(
                name = Names.require(nm, "Folder name"),
                host = dir.absoluteFile.normalize().path,
                agent = agent,
                git = if (fGit.selected == 0) GitMode.In else GitMode.Exclude,
                exclude = fExclude.text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") },
                respectGitignore = fGitignore.checked,
            )
            val warns = mia.validateFolder(f)
            folders.removeAll { it.name == f.name }
            folders += f
            folderList.items = folders.toList()
            clearFolderForm()
            ui.message("Folder ${f.name} added.")
            if (warns.isNotEmpty()) ui.alert("Warning", warns.joinToString("\n"))
        } catch (e: Exception) {
            ui.error(e)
        }
    }

    private fun detect() {
        val found = mia.detectStacks(folders).map { it.name }.toSet()
        stackChecks.forEach { (n, p) -> if (n in found) p.first.checked = true }
        ui.message(if (found.isEmpty()) "No stacks detected." else "Detected: ${found.joinToString()}")
    }

    private fun updateNotes() {
        val n = harnessNames.getOrNull(harnessRadio.selected)
        harnessNotes.text = n?.let { name ->
            val d = mia.harnesses.get(name).descriptor
            buildString {
                appendLine(d.notes ?: "")
                appendLine()
                appendLine("Runtime domains: ${d.runtimeDomains.joinToString()}")
                appendLine("Install domains (installer only): ${d.installDomains.joinToString()}")
                if (d.requires.isNotEmpty()) appendLine("Required runtimes: ${d.requires.joinToString()} (added to the image)")
            }
        } ?: "No harness: you will only be able to open a shell in the agent."
    }

    private fun updateRes() {
        resLabel.text = "CPU: ${cpu.value.toInt()}   RAM: ${mem.value.toInt()} GB"
    }

    private fun toProject(): Project {
        val nm = Names.require(name.text.trim(), "Project name")
        if (existing == null && mia.store.exists(nm)) throw MiaException("A project named '$nm' already exists.")
        val hName = harnessNames.getOrNull(harnessRadio.selected)
        val harness = hName?.let { HarnessRef(it, null) }
        val stacks = stackChecks.filter { it.value.first.checked }.map { (n, p) ->
            StackSelection(n, p.second.text.trim().ifEmpty { null })
        }
        val domains = extraDomains.text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { Domains.require(it) }
        val base = existing ?: Project(name = nm)
        return base.copy(
            name = nm,
            folders = folders.toList(),
            stacks = stacks,
            harness = harness,
            network = NetworkConfig(if (netRadio.selected == 1) NetworkMode.OpenLogged else NetworkMode.Allowlist, domains),
            resources = base.resources.copy(cpus = cpu.value.toInt(), memoryGb = mem.value.toInt()),
            mirror = Mirror(mirror.text.trim().ifEmpty { null }),
            githubPackages = parsePackages(base.githubPackages),
            isolation = isoRadio?.let { if (it.selected == 1) Isolation.WindowsUser else Isolation.Container } ?: base.isolation,
        )
    }

    /** "OWNER/REPO [maven-id]" per line; the property names are kept from the project (editable in project.yaml). */
    private fun parsePackages(base: GitHubPackages): GitHubPackages {
        val lines = packages.text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        val repos = lines.map { it.split(Regex("\\s+"))[0] }.distinct()
        val maven = lines.mapNotNull { l -> l.split(Regex("\\s+")).takeIf { it.size >= 2 }?.let { it[1] to it[0] } }.toMap()
        val g = base.copy(repos = repos, maven = maven)
        GitHubPackages.problems(g).firstOrNull()?.let { throw MiaException("GitHub Packages: $it") }
        return g
    }

    private fun summaryText(): String = try {
        val p = toProject()
        ProjectStore.validate(p)
        buildString {
            appendLine("Project    ${p.name}")
            appendLine("Isolation  ${p.isolation.label}")
            appendLine("Folders    ${if (p.folders.isEmpty()) "none (add at least one)" else ""}")
            p.folders.forEach { appendLine("           ${it.host}  →  ${it.agent}") }
            appendLine("Stacks     ${mia.generator.effectiveStacks(p).joinToString { "${it.first.name} ${it.second}" }.ifEmpty { "none" }}")
            if (p.isolation == Isolation.WindowsUser) {
                appendLine("Agent      Windows user ${mia.desktop.config.user}, folders under ${mia.desktop.root}")
                appendLine("Network    not filtered: the agent reaches Internet and your intranet like any local user")
                return@buildString
            }
            appendLine("Harness    ${p.harness?.name?.let { "$it (default, can change at each start)" } ?: "chosen at start"}")
            appendLine("Network    ${p.network.mode.label}")
            if (p.githubPackages.enabled) appendLine("Packages   ${p.githubPackages.repos.joinToString()} through the gateway (token from ${mia.packagesCredentials.gradleProperties})")
            appendLine("Resources  ${p.resources.cpus} CPU, ${p.resources.memoryGb} GB")
            appendLine("User       mia (UID ${p.agentUid}), unprivileged")
            appendLine()
            appendLine("Allowlist:")
            mia.generator.runtimeDomains(p).forEach { appendLine("  $it") }
        }
    } catch (e: Exception) {
        "Incomplete: ${e.message}"
    }

    private fun save() {
        try {
            val p = toProject()
            if (p.folders.isEmpty()) throw MiaException("Add at least one folder in the Folders tab.")
            ProjectStore.validate(p)
            mia.save(p)
            ui.message("Project ${p.name} saved.", LabelStyle.Success)
            ui.replace(ProjectScreen(ui, p.name))
        } catch (e: Exception) {
            ui.error(e)
        }
    }
}
