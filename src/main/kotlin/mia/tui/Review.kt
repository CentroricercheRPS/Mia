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
import mia.git.HostGit
import mia.network.ProxyLog
import mia.project.NetworkMode
import mia.project.Isolation
import mia.project.Project
import mia.sync.CommitDecision
import mia.sync.CommitItem
import mia.sync.CommitOutcome
import mia.sync.FileDecision
import mia.sync.FileItem
import mia.sync.FileKind
import mia.sync.PreparedSyncOut
import mia.sync.SyncOut

/**
 * Review of the agent's commits (with editable messages), then of the uncommitted files, then application on the
 * host. Nothing reaches the host without an explicit choice. It can run at any time, also from a second Mia while
 * the agent keeps working: it works on a picture of the changes taken when it opens. When no other Mia holds the
 * session (the harness has been closed), it ends by offering to stop the containers.
 */
class ReviewScreen(ui: Ui, private val name: String) : Screen(ui), SessionOwner {
    override val title = "Review · $name"
    override val project get() = name
    private var locked = false
    /** Another Mia holds the session (the agent is at work): the containers are not this review's to stop. */
    private var midSession = false
    private lateinit var p: Project
    private lateinit var body: Column
    private lateinit var stepLabel: Label
    private var prepared: List<PreparedSyncOut> = emptyList()
    private val commitDecisions = LinkedHashMap<String, CommitDecision>()
    private val editedMessages = HashMap<String, String>()
    private val fileDecisions = HashMap<Pair<String, String>, FileDecision>()

    override fun build(): Widget {
        midSession = !mia.locks.acquire(name)
        locked = !mia.reviewLocks.acquire(name)
        return if (locked) reviewBusyView() else content()
    }

    private fun reviewBusyView(): Widget = column(spacing = 1, padding = PAD) {
        header(
            "Review in use: $name",
            "Another Mia has a review of $name open. Two reviews at once would apply against the same base: " +
                "finish that one, then retry." + holderHint(name, mia.reviewLocks),
        )
        row(spacing = 2) {
            button("&Retry", ButtonVariant.Primary) { ui.replace(ReviewScreen(ui, name)) }
            button("&Back") { ui.back() }
        }
    }

    private fun content(): Widget = column(spacing = 1, padding = PAD) {
        p = mia.store.load(name)
        header(
            "Review: ${p.name}",
            "Review the agent's commits and files. Only what you approve reaches your folders. " +
                if (midSession) "The agent keeps working: this review shows its changes as they are now, and later ones come at the next review."
                else "",
        )
        stepLabel = label("Reading the agent's changes…", LabelStyle.Accent)
        body = column(spacing = 1) { height = Dim.Fill() }
    }

    override fun onShow() {
        if (locked) return
        val log = body.logArea("Progress")
        ui.background({ pr -> mia.prepareSyncOut(p, pr) }, onProgress = { log.appendLine(it) }, onError = { e ->
            stepLabel.text = "Could not read the changes"; stepLabel.variant = LabelStyle.Error
            body.row { button("&Back") { ui.back() } }
            ui.error(e)
        }) { prep ->
            prepared = prep
            val merges = prep.flatMap { it.skippedMerges }
            if (merges.isNotEmpty()) ui.alert("Merge commits", "These merge commits are not replayed (the commits they contain are):\n" + merges.joinToString("\n"))
            when {
                prep.all { it.isEmpty } -> showSummary()
                prep.any { it.commits.isNotEmpty() } -> showCommits()
                else -> showFiles()
            }
        }
    }

    private fun resetBody(): Column {
        body.clear()
        app.requestLayout()
        app.post { app.focusNext() }
        return body
    }

    // ------------------------------------------------------------------ commits

