package mia.tui

import dev.billionaire.button
import dev.billionaire.column
import dev.billionaire.label
import dev.billionaire.listView
import dev.billionaire.render.ButtonVariant
import dev.billionaire.row
import dev.billionaire.widgets.Dim
import dev.billionaire.widgets.Label
import dev.billionaire.widgets.LabelStyle
import dev.billionaire.widgets.ListView
import dev.billionaire.widgets.TextArea
import dev.billionaire.widgets.Widget
import mia.harness.HarnessDescriptor
import mia.harness.InstalledHarness
import mia.harness.ModelRef

/**
 * Harnesses, for every project: installed versions in the shared volume, with one active version per harness. Changes
 * take effect at each project's next session; the harness itself is chosen when a session starts.
 */
class HarnessScreen(ui: Ui) : Screen(ui) {
    override val title = "Harnesses"
    private lateinit var info: Label
    private lateinit var list: ListView<InstalledHarness>
    private lateinit var log: TextArea

    override fun build(): Widget = column(spacing = 1, padding = PAD) {
        header(
            "Harnesses",
            "Installed once in a shared read-only volume and used by every project. Each harness has one active version (●): " +
                "Install, Update, Use and Rollback change it for all projects, from their next session. " +
                "The harness for a session is chosen when it starts.",
        )
        info = label("", LabelStyle.Muted) { wrap = true }
        list = listView(emptyList(), { h ->
            val active = mia.activeVersion(h.name) == h.version
            "%s %-18s %-14s installed %s".format(if (active) "●" else " ", h.name, h.version, h.installedAt)
        }) { title = "Installed versions"; height = Dim.Fixed(10); mono = true }
        row(spacing = 2) {
            button("&Install…", ButtonVariant.Primary) { install() }
            button("&Update") { update() }
            button("Use &this one") { list.selectedItem?.let { use(it) } }
            button("R&ollback") { rollback() }
            button("Re&move") { list.selectedItem?.let { remove(it) } }
            button("Mod&el…") { model() }
            button("&Mirror…") { mirror() }
            button("&Back") { ui.back() }
        }
        log = logArea("Installer output")
    }

    override fun onShow() = refresh()

    private fun refresh() {
        val g = mia.global
        info.text = "Active: " + (g.harnessVersions.entries.joinToString { "${it.key} ${it.value}" }.ifEmpty { "none yet" }) +
            "\nModels (Co-Authored-By on imported commits): " + (g.harnessModels.entries.joinToString { "${it.key} ${it.value.name}" }.ifEmpty { "none declared" }) +
            "\nInstall mirror: " + (g.harnessMirror ?: "none (public npm and PyPI registries)")
        ui.background({ mia.harnessStore.installed() }, onError = { list.items = emptyList() }) { list.items = it }
    }

    private fun out(line: String) = log.appendLine(line)

    private fun install() {
        val names = mia.harnesses.all().map { it.descriptor.name }
        ui.choose("Install harness", names, { n -> mia.harnesses.get(n).descriptor.title + "  ($n)" + (mia.activeVersion(n)?.let { "  active $it" } ?: "") }) { n ->
            ui.prompt("Version", "Version of $n to install (empty = latest). It becomes the active one if $n has none yet; otherwise use Use this one.") { v ->
                log.text = ""
                ui.background({ pr -> mia.installHarness(n, v.ifEmpty { null }, activate = false, progress = pr) }, onProgress = ::out) { ver ->
                    ui.message("$n $ver installed (active: ${mia.activeVersion(n)}).", LabelStyle.Success)
                    refresh()
                }
            }
        }
    }

    /** The harness Update and Rollback act on: the selected row, otherwise ask. */
    private fun withTarget(action: String, block: (String) -> Unit) {
        list.selectedItem?.let { return block(it.name) }
        val names = mia.global.harnessVersions.keys.toList()
        if (names.isEmpty()) return ui.alert(action, "No harness installed yet: use Install.")
        ui.choose(action, names, { n -> "$n  active ${mia.activeVersion(n)}" }, onPick = block)
    }

    private fun update() = withTarget("Update") { name ->
        val current = mia.activeVersion(name)
        log.text = ""
        ui.background({ pr -> mia.latestHarness(name, pr) }, onProgress = ::out) { latest ->
            if (latest.version == current) { ui.alert("Update", "$name is already at the latest version (${latest.version})."); return@background }
            val age = latest.ageDays()
            val minAge = mia.global.harnessMinAgeDays
            val warn = if (age != null && age < minAge) "\n\nWARNING: this version was published ${age} days ago. It is safer to prefer versions published at least $minAge days ago." else ""
            ui.confirm("Update $name", "Install $name ${latest.version} next to ${current ?: "—"} and make it the active version for all projects?$warn", yes = "Install") { ok ->
                if (!ok) return@confirm
                ui.background({ pr -> mia.installHarness(name, latest.version, activate = true, progress = pr) }, onProgress = ::out) { ver ->
                    ui.message("$name $ver active for all projects, from their next session.", LabelStyle.Success); refresh()
                }
            }
        }
    }

