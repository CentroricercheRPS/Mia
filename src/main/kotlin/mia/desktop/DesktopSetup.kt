package mia.desktop

import mia.core.MiaException
import mia.core.MiaHome
import mia.core.Proc
import mia.project.DesktopConfig
import mia.project.FolderBinding
import mia.project.Project
import java.io.File
import java.nio.file.Files
import java.util.Base64

/** The helper as the agent's Windows user, started by the launcher with the password the user saved. */
class CredentialRunner(
    private val script: File,
    private val user: String,
    private val credFile: File,
    private val launcher: File,
) : AgentRunner {
    override fun run(cmd: String, root: String, args: List<String>, input: ByteArray?): AgentResult {
        if (user.isNotEmpty() && !credFile.isFile) throw MiaException("The password of $user is not saved: set it under Agent user (Windows).")
        val helper = HelperScript.command(script, cmd, root, args)
        val line = helper.drop(1).joinToString(" ") { windowsQuote(it) }
        val encoded = Base64.getEncoder().encodeToString(line.toByteArray(Charsets.UTF_8))
        // the launcher's arguments: credential file, user, exe, encoded command line
        val ps = "& ([ScriptBlock]::Create([IO.File]::ReadAllText(${q(launcher.path)}))) ${q(credFile.path)} ${q(user)} ${q(helper.first())} ${q(encoded)}"
        val launch = listOf(HelperScript.powershell(), "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", ps)
        val r = runBinary(launch, input)
        if (r.code == 125) throw MiaException(r.err.trim().ifEmpty { "Cannot start the helper as $user" })
        return r
    }

    private fun q(s: String) = "'" + s.replace("'", "''") + "'"
}

/** Quotes one argument for a Windows command line (CommandLineToArgvW rules). */
fun windowsQuote(s: String): String {
    if (s.isNotEmpty() && s.none { it == ' ' || it == '\t' || it == '"' }) return s
    val sb = StringBuilder("\"")
    var bs = 0
    for (c in s) {
        when (c) {
            '\\' -> bs++
            '"' -> { sb.append("\\".repeat(2 * bs + 1)).append('"'); bs = 0 }
            else -> { sb.append("\\".repeat(bs)).append(c); bs = 0 }
        }
    }
    sb.append("\\".repeat(2 * bs)).append('"')
    return sb.toString()
}

/**
 * Windows desktop mode: the agent's user, its password (DPAPI-encrypted, readable by the user only) and the root
 * folder holding the agent's copies.
 *
 * Permissions of the root: the user, SYSTEM and Administrators have full control, the agent can only read (so it
 * cannot touch Mia's helper in `.mia`). Each project gets a folder in the root that the agent can modify.
 */
class DesktopSetup(private val home: MiaHome, val config: DesktopConfig) {
    private val dir: File get() = File(home.root, "desktop")
    val credFile: File get() = File(dir, "agent.cred")
    internal val launcher: File get() = File(dir, "mia-launcher.ps1")
    private val hostScript: File get() = File(dir, "mia-agent.ps1")
    val root: File get() = File(config.root)
    private val agentScript: File get() = File(root, ".mia\\mia-agent.ps1")

    /** "COMPUTER\user" of the agent. */
    val agentAccount: String get() = if (config.user.contains('\\')) config.user else "${System.getenv("COMPUTERNAME") ?: "."}\\${config.user}"
    private val me: String get() = "${System.getenv("USERDOMAIN") ?: System.getenv("COMPUTERNAME")}\\${System.getProperty("user.name")}"

    val hasPassword: Boolean get() = credFile.isFile

    /** Stores the agent's password with DPAPI (only the current Windows user can decrypt it). */
    fun savePassword(password: CharArray) {
        val ps = "\$s = [Console]::In.ReadToEnd(); ConvertTo-SecureString \$s -AsPlainText -Force | ConvertFrom-SecureString"
        val bytes = String(password).toByteArray(Charsets.UTF_8)
        try {
            val r = Proc.run(listOf(HelperScript.powershell(), "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", ps), input = bytes)
            if (!r.ok || r.out.isBlank()) throw MiaException("Saving the password failed: ${r.err.trim()}")
            dir.mkdirs()
            credFile.writeText(r.out.trim())
        } finally {
            bytes.fill(0)
        }
    }

    fun forgetPassword() { credFile.delete() }

    /** The helper as the agent. */
    fun runner(): AgentRunner {
        HelperScript.install(hostScript)
        installLauncher()
        return CredentialRunner(agentScript, config.user, credFile, launcher)
    }

    /** The helper as the user, for the host folders. */
    fun hostRunner(): AgentRunner = SameUserRunner(HelperScript.install(hostScript))

    internal fun installLauncher(): File {
        val t = DesktopSetup::class.java.getResource("/desktop/mia-launcher.ps1")!!.readText()
        if (!launcher.isFile || launcher.readText() != t) { dir.mkdirs(); launcher.writeText(t) }
        return launcher
    }

    fun projectDir(p: Project): File = File(root, p.name)

    fun agentDir(p: Project, f: FolderBinding): String = File(projectDir(p), f.name).path

