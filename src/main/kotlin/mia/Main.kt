package mia

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import mia.core.MiaException
import mia.project.Project
import mia.sync.Progress
import mia.tui.Route
import mia.tui.TuiApp
import kotlin.system.exitProcess

/** `mia` with no arguments opens the TUI; the subcommands are shortcuts for scripts and the terminal. */
class MiaCommand : CliktCommand(name = "mia") {
    override val invokeWithoutSubcommand = true
    override fun help(context: Context) = "Mia: project manager for agents in isolated environments."

    override fun run() {
        if (currentContext.invokedSubcommand == null) TuiApp.run(Mia())
    }
}

class StartCommand : CliktCommand(name = "start") {
    private val project by argument(help = "project name")
    override fun help(context: Context) = "Opens the TUI on the project, ready to start a session."
    override fun run() {
        val mia = Mia()
        mia.store.load(project)
        TuiApp.run(mia, Route.ProjectDetail(project))
    }
}

class FinishCommand : CliktCommand(name = "finish") {
    private val project by argument(help = "project name")
    override fun help(context: Context) = "Opens the TUI on the end-of-session review."
    override fun run() {
        val mia = Mia()
        mia.store.load(project)
        TuiApp.run(mia, Route.Review(project))
    }
}

class ShellCommand : CliktCommand(name = "shell") {
    private val project by argument(help = "project name")
    override fun help(context: Context) = "Opens bash in the agent container (which must be running)."
    override fun run() {
        val mia = Mia()
        val p = mia.store.load(project)
        if (!mia.isRunning(p)) throw MiaException("The containers of $project are not running: start a session from the TUI.")
        exitProcess(mia.runInteractive(p, listOf("bash")))
    }
}

class RegenCommand : CliktCommand(name = "regen") {
    private val project by argument(help = "project name")
    override fun help(context: Context) = "Regenerates the Docker configuration from project.yaml."
    override fun run() {
        val mia = Mia()
        val changed = mia.regen(mia.store.load(project))
        echo(if (changed.isEmpty()) "No changes." else "Updated:\n" + changed.joinToString("\n") { "  $it" })
    }
}

class StatusCommand : CliktCommand(name = "status") {
    private val project by argument(help = "project name")
    override fun help(context: Context) = "Project status and changes not yet brought back to the host."
    override fun run() {
        val mia = Mia()
        val p: Project = mia.store.load(project)
        echo("Project    ${p.name}")
        echo("Containers ${if (mia.isRunning(p)) "running" else "stopped"}")
        echo("Network    ${p.network.mode.label}")
        echo("Harness    ${p.harness?.let { "${it.name} (last used), active version ${mia.activeVersion(it.name) ?: "none"}" } ?: "chosen at start"}")
        val prepared = mia.prepareSyncOut(p, Progress { })
        for (pr in prepared) {
            echo("")
            echo("Folder ${pr.folder.folder.name} (${pr.folder.folder.host})")
            echo("  agent commits to review: ${pr.commits.size}")
            pr.commits.forEach { echo("    ${it.info.short} [${it.branch}] ${it.info.subject}") }
            echo("  files changed by the agent: ${pr.files.size}")
            pr.files.take(50).forEach { echo("    ${if (it.conflict) "!" else " "}${if (it.sensitive) "*" else " "} ${it.kind.name.lowercase()} ${it.path}") }
            val hostOnly = pr.states.count { it.hostChanged && !it.agentChanged }
            if (hostOnly > 0) echo("  files changed on the host since the last sync: $hostOnly (copied at the next start)")
        }
    }
}

class DoctorCommand : CliktCommand(name = "doctor") {
    override fun help(context: Context) = "Host checks (Docker, agent user, git, VS Code)."
    override fun run() {
        Mia().doctor().forEach { echo((if (it.ok == true) "OK   " else if (it.ok == false) "FAIL " else "WARN ") + it.message) }
    }
}

class ListCommand : CliktCommand(name = "list") {
    override fun help(context: Context) = "Lists the projects."
    override fun run() {
        Mia().store.list().forEach { echo("${it.name}\t${it.network.mode.label}\t${it.harness?.name ?: "-"}\t${it.folders.size} folders") }
    }
}

fun main(args: Array<String>) {
    try {
        MiaCommand()
            .subcommands(StartCommand(), FinishCommand(), ShellCommand(), StatusCommand(), RegenCommand(), ListCommand(), DoctorCommand())
            .main(args)
    } catch (e: MiaException) {
        System.err.println("mia: ${e.message}")
        exitProcess(1)
    }
}
