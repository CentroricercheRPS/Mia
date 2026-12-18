package mia.tui

import dev.billionaire.App
import dev.billionaire.button
import dev.billionaire.core.Align
import dev.billionaire.core.Insets
import dev.billionaire.core.Theme
import dev.billionaire.dialog
import dev.billionaire.label
import dev.billionaire.listView
import dev.billionaire.render.ButtonVariant
import dev.billionaire.row
import dev.billionaire.statusBar
import dev.billionaire.textArea
import dev.billionaire.textField
import dev.billionaire.widgets.Column
import dev.billionaire.widgets.Dim
import dev.billionaire.widgets.LabelStyle
import dev.billionaire.widgets.StatusBar
import dev.billionaire.widgets.TextArea
import dev.billionaire.widgets.Widget
import mia.Mia
import mia.core.MiaException
import mia.project.Project
import mia.sync.Progress

/** What to do when the TUI closes: Mia hands the terminal to an interactive process, then reopens the TUI. */
sealed interface Exit {
    data object Quit : Exit

    /** Interactive harness (or shell); when it ends, the TUI reopens on [after]. */
    data class Interactive(val project: Project, val command: List<String>, val after: Route) : Exit
}

/** Screen to (re)open the TUI on. */
sealed interface Route {
    data object Home : Route
    data class ProjectDetail(val name: String) : Route
    data class Review(val name: String) : Route
}

/** A screen: builds its own widget tree. */
abstract class Screen(val ui: Ui) {
    abstract val title: String
    abstract fun build(): Widget
    open fun onShow() {}
    /** The project this screen belongs to: shown in the terminal title, so several Mia windows can be told apart. */
    open val projectName: String? get() = (this as? SessionOwner)?.project
    val app: App get() = ui.app
    val mia: Mia get() = ui.mia
}

class Ui(val app: App, val mia: Mia) {
    var exit: Exit = Exit.Quit
    private val root = Column()
    private val content = Column().apply { height = Dim.Fill() }
    lateinit var status: StatusBar
        private set
    private val stack = ArrayList<Screen>()

    /** Locks kept while the TUI reopens on a session screen after the harness (the stack is rebuilt then). */
    var carriedLocks: Set<String> = emptySet()

    fun rootWidget(first: Screen): Widget {
        root.add(content)
        status = root.statusBar {
            item("Ctrl+Q", "Quit") { quit() }
            item("Esc", "Back") { back() }
        }
        app.shortcut("Ctrl+Q", "Quit") { quit() }
        push(first)
        return root
    }

    fun quit(exit: Exit = Exit.Quit) {
        this.exit = exit
        app.quit()
    }

    fun push(s: Screen) {
        stack += s
        show(s)
    }

    /** Replaces the current screen (Back will not return to it). */
    fun replace(s: Screen) {
        if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
        push(s)
    }

    fun back() {
        if (app.dialogOpen) return
        if (stack.size <= 1) {
            // the project list is always the way out: never leave a screen with nowhere to go back to
            if (stack.singleOrNull() !is HomeScreen) replace(HomeScreen(this))
            return
        }
        stack.removeAt(stack.size - 1)
        show(stack.last())
    }

    fun hasProjectScreen(): Boolean = stack.any { it is ProjectScreen }

    /** Whether [s] is still open: a background task that ends after the user left it must not navigate. */
    fun isOpen(s: Screen): Boolean = stack.any { it === s }

    fun backTo(predicate: (Screen) -> Boolean) {
        while (stack.size > 1 && !predicate(stack.last())) stack.removeAt(stack.size - 1)
        show(stack.last())
    }

    private fun show(s: Screen) {
        // the project locks follow the stack: released once no session screen of that project is left
        val owners = stack.filterIsInstance<SessionOwner>().map { it.project }.toSet()
        carriedLocks = carriedLocks - owners
        mia.locks.releaseAllExcept(owners + carriedLocks)
        mia.reviewLocks.releaseAllExcept(stack.filterIsInstance<ReviewScreen>().map { it.project }.toSet())
        content.clear()
        val w = s.build()
        w.height = Dim.Fill()
        w.bind("Escape") { back() }
        content.add(w)
        app.title = terminalTitle()
        status.message = s.title
        status.messageStyle = LabelStyle.Muted
        app.requestLayout()
        app.post { app.focusNext(); s.onShow() }
    }