    private fun showCommits() {
        val commits = prepared.flatMap { it.commits }
        stepLabel.text = "Step 1 of 2 · ${commits.size} agent commits: accept (you can edit the message), reject or defer"
        stepLabel.variant = LabelStyle.Accent
        lateinit var lv: ListView<CommitItem>
        lateinit var info: Label
        lateinit var stat: TextArea
        lateinit var msg: TextArea
        var current: CommitItem? = null

        fun mark(c: CommitItem) = when (val d = commitDecisions[c.info.sha]) {
            is CommitDecision.Accept -> if (d.message != c.info.message) "[✓ ✎]" else "[✓  ]"
            CommitDecision.Reject -> "[✗  ]"
            CommitDecision.Defer -> "[…  ]"
            null -> "[ ?  ]"
        }
        fun saveEdit() {
            val c = current ?: return
            editedMessages[c.info.sha] = msg.text
            val d = commitDecisions[c.info.sha]
            if (d is CommitDecision.Accept) commitDecisions[c.info.sha] = CommitDecision.Accept(msg.text)
        }
        fun show(c: CommitItem) {
            saveEdit()
            current = c
            info.text = "${c.info.short} · branch ${c.branch} · ${c.info.authorName} <${c.info.authorEmail}> · ${c.info.authorDate}"
            stat.text = c.stat.ifBlank { "(no files)" }
            msg.text = editedMessages[c.info.sha] ?: c.info.message
        }
        fun decide(d: (CommitItem) -> CommitDecision) {
            val c = lv.selectedItem ?: return
            saveEdit()
            commitDecisions[c.info.sha] = d(c)
            lv.items = lv.items
            if (lv.selectedIndex < lv.items.size - 1) lv.selectedIndex++
        }

        val b = resetBody()
        b.row(spacing = 1) {
            height = Dim.Fill()
            lv = listView(commits, { c -> "${mark(c)} ${c.info.short} %-12s %s".format(c.branch.take(12), c.info.subject) }) {
                title = "Commits (oldest first)"
                width = Dim.Fill(2)
                onSelect = { _, c -> show(c) }
            }
            column(spacing = 0) {
                width = Dim.Fill(3)
                info = label("", LabelStyle.Muted) { wrap = true }
                stat = textArea("") { editable = false; height = Dim.Fill(); title = "Changed files" }
                msg = textArea("") { height = Dim.Fixed(8); title = "Commit message (editable)" }
            }
        }
        b.row(spacing = 2) {
            val ident = runCatching { prepared.firstNotNullOfOrNull { HostGit(it.folder.hostDir).userIdent() } }.getOrNull() ?: "you"
            label("Author on the host: $ident" + (mia.modelCoAuthor(p)?.let { ", with Co-Authored-By: ${it.ident}" } ?: if (mia.modelRequired(p)) ", with Co-Authored-By: the model (asked before applying)" else ""), LabelStyle.Muted)
        }
        b.row(spacing = 2) {
            button("&Accept", ButtonVariant.Primary) { decide { CommitDecision.Accept(msg.text) } }
            button("&Reject") { decide { CommitDecision.Reject } }
            button("&Defer") { decide { CommitDecision.Defer } }
            button("Accep&t all") {
                saveEdit()
                commits.forEach { c -> if (commitDecisions[c.info.sha] == null) commitDecisions[c.info.sha] = CommitDecision.Accept(editedMessages[c.info.sha] ?: c.info.message) }
                lv.items = lv.items
            }
            button("Full di&ff") {
                val c = lv.selectedItem ?: return@button
                val dir = prepared.first { pr -> pr.commits.any { it.info.sha == c.info.sha } }.folder.hostDir
                ui.background({ HostGit(dir).patch(c.info.sha) }) { ui.showText("Commit ${c.info.short}", it) }
            }
            button("&Next", ButtonVariant.Primary) {
                saveEdit()
                val missing = commits.count { commitDecisions[it.info.sha] == null }
                val next = { if (prepared.any { it.files.isNotEmpty() }) showFiles() else showSummary() }
                if (missing > 0) ui.confirm("Undecided commits", "$missing commits without a decision will be deferred (they stay in the agent). Continue?", yes = "Continue") { if (it) next() }
                else next()
            }
            button("E&xit without applying") { leave() }
        }
        lv.selectedItem?.let { show(it) }
    }

    // ------------------------------------------------------------------ files

    private data class Row(val folder: PreparedSyncOut, val item: FileItem) {
        val key get() = folder.folder.folder.name to item.path
    }

