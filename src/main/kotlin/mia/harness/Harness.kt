package mia.harness

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import mia.core.MiaException
import mia.core.MiaHome
import mia.core.Names
import mia.project.MiaYaml
import java.io.File

@Serializable
enum class InstallMethod {
    @SerialName("npm") Npm,
    @SerialName("pip") Pip,
    @SerialName("binary") Binary,
    @SerialName("script") Script,
}

@Serializable
data class InstallSpec(
    val method: InstallMethod,
    /** npm/pip: package name. */
    val `package`: String? = null,
    /** binary: URL with the {version} placeholder. */
    val url: String? = null,
    /** binary: sha256 checksum per version. */
    val sha256: Map<String, String> = emptyMap(),
    /** binary: alternatively, URL of the .sha256 file with the {version} placeholder. */
    val sha256Url: String? = null,
    /** binary: if the URL is a tar.gz archive, path of the binary inside it. */
    val archivePath: String? = null,
    /** script: sh commands run ONLY in the installer container, with PREFIX and VERSION set. */
    val script: String? = null,
    /** script/binary: URL that returns the latest version as text (optional). */
    val latestUrl: String? = null,
)

@Serializable
data class PolicyFile(
    /** Absolute path in the agent image (root-owned, read-only). */
    val target: String,
    /** Mustache template (in resources harnesses/policy/ or next to the user descriptor). */
    val template: String,
)

/** A model a harness can use, as it appears in the Co-Authored-By line of imported commits. */
@Serializable
data class ModelRef(val name: String, val email: String) {
    val ident: String get() = "$name <$email>"

    companion object {
        private val nameRe = Regex("""^[A-Za-z0-9][A-Za-z0-9 ._()+/-]{0,63}$""")
        private val emailRe = Regex("""^[A-Za-z0-9._+-]+@([A-Za-z0-9-]+\.)+[A-Za-z]{2,63}$""")

        fun valid(name: String, email: String): Boolean = nameRe.matches(name) && emailRe.matches(email)

        /** "Name <email>" as typed by the user; null if not in that form. */
        fun parse(text: String): ModelRef? {
            val m = Regex("""^(.+?)\s*<([^<>]+)>$""").matchEntire(text.trim()) ?: return null
            val (n, e) = m.destructured
            return ModelRef(n.trim(), e.trim()).takeIf { valid(it.name, it.email) }
        }
    }
}

@Serializable
data class HarnessDescriptor(
    val name: String,
    val title: String = name,
    val install: InstallSpec,
    /** Executables exposed on PATH. */
    val bin: List<String>,
    /** Domains needed ONLY during installation (installer proxy). */
    val installDomains: List<String> = emptyList(),
    /** Domains the harness needs while working (agent allowlist). */
    val runtimeDomains: List<String> = emptyList(),
    /** State directory (login, sessions): becomes the volume mia-hstate-<name>. */
    val stateDir: String? = null,
    /**
     * Conversations and other per-project data inside [stateDir] (relative paths; a trailing "/" marks a directory).
     * Each becomes a link into the project's volume mia-<p>-sessions, so projects do not see each other's
     * conversations while the login stays shared.
     */
    val sessions: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val policy: List<PolicyFile> = emptyList(),
    /** Runtimes required in the image: "node", or with a minimum major version, "node>=24". */
    val requires: List<String> = emptyList(),
    /** false for a harness with no terminal interface: the session offers only the shell (see notes). */
    val interactive: Boolean = true,
    /** Command that prints the installed version. */
    val verify: String? = null,
    /** Default arguments for the interactive start. */
    val args: List<String> = emptyList(),
    /**
     * Arguments added to [args] to resume the last conversation in the working folder (e.g. --continue). Set them only
     * when that conversation is the project's own: kept in [sessions], or in the working folder itself. Without them,
     * Continue still skips the sync and opens the harness as usual: the conversation is resumed from inside it.
     */
    val resumeArgs: List<String> = emptyList(),
    /**
     * Oldest version this descriptor can install, when the package changed (e.g. opencode 2 is @opencode/cli, 1.x was
     * opencode-ai): an older active version counts as not installed, and installing or using one is refused.
     */
    val minVersion: String? = null,
    /**
     * Model families the harness can use (claude, gpt, gemini…): the models of each are listed in ~/.mia/models.txt,
     * which the user keeps up to date. The model declared for the harness (Harnesses screen) is credited on the
     * commits Mia imports as "Co-Authored-By: <name> <email>".
     */
    val modelFamilies: List<String> = emptyList(),
    /** true when the harness already adds its own Co-Authored-By line to commits (Claude Code): no model to declare, Mia adds none. */
    val ownCoAuthor: Boolean = false,
    /** Notes shown in the TUI (e.g. limits of that harness's policies). */
    val notes: String? = null,
) {
    val command: String get() = bin.first()

    /** [requires] parsed: runtime name -> minimum major version (null: any). */
    val runtimes: List<Pair<String, Int?>>
        get() = requires.map { r ->
            val name = r.substringBefore(">=").trim()
            name to r.substringAfter(">=", "").trim().takeIf { it.isNotEmpty() }?.toIntOrNull()
        }
}

/** Built-in descriptors (resources) + user ones (~/.mia/harnesses, .yaml files). User descriptors take precedence. */
class HarnessRegistry(private val home: MiaHome) {
    private val builtinNames = listOf("claude-code", "codex", "opencode", "aider", "qwen-code", "crush", "freebuff", "deepseek-harness", "agy", "grok", "kimi-code")