    /** "<project> · Mia" inside a project (the name first: tabs cut the end), else "Mia". */
    fun terminalTitle(): String = stack.asReversed().firstNotNullOfOrNull { it.projectName }?.let { "$it · Mia" } ?: "Mia"

    fun message(text: String, style: LabelStyle = LabelStyle.Muted) {
        status.message = text
        status.messageStyle = style
    }

    /** Background work: [onProgress] receives the messages on the UI thread. */
    fun <T> background(
        task: (Progress) -> T,
        onProgress: (String) -> Unit = { message(it) },
        onError: (Throwable) -> Unit = { error(it) },
        onDone: (T) -> Unit,
    ) {
        val t = Thread({
            try {
                val r = task(Progress { m -> app.post { onProgress(m) } })
                app.post { onDone(r) }
            } catch (e: Throwable) {
                app.post { onError(e) }
            }
        }, "mia-worker")
        t.isDaemon = true
        t.start()
    }

    fun error(e: Throwable) {
        val msg = when (e) {
            is MiaException -> e.message ?: "Error"
            else -> "${e.javaClass.simpleName}: ${e.message}"
        }
        message(msg.lineSequence().first(), LabelStyle.Error)
        alert("Error", msg)
    }

    fun alert(title: String, message: String, onClose: () -> Unit = {}) {
        val d = dialog(title) {
            width = Dim.Fixed(dialogWidth())
            label(message.take(4000)) { wrap = true }
            row { mainAlign = Align.End; button("OK", ButtonVariant.Primary) { this@dialog.close() } }
        }
        d.onClose = onClose
        app.showDialog(d)
    }

    fun confirm(title: String, message: String, yes: String = "Yes", no: String = "No", onResult: (Boolean) -> Unit) {
        var result = false
        val d = dialog(title) {
            width = Dim.Fixed(dialogWidth())
            label(message) { wrap = true }
            row(spacing = 2) {
                mainAlign = Align.End
                button(no) { this@dialog.close() }
                button(yes, ButtonVariant.Primary) { result = true; this@dialog.close() }
            }
        }
        d.onClose = { onResult(result) }
        app.showDialog(d)
    }

    fun prompt(title: String, label: String, initial: String = "", placeholder: String = "", password: Boolean = false, onOk: (String) -> Unit) {
        var ok = false
        lateinit var field: dev.billionaire.widgets.TextField
        val d = dialog(title) {
            width = Dim.Fixed(dialogWidth())
            label(label) { wrap = true }
            field = textField(initial, placeholder) { this.password = password; onSubmit = { ok = true; this@dialog.close() } }
            row(spacing = 2) {
                mainAlign = Align.End
                button("Cancel") { this@dialog.close() }
                button("OK", ButtonVariant.Primary) { ok = true; this@dialog.close() }
            }
        }
        d.onClose = { if (ok) onOk(if (password) field.text else field.text.trim()) }
        app.showDialog(d)
        app.focus(field)
    }

    fun <T> choose(title: String, items: List<T>, render: (T) -> String, onCancel: () -> Unit = {}, onPick: (T) -> Unit) {
        var picked: T? = null
        val d = dialog(title) {
            width = Dim.Fixed(dialogWidth())
            val lv = listView(items, render) {
                height = Dim.Fixed((items.size + 2).coerceIn(3, 16))
                onActivate = { _, it -> picked = it; this@dialog.close() }
            }
            row(spacing = 2) {
                mainAlign = Align.End
                button("Cancel") { this@dialog.close() }
                button("Choose", ButtonVariant.Primary) { picked = lv.selectedItem; this@dialog.close() }
            }
        }
        d.onClose = { val p = picked; if (p != null) onPick(p) else onCancel() }
        app.showDialog(d)
    }

    /** Window with long scrollable text (logs, diffs). */
    fun showText(title: String, text: String) {
        val d = dialog(title) {
            width = Dim.Fixed((if (app.isBackendReady) app.backend.cols - 6 else 100).coerceAtLeast(40))
            height = Dim.Fixed((if (app.isBackendReady) app.backend.rows - 4 else 30).coerceAtLeast(10))
            textArea(text) { editable = false; height = Dim.Fill(); width = Dim.Fill() }
            row { mainAlign = Align.End; button("Close", ButtonVariant.Primary) { this@dialog.close() } }
        }
        app.showDialog(d)
    }