    private fun showFiles() {
        val rows = prepared.flatMap { pr -> pr.files.map { Row(pr, it) } }
        val hasGit = prepared.any { it.commits.isNotEmpty() || it.branchTips.isNotEmpty() }
        stepLabel.text = "Step ${if (hasGit) "2 of 2" else "1 of 1"} · ${rows.size} ${if (hasGit) "uncommitted " else ""}files changed by the agent"
        stepLabel.variant = LabelStyle.Accent
        lateinit var lv: ListView<Row>
        lateinit var diff: TextArea

        fun mark(r: Row) = when (fileDecisions[r.key]) {
            FileDecision.Apply -> "[apply  ]"
            FileDecision.Reject -> "[discard]"
            FileDecision.Defer -> "[defer  ]"
            FileDecision.KeepBoth -> "[both   ]"
            null -> "[   ?   ]"
        }
        fun kind(k: FileKind) = when (k) { FileKind.Added -> "new"; FileKind.Modified -> "changed"; FileKind.Deleted -> "deleted" }
        fun showDiff(r: Row) {
            diff.text = "…"
            ui.background({ r.folder.folder.snapshotDiff(r.item.path, r.folder.snapshot) }, onError = { diff.text = "Diff not available: ${it.message}" }) { diff.text = it.ifBlank { "(no textual differences)" } }
        }
        fun decide(d: FileDecision) {
            val r = lv.selectedItem ?: return
            if (d == FileDecision.KeepBoth && !r.item.conflict) return ui.alert("Keep both", "Only available for conflicting files.")
            fileDecisions[r.key] = d
            lv.items = lv.items
            if (lv.selectedIndex < lv.items.size - 1) lv.selectedIndex++
        }

        val b = resetBody()
        b.label("⚠ conflict: also changed on the host during the session.   ⚙ executable: build, CI, IDE or script that will run on your machine: read it carefully.", LabelStyle.Muted) { wrap = true }
        b.row(spacing = 1) {
            height = Dim.Fill()
            lv = listView(rows, { r ->
                val flags = (if (r.item.conflict) "⚠" else " ") + (if (r.item.sensitive) "⚙" else " ")
                "${mark(r)} $flags %-7s %s/%s".format(kind(r.item.kind), r.folder.folder.folder.name, r.item.path)
            }) {
                title = "Files"
                width = Dim.Fill(2)
                mono = true
                onSelect = { _, r -> showDiff(r) }
            }
            diff = textArea("") { editable = false; width = Dim.Fill(3); title = "Differences host → agent" }
        }
        b.row(spacing = 2) {
            button("&Apply", ButtonVariant.Primary) { decide(FileDecision.Apply) }
            button("D&iscard") { decide(FileDecision.Reject) }
            button("&Defer") { decide(FileDecision.Defer) }
            button("Keep &both") { decide(FileDecision.KeepBoth) }
            button("Apply all &without conflicts") {
                rows.filter { !it.item.conflict && fileDecisions[it.key] == null }.forEach { fileDecisions[it.key] = FileDecision.Apply }
                lv.items = lv.items
            }
            button("&Next", ButtonVariant.Primary) { showSummary() }
            button("E&xit without applying") { leave() }
        }
        lv.selectedItem?.let { showDiff(it) }
    }

    // ------------------------------------------------------------------ summary and application

    private fun showSummary() {
        val commits = prepared.flatMap { it.commits }
        val rows = prepared.flatMap { pr -> pr.files.map { Row(pr, it) } }
        val accepted = commits.count { commitDecisions[it.info.sha] is CommitDecision.Accept }
        val edited = commits.count { (commitDecisions[it.info.sha] as? CommitDecision.Accept)?.let { d -> d.message != it.info.message } == true }
        val apply = rows.filter { fileDecisions[it.key] == FileDecision.Apply }
        val deletions = apply.filter { it.item.kind == FileKind.Deleted }
        val sensitive = apply.filter { it.item.sensitive }
        stepLabel.text = "Summary"
        val text = buildString {
            if (prepared.all { it.isEmpty }) appendLine("No agent changes to bring back.")
            if (commits.isNotEmpty()) {
                appendLine("Commits: $accepted to apply ($edited with an edited message), " +
                    "${commits.count { commitDecisions[it.info.sha] == CommitDecision.Reject }} rejected, " +
                    "${commits.count { commitDecisions[it.info.sha] == null || commitDecisions[it.info.sha] == CommitDecision.Defer }} deferred.")
                appendLine("Author: you" + (mia.modelCoAuthor(p)?.let { ", with Co-Authored-By: ${it.ident}" } ?: ""))
                if (mia.modelRequired(p) && mia.modelCoAuthor(p) == null) appendLine("Model: not declared yet, you will be asked before applying.")
            }
            if (rows.isNotEmpty()) {
                appendLine("Files: ${apply.size} to apply (${deletions.size} deletions), " +
                    "${rows.count { fileDecisions[it.key] == FileDecision.Reject }} discarded, " +
                    "${rows.count { fileDecisions[it.key] == FileDecision.KeepBoth }} saved as .agent, " +
                    "${rows.count { fileDecisions[it.key] == null || fileDecisions[it.key] == FileDecision.Defer }} deferred.")
            }
            if (sensitive.isNotEmpty()) {
                appendLine()
                appendLine("Executable files that will land on the host:")
                sensitive.forEach { appendLine("  ⚙ ${it.folder.folder.folder.name}/${it.item.path}") }
            }
        }
        val b = resetBody()
        b.label(text) { wrap = true }
        val domainsLabel = b.label("", LabelStyle.Muted) { wrap = true }
        newDomains { domainsLabel.text = it }
        b.row(spacing = 2) {
            if (!prepared.all { it.isEmpty }) {
                button("&Apply to host", ButtonVariant.Primary) {
                    if (deletions.isNotEmpty()) {
                        ui.confirm("Deletions", "${deletions.size} files will be deleted in your folders:\n" + deletions.take(20).joinToString("\n") { "  ${it.folder.folder.folder.name}/${it.item.path}" } +
                            (if (deletions.size > 20) "\n  …" else "") + "\n\nConfirm?", yes = "Delete and apply") { if (it) applyAll() }
                    } else applyAll()
                }
                button("&Back") { if (rows.isNotEmpty()) showFiles() else showCommits() }
            }
            button("&Done") { finish() }
        }
    }

