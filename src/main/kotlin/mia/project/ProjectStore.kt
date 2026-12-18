package mia.project

import mia.core.MiaException
import mia.core.MiaHome
import mia.core.Names
import java.io.File

/** Projects in ~/.mia/projects/<name>/project.yaml. */
class ProjectStore(val home: MiaHome) {
    fun list(): List<Project> =
        home.projectsDir.listFiles { f -> File(f, "project.yaml").isFile }
            ?.sortedBy { it.name }
            ?.mapNotNull { runCatching { load(it.name) }.getOrNull() }
            .orEmpty()

    fun exists(name: String): Boolean = File(home.projectDir(name), "project.yaml").isFile

    fun load(name: String): Project {
        val f = File(home.projectDir(name), "project.yaml")
        if (!f.isFile) throw MiaException("Project '$name' not found.")
        return MiaYaml.decodeFromString(Project.serializer(), f.readText())
    }

    fun save(p: Project) {
        validate(p)
        val dir = home.projectDir(p.name)
        dir.mkdirs()
        val f = File(dir, "project.yaml")
        val tmp = File(dir, "project.yaml.tmp")
        tmp.writeText(HEADER + MiaYaml.encodeToString(Project.serializer(), p))
        if (!tmp.renameTo(f)) {
            f.delete()
            if (!tmp.renameTo(f)) throw MiaException("Cannot save $f")
        }
    }

    fun delete(name: String) {
        home.projectDir(name).deleteRecursively()
    }

    fun paths(name: String) = ProjectPaths(home.projectDir(name))

    fun loadGlobal(): GlobalConfig =
        if (home.configFile.isFile) MiaYaml.decodeFromString(GlobalConfig.serializer(), home.configFile.readText()) else GlobalConfig()

    fun saveGlobal(c: GlobalConfig) {
        home.root.mkdirs()
        home.configFile.writeText(MiaYaml.encodeToString(GlobalConfig.serializer(), c))
    }

    companion object {
        private const val HEADER = "# Mia project. Can be edited by hand; then regenerate from the TUI or with: mia regen <project>\n"

        fun validate(p: Project) {
            Names.require(p.name, "Project name")
            val seenNames = HashSet<String>()
            val seenAgent = HashSet<String>()
            for (f in p.folders) {
                Names.require(f.name, "Folder name")
                if (!seenNames.add(f.name)) throw MiaException("Folder '${f.name}' is listed more than once.")
                if (!f.agent.startsWith("/") || f.agent.contains("..") || f.agent == "/") {
                    throw MiaException("Invalid agent path for '${f.name}': ${f.agent} (must be absolute, without '..').")
                }
                if (RESERVED.any { f.agent == it || f.agent.startsWith("$it/") }) {
                    throw MiaException("Reserved path for '${f.name}': ${f.agent}")
                }
                if (!seenAgent.add(f.agent.trimEnd('/'))) throw MiaException("Agent path used more than once: ${f.agent}")
            }
            if (p.agentUid < 1000 || p.agentGid < 1000) throw MiaException("UID/GID of the mia user must be >= 1000.")
            if (p.resources.cpus < 1 || p.resources.memoryGb < 1) throw MiaException("Invalid resources.")
        }

        private val RESERVED = listOf("/etc", "/usr", "/bin", "/sbin", "/lib", "/opt/harness", "/proc", "/sys", "/dev", "/var", "/root")
    }
}

class ProjectPaths(val dir: File) {
    val generated = File(dir, "generated")
    val state = File(dir, "state")
    val logs = File(dir, "logs")
    val sessions = File(logs, "sessions")

    fun manifest(folder: String) = File(state, "$folder.manifest.json")
    fun gitBase(folder: String) = File(state, "$folder.git-base.json")
    fun work(folder: String) = File(state, "work-$folder").apply { mkdirs() }

    /** Files that exist only while a session runs (e.g. the GitHub Packages credentials for the gateway). */
    val run = File(dir, "run")
    val githubPackagesSecret = File(run, "github-packages")
}
