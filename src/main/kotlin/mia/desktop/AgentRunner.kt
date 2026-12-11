package mia.desktop

import mia.core.MiaException
import mia.core.ProcResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Output of the agent-side helper: stdout is binary (frames, bundles) or UTF-8 text. */
class AgentResult(val code: Int, val out: ByteArray, val err: String) {
    val ok: Boolean get() = code == 0
    val text: String get() = String(out, Charsets.UTF_8)

    fun toProc(): ProcResult = ProcResult(code, text, err)

    fun orThrow(what: String): AgentResult {
        if (!ok) throw MiaException("$what failed (exit code $code): ${err.ifBlank { text }.trim().take(2000)}")
        return this
    }
}

/**
 * Runs the agent-side helper (mia-agent.ps1). In desktop mode it runs as the agent's Windows user
 * ([CredentialRunner]); [SameUserRunner] runs it as the current user, for the host side and for tests.
 */
interface AgentRunner {
    fun run(cmd: String, root: String, args: List<String> = emptyList(), input: ByteArray? = null): AgentResult
}

object HelperScript {
    fun text(): String = HelperScript::class.java.getResource("/desktop/mia-agent.ps1")!!.readText()

    /** Writes the helper to [file] if missing or different; returns [file]. */
    fun install(file: File): File {
        val t = text()
        if (!file.isFile || file.readText() != t) {
            file.parentFile.mkdirs()
            file.writeText(t)
        }
        return file
    }

    private fun quote(s: String) = "'" + s.replace("'", "''") + "'"

    /**
     * powershell.exe arguments that run [script] with the helper's arguments. The script is loaded as a script
     * block, so an execution policy that forbids unsigned scripts does not stop it.
     */
    fun command(script: File, cmd: String, root: String, args: List<String>): List<String> {
        val encoded = if (args.isEmpty()) "_" else Base64.getEncoder().encodeToString(args.joinToString("\u0000").toByteArray(Charsets.UTF_8))
        val ps = "& ([ScriptBlock]::Create([IO.File]::ReadAllText(${quote(script.path)}))) ${quote(cmd)} ${quote(root)} ${quote(encoded)}"
        return listOf(powershell(), "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", ps)
    }

    fun powershell(): String {
        val sys = System.getenv("SystemRoot") ?: "C:\\Windows"
        val f = File(sys, "System32\\WindowsPowerShell\\v1.0\\powershell.exe")
        return if (f.isFile) f.path else "powershell.exe"
    }
}

/** Runs a process, feeding [input] and collecting stdout as bytes. */
internal fun runBinary(cmd: List<String>, input: ByteArray?, timeoutSec: Long = 3600): AgentResult {
    val p = try {
        ProcessBuilder(cmd).start()
    } catch (e: java.io.IOException) {
        throw MiaException("Cannot start '${cmd.first()}'", e)
    }
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    val tOut = Thread { p.inputStream.use { it.copyTo(out) } }
    val tErr = Thread { p.errorStream.use { it.copyTo(err) } }
    tOut.start(); tErr.start()
    try {
        p.outputStream.use { os -> if (input != null) os.write(input) }
    } catch (_: java.io.IOException) {
        // the helper stopped reading (it failed): its exit code and stderr say why
    }
    if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
        p.destroyForcibly()
        throw MiaException("Timed out after ${timeoutSec}s")
    }
    tOut.join(); tErr.join()
    return AgentResult(p.exitValue(), out.toByteArray(), err.toString(Charsets.UTF_8))
}

/** The helper as the current user: for the host folder (the user's own) and for tests. */
class SameUserRunner(private val script: File) : AgentRunner {
    override fun run(cmd: String, root: String, args: List<String>, input: ByteArray?): AgentResult =
        runBinary(HelperScript.command(script, cmd, root, args), input)
}

/** File contents exchanged with the helper ("get" and "put"). */
object Frames {
    class Entry(val path: String, val data: ByteArray?)

    fun encode(entries: Sequence<Entry>): ByteArray {
        val bos = ByteArrayOutputStream()
        val head = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        for (e in entries) {
            val p = e.path.toByteArray(Charsets.UTF_8)
            head.clear(); head.putInt(p.size)
            bos.write(head.array(), 0, 4)
            bos.write(p)
            head.clear(); head.putLong(e.data?.size?.toLong() ?: -1L)
            bos.write(head.array(), 0, 8)
            e.data?.let { bos.write(it) }
        }
        return bos.toByteArray()
    }

    /** Frames from the helper: untrusted, so sizes are checked against what actually arrived. */
    fun decode(bytes: ByteArray): List<Entry> {
        val res = ArrayList<Entry>()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0
        fun need(n: Long) { if (n < 0 || pos + n > bytes.size) throw MiaException("Malformed data from the agent's helper") }
        while (pos < bytes.size) {
            need(4); val n = buf.getInt(pos); pos += 4
            need(n.toLong()); val path = String(bytes, pos, n, Charsets.UTF_8); pos += n
            need(8); val len = buf.getLong(pos); pos += 8
            if (len < 0) { res += Entry(path, null); continue }
            need(len); res += Entry(path, bytes.copyOfRange(pos, pos + len.toInt())); pos += len.toInt()
        }
        return res
    }

}
