package mia.tui

import dev.billionaire.button
import dev.billionaire.column
import dev.billionaire.label
import dev.billionaire.listView
import dev.billionaire.render.ButtonVariant
import dev.billionaire.row
import dev.billionaire.textArea
import dev.billionaire.widgets.Column
import dev.billionaire.widgets.Dim
import dev.billionaire.widgets.Label
import dev.billionaire.widgets.LabelStyle
import dev.billionaire.widgets.ListView
import dev.billionaire.widgets.TextArea
import dev.billionaire.widgets.Widget
import mia.Mia
import mia.project.Project
import mia.sync.FileState
import mia.sync.InConflictChoice
import mia.sync.PreparedSyncIn

/** Session start: sync in (resolving any conflicts), build, start, verification, then the harness. */
class SessionScreen(ui: Ui, private val name: String) : Screen(ui) {
    override val title = "Start session · $name"
    private lateinit var p: Project
    private lateinit var log: TextArea
    private lateinit var stepLabel: Label
    private lateinit var actions: Column

    override fun build(): Widget = column(spacing = 1, padding = PAD) {
        p = mia.store.load(name)
        header("Start session: ${p.name}", "1. the host folders are copied into the agent volumes  2. containers are built and started  3. the sandbox is verified  4. harness")
        stepLabel = label("Preparing…", LabelStyle.Accent)
        log = logArea("Progress")
        actions = column(spacing = 1) { row { button("&Cancel") { ui.back() } } }
    }

    override fun onShow() {
        ui.background({ pr -> mia.prepareSyncIn(p, pr) }, onProgress = ::progress, onError = ::failed) { prepared ->
            val conflicts = prepared.flatMap { pr -> pr.plan.conflicts.map { pr to it } }
            prepared.forEach { pr ->
                log.appendLine("${pr.folder.folder.name}: ${pr.plan.copy.size} to copy, ${pr.plan.delete.size} to delete, ${pr.plan.pending.size} pending agent changes, ${pr.plan.conflicts.size} conflicts")
            }
            if (conflicts.isEmpty()) applySync(prepared, emptyMap())
            else showConflicts(prepared, conflicts)
        }
    }

    private fun progress(m: String) {
        log.appendLine(m)
        if (!m.startsWith(" ") && m.length < 120) stepLabel.text = m
    }

    private fun failed(e: Throwable) {
        stepLabel.text = "Start aborted"
        stepLabel.variant = LabelStyle.Error
        log.appendLine("ERROR: ${e.message}")
        setActions { button("&Back", ButtonVariant.Primary) { ui.back() } }
        ui.error(e)
    }

    private fun setActions(build: dev.billionaire.widgets.Row.() -> Unit) {
        actions.clear()
        actions.row(spacing = 2, init = build)
        app.requestLayout()
        app.post { app.focusNext() }
    }