    private fun use(h: InstalledHarness) {
        ui.background({ mia.useHarness(h.name, h.version) }) {
            ui.message("${h.name} ${h.version} active for all projects, from their next session."); refresh()
        }
    }

    private fun rollback() = withTarget("Rollback") { name ->
        val prev = mia.previousVersion(name) ?: return@withTarget ui.alert("Rollback", "No version of $name installed before the active one.")
        use(InstalledHarness(name, prev, ""))
    }

    private fun remove(h: InstalledHarness) {
        ui.confirm("Remove", "Remove ${h.name} ${h.version} from the shared volume?", yes = "Remove") { ok ->
            if (ok) ui.background({ mia.removeHarnessVersion(h.name, h.version) }) { refresh() }
        }
    }

    /**
     * Declares the model a harness uses: Mia adds "Co-Authored-By: <model> <email>" to the commits it imports from the
     * agent. Not for harnesses that add their own line (Claude Code).
     */
    private fun model() {
        val all = mia.harnesses.all().map { it.descriptor }.filter { !it.ownCoAuthor }
        val pre = list.selectedItem?.name?.let { n -> all.firstOrNull { it.name == n } }
        if (pre != null) return pickModel(pre)
        ui.choose("Model of which harness?", all, { d -> d.title + "  (${d.name})" + (mia.global.harnessModels[d.name]?.let { "  · ${it.name}" } ?: "") }) { pickModel(it) }
    }

    /**
     * The list holds the harness's models (the user's own list once edited) and the actions that update it: adding a
     * model also declares it; removing one leaves the declared model as it is.
     */
    private fun pickModel(d: HarnessDescriptor) {
        val none = "(none: no Co-Authored-By line)"
        val addItem = "+ Add a model to the list…"
        val removeItem = "- Remove a model from the list…"
        val resetItem = "* Back to the built-in list"
        val models = mia.modelsOf(d.name)
        val current = mia.global.harnessModels[d.name]
        val items = buildList {
            add(none)
            models.forEach { add(it.ident) }
            current?.ident?.takeIf { c -> models.none { it.ident == c } }?.let { add(it) }
            add(addItem)
            if (models.isNotEmpty()) add(removeItem)
            if (mia.modelListEdited(d.name)) add(resetItem)
        }
        ui.choose("Model used by ${d.title}" + (current?.let { " (now ${it.name})" } ?: ""), items, { it }) { pick ->
            when (pick) {
                none -> save(d, null)
                addItem -> ui.prompt("Add a model for ${d.title}", "Name and company address, as in the commit line (e.g. GPT-5 <noreply@openai.com>). It is added to the list and declared.") { text ->
                    val m = ModelRef.parse(text) ?: return@prompt ui.alert("Model", "Write it as: Name <noreply@company.com>.")
                    ui.background({ mia.setModelList(d.name, mia.modelsOf(d.name) + m) }) { save(d, m) }
                }
                removeItem -> ui.choose("Remove from the list of ${d.title}", models, { it.ident }) { m ->
                    ui.background({ mia.setModelList(d.name, mia.modelsOf(d.name) - m) }) {
                        ui.message("${m.name} removed from the list of ${d.title}." + (if (m == current) " It stays declared until you pick another." else ""))
                        pickModel(d)
                    }
                }
                resetItem -> ui.confirm("Model list", "Drop your list for ${d.title} and go back to the one in its descriptor? The declared model is not changed.", yes = "Reset") { ok ->
                    if (ok) ui.background({ mia.setModelList(d.name, null) }) { pickModel(d) }
                }
                else -> save(d, models.firstOrNull { it.ident == pick } ?: current)
            }
        }
    }

    private fun save(d: HarnessDescriptor, m: ModelRef?) {
        ui.background({ mia.setHarnessModel(d.name, m) }) {
            ui.message(if (m == null) "${d.title}: no Co-Authored-By line." else "${d.title}: commits imported from now on get Co-Authored-By: ${m.ident}", LabelStyle.Success)
            refresh()
        }
    }

    private fun mirror() {
        ui.prompt(
            "Install mirror",
            "Company npm/PyPI registry used only to install harnesses (e.g. https://nexus.example.internal/repository/npm/). Empty = public registries.",
            initial = mia.global.harnessMirror.orEmpty(),
        ) { url ->
            ui.background({ mia.setHarnessMirror(url) }) { refresh() }
        }
    }
}
