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
import mia.project.Isolation
import mia.project.Project
import mia.sync.FileState
import mia.sync.InConflictChoice
import mia.sync.PreparedSyncIn

/** Session start: sync in (resolving any conflicts), build, start, verification, then the harness. */
class SessionScreen(ui: Ui, private val name: String) : Screen(ui), SessionOwner {
    override val title = "Start session · $name"
    override val project get() = name
    private lateinit var p: Project
    private lateinit var log: TextArea
    private lateinit var stepLabel: Label
    internal lateinit var actions: Column
    private var locked = false
    /** Continue the previous conversation: no sync in, the agent finds its repository as it left it. */
    private var resume = false

    override fun build(): Widget {
        locked = !mia.locks.acquire(name)
        return if (locked) lockedView(name) else content()
    }

    private fun content(): Widget = column(spacing = 1, padding = PAD) {
        p = mia.store.load(name)
        if (p.isolation == Isolation.WindowsUser) {
            header("Start session: ${p.name}", "1. what ${mia.desktop.config.user} can reach is checked  2. the host folders are copied into its folders  3. you work as ${mia.desktop.config.user} in its own Windows session")
        } else {
            header("Start session: ${p.name}", "1. the host folders are copied into the agent volumes  2. containers are built and started  3. the sandbox is verified  4. harness")
        }
        stepLabel = label("Preparing…", LabelStyle.Accent)
        log = logArea("Progress")
        actions = column(spacing = 1) { row { button("&Cancel") { ui.back() } } }
    }

    override fun onShow() {
        if (locked) return
        if (desktop) checkDesktop() else chooseHarness()
    }

    private val desktop: Boolean get() = p.isolation == Isolation.WindowsUser

    /**
     * Desktop mode: no harness and no containers. First the agent's user is checked (it must not reach the user's
     * files), then the folders are copied into the agent's copies and the user switches to the agent's session.
     */
    private fun checkDesktop() {
        stepLabel.text = "Checking what ${mia.desktop.config.user} can reach…"
        ui.background({ mia.verifyDesktop(p) }, onError = ::failed) { v ->
            logChecks(v)
            if (v.passed) return@background startSync()
            stepLabel.text = "The check found ${v.fail} failures: ${mia.desktop.config.user} may reach files it should not."
            stepLabel.variant = LabelStyle.Error
            setActions {
                button("&Back", ButtonVariant.Primary) { ui.back() }
                button("Continue &anyway") { startSync() }
            }
        }
    }

    private fun logChecks(v: Mia.VerifyResult) {
        log.appendLine("")
        log.appendLine("Check: ${v.ok} OK, ${v.warn} warnings, ${v.fail} failures")
        v.checks.forEach { log.appendLine("  %-6s %s".format(it.level, it.message)) }
    }

    /** Desktop mode: the copies are ready; the agent works in its own Windows session. */
    private fun desktopReady() {
        val d = mia.desktop
        val dirs = p.folders.map { d.agentDir(p, it) }
        log.appendLine("")
        dirs.forEach { log.appendLine("Agent's copy: $it") }
        stepLabel.text = "Ready. Switch user to ${d.config.user} (Ctrl+Alt+Del or Win+L → Switch user), open ${dirs.firstOrNull().orEmpty()} " +
            "and work there with the tools you like. Come back to this session for the review: nothing reaches your folders without it."
        stepLabel.variant = LabelStyle.Success
        setActions {
            button("&Review the changes", ButtonVariant.Primary) { ui.replace(ReviewScreen(ui, p.name)) }
            button("&Back") { ui.backTo { it is ProjectScreen } }
        }
    }

    /** The harness is chosen for each session; the last one used comes first. */
    private fun chooseHarness() {
        stepLabel.text = "Choose the harness for this session."
        val last = p.harness?.name
        val names = mia.harnesses.all().map { it.descriptor.name }.sortedBy { if (it == last) 0 else 1 }
        val versions = mia.global.harnessVersions
        fun label(n: String): String {
            if (n == SHELL_ONLY) return "Shell only (no harness)"
            val title = mia.harnesses.get(n).descriptor.title
            val v = versions[n]?.let { "  $it" } ?: "  (not installed)"
            return "$title$v" + if (n == last) "  · last used" else ""
        }
        ui.choose("Harness for this session", names + SHELL_ONLY, ::label, onCancel = { ui.back() }) { n ->
            p = if (n == SHELL_ONLY) p.copy(harness = null) else mia.rememberHarness(p, n)
            log.appendLine("Harness: ${label(n)}")
            if (n == SHELL_ONLY) return@choose startShell()
            ensureModel(n) { if (mia.canResume(p, n)) chooseConversation(n) else checkHarness() }
        }
    }

