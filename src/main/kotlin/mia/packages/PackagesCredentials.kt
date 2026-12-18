package mia.packages

import mia.core.MiaException
import mia.core.Os
import mia.core.Proc
import mia.project.GitHubPackages
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Properties

/**
 * The GitHub Packages credentials for the project's gateway. They come from the user's own gradle.properties (the
 * one the host build uses), of which only the two named properties are read: anything else in that file stays on
 * the host. While a session runs they sit in a file only the user can read, mounted as a compose secret in the
 * gateway alone; the agent never gets them. Values never appear in messages or logs.
 */
class PackagesCredentials(
    private val env: Map<String, String> = System.getenv(),
    private val userHome: String = System.getProperty("user.home"),
) {
    data class Credentials(val user: String, val token: String) {
        override fun toString() = "Credentials(user=$user, token=***)"
    }

    /** Where the values are read from: shown to the user, never the values. */
    val gradleProperties: File
        get() = File(env["GRADLE_USER_HOME"]?.takeIf { it.isNotBlank() } ?: File(userHome, ".gradle").path, "gradle.properties")

    /** The credentials, or null with the reason (which file, which names: never a value). */
    fun read(g: GitHubPackages): Pair<Credentials?, String> {
        val f = gradleProperties
        val props = Properties()
        if (f.isFile) runCatching { f.reader(Charsets.UTF_8).use { props.load(it) } }
        val fromFile = props.getProperty(g.userProperty)?.trim() to props.getProperty(g.tokenProperty)?.trim()
        val (user, token, where) = when {
            !fromFile.first.isNullOrEmpty() && !fromFile.second.isNullOrEmpty() -> Triple(fromFile.first!!, fromFile.second!!, "$f")
            !env["GITHUB_ACTOR"].isNullOrBlank() && !env["GITHUB_TOKEN"].isNullOrBlank() ->
                Triple(env.getValue("GITHUB_ACTOR").trim(), env.getValue("GITHUB_TOKEN").trim(), "GITHUB_ACTOR / GITHUB_TOKEN")
            else -> return null to "${g.userProperty} and ${g.tokenProperty} not found in $f (nor GITHUB_ACTOR / GITHUB_TOKEN in the environment)"
        }
        if (!userRe.matches(user)) return null to "The user in $where is not a GitHub user name"
        if (!tokenRe.matches(token)) return null to "The token in $where has unexpected characters"
        return Credentials(user, token) to where
    }

    /** Writes the credentials for the gateway into [file], readable only by the user (null: an empty file). */
    fun write(c: Credentials?, file: File) {
        file.parentFile.mkdirs()
        if (!Os.isWindows) runCatching {
            Files.setPosixFilePermissions(file.parentFile.toPath(), PosixFilePermissions.fromString("rwx------"))
        }
        file.delete()
        file.createNewFile()
        restrict(file)
        file.writeText(if (c == null) "" else "${c.user}\n${c.token}\n")
    }

    /** Empties the file when the session stops: compose keeps finding it, the token is gone. */
    fun clear(file: File) {
        if (file.exists()) file.writeText("")
    }

    private fun restrict(f: File) {
        if (Os.isWindows) {
            val me = System.getenv("USERNAME") ?: throw MiaException("Cannot tell the current Windows user.")
            val r = Proc.run(listOf("icacls", f.path, "/inheritance:r", "/grant:r", "$me:F", "*S-1-5-18:F"))
            if (!r.ok) throw MiaException("Cannot restrict ${f.path}: ${r.err.trim().take(200)}")
        } else {
            Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString("rw-------"))
        }
    }

    /**
     * Checks the credentials from the host with a HEAD on [repo]'s Maven endpoint: the answer says whether GitHub
     * accepts them (401/403 do not), without downloading anything.
     */
    fun test(c: Credentials, repo: String): String {
        val url = java.net.URI("https://maven.pkg.github.com/$repo/").toURL()
        val conn = url.openConnection() as java.net.HttpURLConnection
        conn.requestMethod = "HEAD"
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.instanceFollowRedirects = false
        val basic = java.util.Base64.getEncoder().encodeToString("${c.user}:${c.token}".toByteArray())
        conn.setRequestProperty("Authorization", "Basic $basic")
        return try {
            when (val code = conn.responseCode) {
                401 -> "GitHub refuses the token (401): expired, or without read:packages"
                403 -> "GitHub refuses access to $repo (403): the token's user cannot read it, or SSO is not authorized"
                else -> "GitHub accepts the token for $repo (HTTP $code)"
            }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private val userRe = Regex("""^[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})$""")
        private val tokenRe = Regex("""^[A-Za-z0-9_]{20,255}$""")
    }
}