    private fun dialogWidth(): Int {
        val cols = if (app.isBackendReady) app.backend.cols else 80
        return (cols - 8).coerceIn(30, 80)
    }

    companion object {
        fun theme(name: String): Theme = if (name == "light") Theme.light() else Theme.dark()
    }
}

/** Log area that follows the tail (build, install and sync output). */
/** Appends [text] broken at spaces to fit the area (the text area does not wrap), continuation lines indented. */
fun TextArea.appendWrapped(text: String) {
    val width = (bounds.width - 4).takeIf { it >= 40 } ?: 100
    wrapText(text, width).forEach { appendLine(it) }
}

internal fun wrapText(text: String, width: Int): List<String> {
    val out = ArrayList<String>()
    var line = StringBuilder()
    for (word in text.split(' ')) {
        val indent = if (out.isEmpty()) "" else "  "
        if (line.isNotEmpty() && indent.length + line.length + 1 + word.length > width) {
            out += indent + line
            line = StringBuilder()
        }
        if (line.isNotEmpty()) line.append(' ')
        line.append(word)
    }
    if (line.isNotEmpty() || out.isEmpty()) out += (if (out.isEmpty()) "" else "  ") + line
    return out
}

fun Column.logArea(title: String? = null): TextArea = textArea("") {
    editable = false
    followTail = true
    maxLines = 5000
    this.title = title
    height = Dim.Fill()
    width = Dim.Fill()
}

fun Column.header(text: String, sub: String? = null) {
    label(text, LabelStyle.Title)
    if (sub != null) label(sub, LabelStyle.Muted) { wrap = true }
}

val PAD = Insets(0, 1, 0, 1)

/** A screen that runs a session step on a project: while one is on the stack, this Mia holds the project's lock. */
interface SessionOwner {
    val project: String
}

/** Shown instead of a session screen when another Mia instance holds the project's lock. */
fun Screen.lockedView(name: String): Widget = dev.billionaire.column(spacing = 1, padding = PAD) {
    header(
        "Session in use: $name",
        "Another Mia instance is running a session on $name (start, harness or review). " +
            "From here you can open a Shell in the running agent, or come back when that session is finished." + holderHint(name),
    )
    row { button("&Back", ButtonVariant.Primary) { ui.back() } }
}

/** Alert when another Mia instance holds the project's lock; true if the action must not go on. */
fun Screen.blockedByOtherSession(name: String, action: String): Boolean {
    if (!mia.locks.heldElsewhere(name)) return false
    ui.alert(action, "Another Mia instance is running a session on $name. $action is not available until it ends; a Shell is." + holderHint(name))
    return true
}

/**
 * Which process holds the lock. The OS frees it when that process ends, so a lock that stays means a Mia still
 * running somewhere: in another terminal, suspended (Ctrl+Z), or stuck.
 */
internal fun Screen.holderHint(name: String, locks: mia.project.ProjectLocks = mia.locks): String {
    val (pid, since) = locks.holder(name) ?: return ""
    val cmd = ProcessHandle.of(pid).flatMap { it.info().command() }.orElse(null)
    return "\n\nIt is held by process $pid${cmd?.let { " ($it)" } ?: ""}, since $since. If that Mia is not in use " +
        "(another terminal, suspended with Ctrl+Z, or stuck), end it with: kill $pid. The session's containers keep running; " +
        "Review then works as usual."
}

/**
 * Picks a model of [families] from the list built into Mia. There is no "none": the commits Mia imports always credit
 * the model that wrote them.
 */
fun Screen.chooseModel(what: String, families: List<String>, current: mia.harness.ModelRef?, onCancel: () -> Unit = {}, onPick: (mia.harness.ModelRef) -> Unit) {
    val models = mia.models.modelsOf(families)
    if (models.isEmpty()) {
        return ui.alert("Model", "Mia knows no model of the families of $what (${families.joinToString().ifEmpty { "none declared" }}).", onCancel)
    }
    val items = models + listOfNotNull(current?.takeIf { c -> models.none { it.ident == c.ident } })
    ui.choose("Model used by $what" + (current?.let { " (now ${it.name})" } ?: ""), items, { it.ident }, onCancel, onPick)
}