    data class Entry(val descriptor: HarnessDescriptor, val builtin: Boolean, val dir: File?)

    fun all(): List<Entry> {
        val map = LinkedHashMap<String, Entry>()
        for (n in builtinNames) {
            val text = javaClass.getResource("/harnesses/$n.yaml")?.readText() ?: continue
            map[n] = Entry(parse(text, "built-in $n"), builtin = true, dir = null)
        }
        home.harnessesDir.listFiles { f -> f.isFile && (f.name.endsWith(".yaml") || f.name.endsWith(".yml")) }
            ?.sortedBy { it.name }
            ?.forEach { f ->
                val d = parse(f.readText(), f.path)
                map[d.name] = Entry(d, builtin = false, dir = f.parentFile)
            }
        return map.values.toList()
    }

    fun get(name: String): Entry = all().firstOrNull { it.descriptor.name == name }
        ?: throw MiaException("Unknown harness '$name'. Add a descriptor in ${home.harnessesDir}.")

    /** Text of a policy template. */
    fun policyTemplate(e: Entry, p: PolicyFile): String {
        if (e.dir != null) {
            val f = File(e.dir, p.template)
            if (f.isFile) return f.readText()
        }
        return javaClass.getResource("/harnesses/policy/${p.template}")?.readText()
            ?: throw MiaException("Policy template '${p.template}' not found for ${e.descriptor.name}.")
    }

    companion object {
        fun parse(text: String, origin: String): HarnessDescriptor {
            val d = try {
                MiaYaml.decodeFromString(HarnessDescriptor.serializer(), text)
            } catch (e: Exception) {
                throw MiaException("Invalid harness descriptor ($origin): ${e.message}", e)
            }
            validate(d, origin)
            return d
        }

        fun validate(d: HarnessDescriptor, origin: String) {
            Names.require(d.name, "Harness name ($origin)")
            if (d.bin.isEmpty()) throw MiaException("$origin: 'bin' is empty.")
            if (d.sessions.isNotEmpty() && d.stateDir == null) throw MiaException("$origin: 'sessions' needs a 'stateDir'.")
            d.sessions.forEach { s ->
                val ok = Regex("""^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*/?$""").matches(s) && s.split('/').none { it == ".." || it == "." }
                if (!ok) throw MiaException("$origin: invalid sessions path '$s' (relative to stateDir, no . or ..).")
            }
            d.bin.forEach { if (!Regex("^[A-Za-z0-9._-]+$").matches(it)) throw MiaException("$origin: invalid executable name '$it'.") }
            when (d.install.method) {
                InstallMethod.Npm, InstallMethod.Pip ->
                    if (d.install.`package`.isNullOrBlank()) throw MiaException("$origin: install.package is required.")
                InstallMethod.Binary -> {
                    if (d.install.url.isNullOrBlank()) throw MiaException("$origin: install.url is required.")
                    if (d.install.sha256.isEmpty() && d.install.sha256Url == null) {
                        throw MiaException("$origin: binaries need a checksum (install.sha256 or install.sha256Url).")
                    }
                }
                InstallMethod.Script -> if (d.install.script.isNullOrBlank()) throw MiaException("$origin: install.script is required.")
            }
            d.requires.forEach {
                if (!Regex("^[a-z0-9-]+(>=[0-9]+)?$").matches(it.replace(" ", ""))) throw MiaException("$origin: invalid runtime '$it' (e.g. node or node>=24).")
            }
            (d.installDomains + d.runtimeDomains).forEach { Domains.require(it) }
            d.policy.forEach { if (!it.target.startsWith("/") || it.target.contains("..")) throw MiaException("$origin: invalid policy target ${it.target}") }
            d.modelFamilies.forEach { if (!Names.valid(it)) throw MiaException("$origin: invalid model family '$it'.") }
            d.stateDir?.let { if (!it.startsWith("/home/mia/")) throw MiaException("$origin: stateDir must be under /home/mia/") }
        }
    }
}

object Domains {
    private val re = Regex("^\\.?([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$")

    fun valid(d: String): Boolean = re.matches(d.lowercase())

    fun require(d: String): String {
        if (!valid(d)) throw MiaException("Invalid domain: '$d' (e.g. registry.npmjs.org, or .example.com to include subdomains).")
        return d.lowercase()
    }

    /** Domains at risk of exfiltration: adding them requires explicit confirmation. */
    fun risky(d: String): String? {
        val x = d.lowercase().trimStart('.')
        return when {
            x == "github.com" || x.endsWith(".github.com") || x == "githubusercontent.com" || x.endsWith(".githubusercontent.com") ->
                "With any token or account, GitHub becomes a channel for data to leave (gists, pushes to other repositories)."
            x in setOf("gitlab.com", "bitbucket.org", "pastebin.com", "transfer.sh", "dropbox.com", "drive.google.com") ->
                "A service that accepts uploads: a possible exfiltration channel."
            else -> null
        }
    }

    /** Removes duplicates and entries already covered by a leading-dot domain (Squid rejects duplicates). */
    fun normalize(list: Collection<String>): List<String> {
        val all = list.map { it.lowercase().trim() }.filter { it.isNotEmpty() }.toSortedSet()
        val wild = all.filter { it.startsWith(".") }
        return all.filter { d ->
            wild.none { w -> w != d && (d == w.drop(1) || d.endsWith(w)) }
        }
    }
}