    private fun showConflicts(prepared: List<PreparedSyncIn>, conflicts: List<Pair<PreparedSyncIn, FileState>>) {
        stepLabel.text = "${conflicts.size} files changed both on the host and in the agent: choose which version to keep"
        stepLabel.variant = LabelStyle.Warning
        val choices = HashMap<Pair<String, String>, InConflictChoice>()
        lateinit var lv: ListView<Pair<PreparedSyncIn, FileState>>
        lateinit var diff: TextArea
        fun key(c: Pair<PreparedSyncIn, FileState>) = c.first.folder.folder.name to c.second.path
        fun label(c: Pair<PreparedSyncIn, FileState>): String {
            val ch = when (choices[key(c)]) { InConflictChoice.Host -> "[host ]"; InConflictChoice.Agent -> "[agent]"; null -> "[  ?  ]" }
            return "$ch ${c.first.folder.folder.name}/${c.second.path}"
        }
        actions.clear()
        actions.row(spacing = 1) {
            height = Dim.Fixed(14)
            lv = listView(conflicts, ::label) {
                title = "Conflicts"
                width = Dim.Fill(2)
                onSelect = { _, c -> ui.background({ c.first.folder.diff(c.second.path) }, onError = {}) { diff.text = it } }
            }
            diff = textArea("") { editable = false; width = Dim.Fill(3); title = "Differences host → agent" }
        }
        actions.label("Host: the agent gets the host version (its change is lost).  Agent: the agent's version stays, and you review it at the end of the session.", LabelStyle.Muted) { wrap = true }
        actions.row(spacing = 2) {
            button("Use &host") { lv.selectedItem?.let { choices[key(it)] = InConflictChoice.Host; lv.items = lv.items; lv.selectedIndex++ } }
            button("Keep &agent") { lv.selectedItem?.let { choices[key(it)] = InConflictChoice.Agent; lv.items = lv.items; lv.selectedIndex++ } }
            button("All host") { conflicts.forEach { choices[key(it)] = InConflictChoice.Host }; lv.items = lv.items }
            button("All agent") { conflicts.forEach { choices[key(it)] = InConflictChoice.Agent }; lv.items = lv.items }
            button("C&ontinue", ButtonVariant.Primary) {
                val missing = conflicts.count { key(it) !in choices }
                if (missing > 0) return@button ui.alert("Conflicts", "Choose a version for every file ($missing missing).")
                val byFolder = choices.entries.groupBy({ it.key.first }, { it.key.second to it.value }).mapValues { it.value.toMap() }
                applySync(prepared, byFolder)
            }
            button("&Cancel start") { ui.back() }
        }
        app.requestLayout()
        lv.selectedItem?.let { c -> ui.background({ c.first.folder.diff(c.second.path) }, onError = {}) { diff.text = it } }
    }

    private fun applySync(prepared: List<PreparedSyncIn>, choices: Map<String, Map<String, InConflictChoice>>) {
        setActions { button("Please wait…") {} }
        stepLabel.variant = LabelStyle.Accent
        ui.background({ pr ->
            val results = mia.applySyncIn(p, prepared, choices, pr)
            results.flatMap { it.branchNotes }.forEach { pr.step(it) }
            SessionMarker.mark(mia, p)
            mia.up(p, pr)
        }, onProgress = ::progress, onError = ::failed) { verify -> showVerify(verify) }
    }

    private fun showVerify(v: Mia.VerifyResult) {
        log.appendLine("")
        log.appendLine("Sandbox check: ${v.ok} OK, ${v.warn} warnings, ${v.fail} failures")
        v.checks.forEach { log.appendLine("  %-6s %s".format(it.level, it.message)) }
        p = mia.store.load(name)
        val cmd = runCatching { mia.harnessCommand(p) }
        val hName = p.harness?.name
        if (v.passed) {
            stepLabel.text = "Sandbox ready. " + (if (cmd.isFailure) cmd.exceptionOrNull()!!.message else "When you close the harness, Mia opens the review of the changes.")
            stepLabel.variant = if (cmd.isFailure) LabelStyle.Warning else LabelStyle.Success
        } else {
            stepLabel.text = "The check found ${v.fail} failures: the sandbox may not be locked down as intended."
            stepLabel.variant = LabelStyle.Error
        }
        setActions {
            if (cmd.isSuccess && hName != null) {
                button("&Open $hName", ButtonVariant.Primary) { openHarness(v, cmd.getOrThrow()) }
            }
            button("&Shell") { openHarness(v, listOf("bash")) }
            button("&Back") { ui.backTo { it is ProjectScreen } }
        }
    }

    private fun openHarness(v: Mia.VerifyResult, command: List<String>) {
        val go = { ui.quit(Exit.Interactive(p, command, Route.Review(p.name))) }
        if (v.passed) go()
        else ui.confirm("Check failed", "The sandbox check reported failures. Open the agent anyway?", yes = "Open anyway") { if (it) go() }
    }
}