    /** The commits this session brings back credit the model that wrote them: it must be declared before starting. */
    private fun ensureModel(harness: String, next: () -> Unit) {
        if (!mia.modelRequired(p) || mia.modelCoAuthor(p) != null) {
            mia.modelCoAuthor(p)?.let { log.appendLine("Model: ${it.ident} (change it in Harnesses → Model)") }
            return next()
        }
        stepLabel.text = "Which model does $harness use? Imported commits credit it with Co-Authored-By."
        chooseModel(mia.harnesses.get(harness).descriptor.title, mia.modelFamiliesOf(p), null, onCancel = { ui.back() }) { m ->
            ui.background({ mia.declareModel(p, m) }, onError = ::failed) { q ->
                p = q
                log.appendLine("Model: ${m.ident}")
                next()
            }
        }
    }

    /**
     * The agent's memory and its repository must agree: a new conversation gets the host's current state, the previous
     * one continues on the repository exactly as the agent left it, with no sync in.
     */
    private fun chooseConversation(harness: String) {
        stepLabel.text = "New conversation, or continue the previous one?"
        val how = if (mia.harnesses.get(harness).descriptor.resumeArgs.isEmpty()) "; resume it from inside $harness" else ""
        fun label(r: Boolean) =
            if (r) "Continue the previous $harness conversation  (no sync: the agent finds its repository as it left it$how)"
            else "New conversation  (the agent receives the host's current state)"
        ui.choose("Conversation", listOf(false, true), ::label, onCancel = { ui.back() }) { r ->
            resume = r
            log.appendLine(if (r) "Conversation: continue the previous one" else "Conversation: new")
            checkHarness()
        }
    }

    private fun checkHarness() {
        stepLabel.text = "Checking the harness…"
        ui.background({ mia.harnessStatus(p) }, onError = ::failed) { status ->
            when (status) {
                is Mia.HarnessStatus.NotInstalled -> askInstall(status.name, null, "${status.name} is not installed yet.")
                is Mia.HarnessStatus.Missing -> askInstall(
                    status.name, status.version,
                    "${status.name} ${status.version} is not in the harness volume (it was removed, or this is another Docker host).",
                )
                else -> proceed()
            }
        }
    }

    private fun proceed() = if (resume) startContinue() else startSync()

    /** The harness cannot run: install it now (latest, or the version the project refers to), or go on with a shell. */
    internal fun askInstall(harness: String, version: String?, why: String) {
        stepLabel.text = "$why Without it the session can only open a shell."
        stepLabel.variant = LabelStyle.Warning
        setActions {
            button("&Install ${version?.let { "$harness $it" } ?: harness} and start", ButtonVariant.Primary) {
                setActions { button("Please wait…") {} }
                stepLabel.variant = LabelStyle.Accent
                ui.background({ pr -> mia.installHarness(harness, version, activate = true, progress = pr) }, onProgress = ::progress, onError = ::failed) { v ->
                    log.appendLine("$harness $v installed.")
                    proceed()
                }
            }
            button("Start with &shell only") { p = p.copy(harness = null); resume = false; startShell() }
            button("&Cancel") { ui.back() }
        }
    }

    private fun startSync() {
        setActions { button("&Cancel") { ui.back() } }
        stepLabel.variant = LabelStyle.Accent
        stepLabel.text = "Preparing…"
        ui.background({ pr -> mia.prepareSyncIn(p, pr) }, onProgress = ::progress, onError = ::failed) { prepared ->
            val conflicts = prepared.flatMap { pr -> pr.plan.conflicts.map { pr to it } }
            prepared.forEach { pr ->
                log.appendLine("${pr.folder.folder.name}: ${pr.plan.copy.size} to copy, ${pr.plan.delete.size} to delete, ${pr.plan.pending.size} pending agent changes, ${pr.plan.conflicts.size} conflicts")
            }
            if (conflicts.isEmpty()) applySync(prepared, emptyMap())
            else showConflicts(prepared, conflicts)
        }
    }