    private fun newDomains(onText: (String) -> Unit) {
        if (p.network.mode != NetworkMode.OpenLogged) return
        val since = SessionMarker.get(mia, p)
        ui.background({ mia.domainReport(p, since) }, onError = {}) { stats ->
            val allow = mia.allowlist(p)
            val fresh = stats.filter { !ProxyLog.covered(it.host, allow) }
            onText(
                if (fresh.isEmpty()) "Open network: no domains outside the allowlist were contacted in this session."
                else "Open network: in this session the agent contacted ${fresh.size} domains outside the allowlist: " +
                    fresh.take(12).joinToString { "${it.host} (${it.requests})" } + (if (fresh.size > 12) ", …" else "") +
                    ". You can promote them from the domain report.",
            )
        }
    }

    private fun applyAll() {
        // the imported commits credit the model that wrote them: it must be declared first
        val anyCommit = commitDecisions.values.any { it is CommitDecision.Accept }
        if (anyCommit && mia.modelRequired(p) && mia.modelCoAuthor(p) == null) {
            val what = if (p.isolation == Isolation.WindowsUser) "the agent of ${p.name}" else p.harness?.name ?: p.name
            return chooseModel(what, mia.modelFamiliesOf(p), null) { m ->
                ui.background({ mia.declareModel(p, m) }) { q -> p = q; applyAll() }
            }
        }
        val log = resetBody().logArea("Applying")
        stepLabel.text = "Applying to the host…"
        val fileDec = prepared.associate { pr ->
            pr.folder.folder.name to pr.files.associate { it.path to (fileDecisions[pr.folder.folder.name to it.path] ?: FileDecision.Defer) }
        }
        ui.background({ pr -> mia.applySyncOut(p, prepared, commitDecisions, fileDec, pr) }, onProgress = { log.appendLine(it) }, onError = { e ->
            stepLabel.text = "Application aborted"; stepLabel.variant = LabelStyle.Error
            body.row { button("&Back") { ui.backTo { it is ProjectScreen || it is HomeScreen } } }
            ui.error(e)
        }) { results ->
            val applied = results.sumOf { r -> r.commitOutcomes.values.count { it == CommitOutcome.Applied } }
            val present = results.sumOf { r -> r.commitOutcomes.values.count { it == CommitOutcome.AlreadyPresent } }
            val failed = results.sumOf { r -> r.commitOutcomes.values.count { it == CommitOutcome.Failed } }
            log.appendLine("")
            log.appendLine("Commits applied: $applied" + (if (present > 0) ", already present: $present" else "") + (if (failed > 0) ", NOT applied: $failed (still pending)" else ""))
            log.appendLine("Files applied: ${results.sumOf { it.filesApplied }}, discarded: ${results.sumOf { it.filesRejected }}, deferred: ${results.sumOf { it.filesDeferred }}")
            results.flatMap { it.keptBoth }.forEach { log.appendLine("Saved as a copy: $it") }
            results.flatMap { it.commitNotes }.forEach { log.appendWrapped("Note: $it") }
            results.flatMap { it.commitErrors }.forEach { log.appendWrapped("WARNING: $it") }
            stepLabel.text = if (failed > 0) "Done, with commits not applied: review them at the next review" else "Done. Review and commit the changes in your repository."
            stepLabel.variant = if (failed > 0) LabelStyle.Warning else LabelStyle.Success
            body.row(spacing = 2) { button("&Done", ButtonVariant.Primary) { finish() } }
            app.requestLayout()
        }
    }

    private fun leave() {
        ui.confirm("Exit without applying", "No changes reach the host: everything stays pending in the agent. Exit?", yes = "Exit") { if (it) finish() }
    }

    private fun finish() {
        // the check and the stop run in the background: if meanwhile the user left the review (Esc, Back), stay where
        // they are. Navigating then used to replace the project list with the project, leaving nothing to go back to.
        val goBack = {
            if (ui.isOpen(this)) {
                if (ui.app.isBackendReady) ui.backTo { s -> s is ProjectScreen || s is HomeScreen }
                if (!ui.hasProjectScreen()) ui.push(ProjectScreen(ui, p.name))
            }
        }
        ui.message("Checking the containers…")
        ui.background({ mia.isRunning(p) }, onError = { goBack() }) { running ->
            if (!running || midSession) goBack()
            else ui.confirm("Containers", "Stop the session containers? The working copies stay in the volumes.", yes = "Stop", no = "Leave running") { stop ->
                if (stop) ui.background({ pr -> mia.down(p, pr) }) { goBack() } else goBack()
            }
        }
    }
}
