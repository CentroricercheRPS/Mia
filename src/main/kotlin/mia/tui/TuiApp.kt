package mia.tui

import dev.billionaire.App
import mia.Mia

/**
 * TUI loop: opens the full-screen app; if a screen asks for an interactive process (harness, shell), it closes
 * the TUI, hands over the terminal and, when the process ends, reopens the TUI on the given screen (e.g. the review).
 */
object TuiApp {
    fun run(mia: Mia, start: Route = Route.Home) {
        var route = start
        while (true) {
            val app = App("Mia", Ui.theme(mia.global.theme))
            val ui = Ui(app, mia)
            app.run {
                // back from the harness: the session goes on in the review, so its lock is not released meanwhile
                (route as? Route.Review)?.let { ui.carriedLocks = setOf(it.name) }
                val home = HomeScreen(ui)
                val root = ui.rootWidget(home)
                when (val r = route) {
                    Route.Home -> {}
                    is Route.ProjectDetail -> ui.push(ProjectScreen(ui, r.name))
                    is Route.Review -> { ui.push(ProjectScreen(ui, r.name)); ui.push(ReviewScreen(ui, r.name)) }
                }
                root
            }
            when (val exit = ui.exit) {
                Exit.Quit -> return
                is Exit.Interactive -> {
                    println()
                    println("── Mia · ${exit.project.name}: ${exit.command.joinToString(" ")} in the agent. Exit the harness to return to Mia. ──")
                    println()
                    val code = runCatching { mia.runInteractive(exit.project, exit.command) }.getOrElse {
                        println("Launch failed: ${it.message}"); 1
                    }
                    mia.log(exit.project, "interactive session '${exit.command.first()}' ended (exit code $code)")
                    route = exit.after
                }
            }
        }
    }
}