    /** Continue: no sync in. Says what changed on the host meanwhile, since the agent will not see it. */
    private fun startContinue() = withoutSync { total ->
        stepLabel.text = "The host changed $total files since the last sync. Continuing the conversation, the agent does not see them: " +
            "they reach it with the next new conversation, and files changed on both sides are reviewed at the end of the session."
        setActions {
            button("C&ontinue anyway", ButtonVariant.Primary) { launchWithoutSync() }
            button("Start a &new conversation") { resume = false; startSync() }
            button("&Cancel") { ui.back() }
        }
    }

    /**
     * Shell only: by default it touches nothing, neither the agent's volumes nor the conversation a later session can
     * continue. Syncing first is a choice, and it starts a new conversation like any sync in.
     */
    private fun startShell() = withoutSync { total ->
        stepLabel.text = "The host changed $total files since the last sync. The shell opens on the agent's volumes as they are; " +
            "syncing first brings them in, and the next session starts a new conversation."
        setActions {
            button("Open &without syncing", ButtonVariant.Primary) { launchWithoutSync() }
            button("&Sync first") { startSync() }
            button("&Cancel") { ui.back() }
        }
    }

    /** Counts the host changes since the last sync; with none it starts at once, otherwise [ask] decides. */
    private fun withoutSync(ask: (total: Int) -> Unit) {
        setActions { button("&Cancel") { ui.back() } }
        stepLabel.variant = LabelStyle.Accent
        stepLabel.text = "Checking what changed on the host since the last sync…"
        ui.background({ pr -> mia.prepareSyncIn(p, pr) }, onProgress = ::progress, onError = ::failed) { prepared ->
            fun changed(pr: PreparedSyncIn) = pr.plan.copy.size + pr.plan.delete.size + pr.plan.conflicts.size
            prepared.forEach { log.appendLine("${it.folder.folder.name}: ${changed(it)} files changed on the host since the last sync") }
            val total = prepared.sumOf { changed(it) }
            if (total == 0) return@background launchWithoutSync()
            stepLabel.variant = LabelStyle.Warning
            ask(total)
        }
    }

    private fun launchWithoutSync() {
        setActions { button("Please wait…") {} }
        stepLabel.variant = LabelStyle.Accent
        ui.background({ pr ->
            SessionMarker.mark(mia, p)
            mia.up(p, pr)
        }, onProgress = ::progress, onError = ::failed) { verify -> showVerify(verify) }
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
            if (desktop) null else mia.up(p, pr)
        }, onProgress = ::progress, onError = ::failed) { verify -> if (verify == null) desktopReady() else showVerify(verify) }
    }

    private fun showVerify(v: Mia.VerifyResult) {
        logChecks(v)
        val cmd = runCatching { mia.harnessCommand(p, resume) }
        val hName = p.harness?.name
        if (v.passed) {
            stepLabel.text = "Sandbox ready. " + (if (cmd.isFailure) cmd.exceptionOrNull()!!.message + " This session opens a shell only." else "When you close the harness, Mia opens the review of the changes.")
            stepLabel.variant = if (cmd.isFailure) LabelStyle.Warning else LabelStyle.Success
        } else {
            stepLabel.text = "The check found ${v.fail} failures: the sandbox may not be locked down as intended."
            stepLabel.variant = LabelStyle.Error
        }
        setActions {
            if (cmd.isSuccess && hName != null) {
                button(if (resume) "&Continue in $hName" else "&Open $hName", ButtonVariant.Primary) { openHarness(v, cmd.getOrThrow(), hName) }
            }
            button("&Shell") { openHarness(v, listOf("bash")) }
            button("&Back") { ui.backTo { it is ProjectScreen } }
        }
    }

    /** [harness] is set when the harness opens, not the shell: its conversation is the one a later session can continue. */
    private fun openHarness(v: Mia.VerifyResult, command: List<String>, harness: String? = null) {
        val go = {
            harness?.let { mia.rememberConversation(p, it) }
            ui.quit(Exit.Interactive(p, command, Route.Review(p.name)))
        }
        if (v.passed) go()
        else ui.confirm("Check failed", "The sandbox check reported failures. Open the agent anyway?", yes = "Open anyway") { if (it) go() }
    }

    private companion object {
        const val SHELL_ONLY = ""
    }
}
