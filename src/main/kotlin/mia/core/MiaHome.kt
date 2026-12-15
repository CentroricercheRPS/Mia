package mia.core

import java.io.File

/** Layout of ~/.mia (overridable with MIA_HOME or -Dmia.home, useful in tests). */
class MiaHome(val root: File) {
    val configFile: File get() = File(root, "config.yaml")
    val projectsDir: File get() = File(root, "projects")
    val harnessesDir: File get() = File(root, "harnesses")
    val imagesDir: File get() = File(root, "images")
    /** Models proposed for each family (Harnesses → Model), edited by hand. */
    val modelsFile: File get() = File(root, "models.txt")

    fun projectDir(name: String): File = File(projectsDir, name)

    companion object {
        fun default(): MiaHome {
            val path = System.getProperty("mia.home") ?: System.getenv("MIA_HOME") ?: File(System.getProperty("user.home"), ".mia").path
            return MiaHome(File(path))
        }
    }
}

object Os {
    val isWindows: Boolean = System.getProperty("os.name").lowercase().contains("win")

    /** UID and GID of the host user (Linux/macOS only; Docker Desktop on Windows doesn't need them). */
    val hostUidGid: Pair<Int, Int>? by lazy {
        if (isWindows) return@lazy null
        runCatching {
            val u = Proc.run(listOf("id", "-u")).out.trim().toInt()
            val g = Proc.run(listOf("id", "-g")).out.trim().toInt()
            u to g
        }.getOrNull()
    }

    /** Kernel release: in WSL it names Microsoft (e.g. 5.15.153.1-microsoft-standard-WSL2). */
    private val osRelease: String by lazy {
        if (isWindows) "" else runCatching { File("/proc/sys/kernel/osrelease").readText().trim() }.getOrDefault("")
    }

    /** Running inside WSL (Windows Subsystem for Linux), the "text" mode of Mia on Windows. */
    val isWsl: Boolean by lazy { !isWindows && (System.getenv("WSL_DISTRO_NAME") != null || osRelease.contains("microsoft", ignoreCase = true)) }

    /** WSL 1 has no Linux kernel of its own and cannot run Docker Engine. */
    val isWsl1: Boolean by lazy { isWsl && !osRelease.contains("WSL2", ignoreCase = true) && osRelease.contains("Microsoft") }

    val wslDistro: String? get() = System.getenv("WSL_DISTRO_NAME")

    /** A Windows drive as WSL mounts it (/mnt/c/...): reached through the 9P bridge, slow for many files. */
    fun onWindowsDrive(path: String): Boolean = Regex("^/mnt/[a-zA-Z](/|$)").containsMatchIn(path)

    /** Host path in the format accepted by `docker -v` (on Windows C:\x\y works as is). */
    fun dockerPath(f: File): String = f.absoluteFile.normalize().path
}

/** Valid names for projects, folders and harnesses: they become volume and compose project names. */
object Names {
    private val re = Regex("^[a-z0-9][a-z0-9-]{0,39}$")

    fun valid(s: String): Boolean = re.matches(s)

    fun require(s: String, what: String): String {
        if (!valid(s)) throw MiaException("$what '$s' is not valid: use lowercase letters, digits and hyphens (max 40, starting with a letter or digit).")
        return s
    }

    fun slug(s: String): String =
        s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifEmpty { "folder" }
}
