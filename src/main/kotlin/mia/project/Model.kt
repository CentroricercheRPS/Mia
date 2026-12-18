package mia.project

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class NetworkMode {
    /** Only CONNECT on port 443 to allowed domains. */
    @SerialName("allowlist") Allowlist,

    /** All HTTP/HTTPS traffic allowed, every domain recorded in the proxy log. */
    @SerialName("open-logged") OpenLogged;

    val label: String get() = when (this) {
        Allowlist -> "allowlist"
        OpenLogged -> "open with logging"
    }
}

@Serializable
enum class GitMode {
    /** .git goes into the agent; commits come back only through review. */
    @SerialName("in") In,

    /** The agent works without Git history. */
    @SerialName("exclude") Exclude,
}

@Serializable
data class FolderBinding(
    val name: String,
    val host: String,
    val agent: String,
    val git: GitMode = GitMode.In,
    val exclude: List<String> = DEFAULT_EXCLUDES,
    val respectGitignore: Boolean = true,
) {
    companion object {
        val DEFAULT_EXCLUDES = listOf(
            ".env", ".env.*", "*.pem", "*.key", "*.jks", "*.p12", "*.pfx", "*.keystore",
            "id_rsa*", "id_ed25519*", ".npmrc", ".pypirc", ".netrc", ".git-credentials",
        )
    }
}

@Serializable
data class NetworkConfig(
    val mode: NetworkMode = NetworkMode.Allowlist,
    /** Domains added by the user (Squid dstdomain format: ".example.com" includes subdomains). */
    val extraDomains: List<String> = emptyList(),
)

/**
 * A harness. In project.yaml it is the last harness used (proposed at the next start); its version is global
 * ([GlobalConfig.harnessVersions]). [version] is only filled in when resolved for a session, or in project files
 * of earlier Mia versions (moved to the global configuration on first run).
 */
@Serializable
data class HarnessRef(val name: String, val version: String? = null)

@Serializable
data class Resources(val cpus: Int = 4, val memoryGb: Int = 8, val pids: Int = 4096)

@Serializable
data class Mirror(
    /** URL of the company repository (Nexus/Artifactory), e.g.https://nexus.example.internal/repository/maven-public/ */
    val url: String? = null,
)

/**
 * GitHub Packages (Maven) reached through the project's gateway: the token stays in the gateway, never in the agent.
 * [repos] are "OWNER/REPO"; [maven] maps Maven repository ids (as in the pom) to one of them.
 */
@Serializable
data class GitHubPackages(
    val repos: List<String> = emptyList(),
    val maven: Map<String, String> = emptyMap(),
    /** Properties of ~/.gradle/gradle.properties holding the user and the token (only these two are read). */
    val userProperty: String = "gh_user",
    val tokenProperty: String = "gh_token",
) {
    val enabled: Boolean get() = repos.isNotEmpty()

    /** Maven ids to route to the gateway: the configured ones, or "github" for a single repository. */
    val mavenMirrors: Map<String, String>
        get() = maven.ifEmpty { repos.singleOrNull()?.let { mapOf("github" to it) }.orEmpty() }

    companion object {
        private val repoRe = Regex("""^[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})/[A-Za-z0-9._-]{1,100}$""")
        private val idRe = Regex("""^[A-Za-z0-9._-]{1,64}$""")
        private val propRe = Regex("""^[A-Za-z0-9._-]{1,64}$""")

        fun validRepo(r: String): Boolean = repoRe.matches(r) && !r.substringAfter('/').let { it == "." || it == ".." }

        fun problems(g: GitHubPackages): List<String> = buildList {
            g.repos.filterNot(::validRepo).forEach { add("'$it' is not OWNER/REPO") }
            g.maven.forEach { (id, r) ->
                if (!idRe.matches(id)) add("'$id' is not a valid Maven repository id")
                if (g.repos.none { it.equals(r, ignoreCase = true) }) add("Maven id '$id' points to $r, which is not in the list")
            }
            if (!propRe.matches(g.userProperty) || !propRe.matches(g.tokenProperty)) add("Invalid property names")
        }
    }
}

@Serializable
data class StackSelection(val name: String, val version: String? = null)

@Serializable
enum class Isolation {
    /** The agent works in a Docker container (Linux, or WSL 2 on Windows). */
    @SerialName("container") Container,

    /** Windows only: the agent works as a separate, non-admin Windows user in its own session. */
    @SerialName("windows-user") WindowsUser;

    val label: String get() = when (this) {
        Container -> "container (Docker)"
        WindowsUser -> "separate Windows user"
    }
}

/** Windows "desktop" mode: the agent's Windows user and the folder holding the agent's copies. */
@Serializable
data class DesktopConfig(
    val user: String = "mia-agent",
    val root: String = "C:\\mia-agent",
)

@Serializable
data class Project(
    val name: String,
    val folders: List<FolderBinding> = emptyList(),
    val stacks: List<StackSelection> = emptyList(),
    /** Last harness used: proposed when a session starts, another one can be chosen each time. */
    val harness: HarnessRef? = null,
    /** Desktop mode: the model the agent uses (there is no harness to declare it for), credited on imported commits. */
    val model: mia.harness.ModelRef? = null,
    val network: NetworkConfig = NetworkConfig(),
    val resources: Resources = Resources(),
    val mirror: Mirror = Mirror(),
    val githubPackages: GitHubPackages = GitHubPackages(),
    val agentUid: Int = 10001,
    val agentGid: Int = 10001,
    val gitAuthorName: String = "Mia (agent)",
    val gitAuthorEmail: String = "agent@mia.invalid",
    /** How the agent is isolated from the user. */
    val isolation: Isolation = Isolation.Container,
) {
    fun folder(name: String): FolderBinding? = folders.firstOrNull { it.name == name }
}

@Serializable
data class GlobalConfig(
    /** Shared Docker volume holding the installed harnesses. */
    val harnessVolume: String = "mia-harness",
    /** Warn when the latest version of a harness was published less than N days ago. */
    val harnessMinAgeDays: Int = 14,
    /** Company mirror (npm/PyPI registry URL) used only to install harnesses; null for the public registries. */
    val harnessMirror: String? = null,
    /** Active version of each harness (name to version), used by every project. */
    val harnessVersions: Map<String, String> = emptyMap(),
    /** Model each harness is declared to use (Harnesses screen): added as Co-Authored-By to imported commits. */
    val harnessModels: Map<String, mia.harness.ModelRef> = emptyMap(),
    /** Windows desktop mode (projects with [Isolation.WindowsUser]). */
    val desktop: DesktopConfig = DesktopConfig(),
    val theme: String = "dark",
)

val MiaYaml = Yaml(configuration = YamlConfiguration(encodeDefaults = true, strictMode = false))