    /**
     * Creates the root with its permissions (once) and refreshes the helper in it. The root must belong to the user:
     * one created by someone else (e.g. by the agent, since any user may create folders in C:\) is refused.
     */
    fun prepareRoot() {
        if (!root.exists()) {
            root.mkdirs()
            icacls(root, "/inheritance:r", "/grant:r",
                "$me:(OI)(CI)F", "*S-1-5-18:(OI)(CI)F", "*S-1-5-32-544:(OI)(CI)F", "$agentAccount:(OI)(CI)RX")
        }
        requireMine(root)
        val t = HelperScript.text()
        if (!agentScript.isFile || agentScript.readText() != t) {
            requireNoLink(agentScript.parentFile)
            agentScript.parentFile.mkdirs()
            agentScript.writeText(t)
        }
    }

    /** The project's folder in the root, modifiable by the agent. */
    fun prepareProject(p: Project) {
        prepareRoot()
        val d = projectDir(p)
        if (!d.exists()) {
            d.mkdirs()
            icacls(d, "/grant", "$agentAccount:(OI)(CI)M")
        }
        requireNoLink(d)
        requireMine(d)
    }

    /** Removes the project's folder once the agent's copies are gone (never recursively: only if empty). */
    fun removeProjectDir(p: Project) {
        val d = projectDir(p)
        if (d.isDirectory && !DesktopAgentFolder.isLink(d.toPath())) runCatching { Files.delete(d.toPath()) }
    }

    private fun requireMine(f: File) {
        val owner = Files.getOwner(f.toPath()).name
        val mine = owner.equals(me, ignoreCase = true) || owner.substringAfter('\\').equals(System.getProperty("user.name"), ignoreCase = true)
        if (!mine) throw MiaException("$f belongs to $owner, not to you: Mia does not use it. Remove it, or choose another root folder.")
    }

    private fun requireNoLink(f: File) {
        if (DesktopAgentFolder.isLink(f.toPath())) throw MiaException("$f is a link: Mia does not use it.")
    }

    private fun icacls(f: File, vararg args: String) {
        val r = Proc.run(listOf("icacls", f.path) + args)
        if (!r.ok) throw MiaException("Setting the permissions of $f failed: ${(r.out + r.err).trim().take(800)}")
    }

    /** Script for an administrator: creates the agent's local, standard user. */
    fun writeAdminScript(): File {
        val f = File(dir, "mia-desktop-setup.ps1")
        dir.mkdirs()
        f.writeText(
            """
            |# Creates the Windows user that Mia's coding agent works as (run once, as an administrator).
            |# A local, standard account: no admin rights, no domain credentials.
            |#Requires -RunAsAdministrator
            |param([string]${'$'}User = '${config.user.substringAfter('\\')}')
            |${'$'}pw = Read-Host -AsSecureString "Password for ${'$'}User"
            |New-LocalUser -Name ${'$'}User -Password ${'$'}pw -FullName 'Mia agent' -Description 'Coding agent account used by Mia' -PasswordNeverExpires
            |Add-LocalGroupMember -SID 'S-1-5-32-545' -Member ${'$'}User
            |Write-Host "Created ${'$'}User. Log in once with Switch user to create its profile."
            |""".trimMargin().replace("\n", "\r\n"),
        )
        return f
    }

    data class Probe(val user: String?, val rootWritable: Boolean, val readable: List<String>, val denied: List<String>)

    /** Asks the helper, as the agent, which of [paths] it can read and whether it can write the root (it must not). */
    fun probe(paths: List<String>): Probe {
        val r = runner().run("probe", root.path, paths).orThrow("Running as ${config.user}")
        var user: String? = null
        var writable = false
        val readable = ArrayList<String>()
        val denied = ArrayList<String>()
        for (line in r.text.lines()) {
            val state = line.substringBefore('\t')
            val v = line.substringAfter('\t')
            when (state) {
                "user" -> user = v
                "writable" -> writable = true
                "readable" -> readable += v
                "denied", "missing" -> denied += v
            }
        }
        return Probe(user, writable, readable, denied)
    }

    /** Whether the Secondary Logon service, which starts processes as another user, is running. */
    fun secondaryLogonRunning(): Boolean? = runCatching {
        Proc.run(listOf(HelperScript.powershell(), "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", "(Get-Service seclogon).Status"))
            .out.trim().equals("Running", ignoreCase = true)
    }.getOrNull()

    /** Folders on the PATH that every user can write: the agent could put programs there that the user then runs. */
    fun pathWritableByAll(): List<String> {
        val ps = """
            ${'$'}sids = 'S-1-1-0','S-1-5-11','S-1-5-32-545'
            ${'$'}w = [Security.AccessControl.FileSystemRights]'Write, Modify, FullControl, CreateFiles, AppendData'
            foreach (${'$'}d in (${'$'}env:Path -split ';' | Where-Object { ${'$'}_ -and (Test-Path -LiteralPath ${'$'}_) })) {
              try { ${'$'}acl = Get-Acl -LiteralPath ${'$'}d } catch { continue }
              foreach (${'$'}r in ${'$'}acl.Access) {
                if (${'$'}r.AccessControlType -ne 'Allow') { continue }
                try { ${'$'}sid = ${'$'}r.IdentityReference.Translate([Security.Principal.SecurityIdentifier]).Value } catch { continue }
                if ((${'$'}sids -contains ${'$'}sid) -and ((${'$'}r.FileSystemRights -band ${'$'}w) -ne 0)) { ${'$'}d; break }
              }
            }
        """.trimIndent()
        val r = runCatching { Proc.run(listOf(HelperScript.powershell(), "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", ps)) }.getOrNull()
        return r?.out?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct().orEmpty()
    }
}
