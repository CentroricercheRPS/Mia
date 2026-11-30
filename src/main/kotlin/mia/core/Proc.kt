package mia.core

import java.io.File
import java.util.concurrent.TimeUnit

/** Result of an external process. */
data class ProcResult(val code: Int, val out: String, val err: String) {
    val ok: Boolean get() = code == 0

    fun orThrow(what: String): ProcResult {
        if (!ok) throw MiaException("$what failed (exit code $code):${err.ifBlank { out }.trim().take(2000)}")
        return this
    }
}

class MiaException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Runs external processes (docker, git). Arguments are always passed as a list, never through a shell,
 * so paths and names with spaces or special characters are never interpreted.
 */
object Proc {
    /** Test hook: when set, it replaces the real execution. */
    @Volatile var interceptor: ((List<String>) -> ProcResult?)? = null

    fun run(
        cmd: List<String>,
        cwd: File? = null,
        input: ByteArray? = null,
        env: Map<String, String> = emptyMap(),
        timeoutSec: Long = 3600,
    ): ProcResult {
        interceptor?.invoke(cmd)?.let { return it }
        val pb = ProcessBuilder(cmd)
        if (cwd != null) pb.directory(cwd)
        pb.environment().putAll(env)
        val p = try {
            pb.start()
        } catch (e: java.io.IOException) {
            throw MiaException("Cannot start '${cmd.first()}': is it installed and on the PATH?", e)
        }
        val outBuf = StringBuilder()
        val errBuf = StringBuilder()
        val tOut = Thread { p.inputStream.bufferedReader(Charsets.UTF_8).use { r -> r.forEachLine { synchronized(outBuf) { outBuf.appendLine(it) } } } }
        val tErr = Thread { p.errorStream.bufferedReader(Charsets.UTF_8).use { r -> r.forEachLine { synchronized(errBuf) { errBuf.appendLine(it) } } } }
        tOut.start(); tErr.start()
        p.outputStream.use { os -> if (input != null) os.write(input) }
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            throw MiaException("Timed out after ${timeoutSec}s:${cmd.joinToString(" ")}")
        }
        tOut.join(); tErr.join()
        return ProcResult(p.exitValue(), outBuf.toString(), errBuf.toString())
    }

    /** Runs and passes every line (stdout and stderr) to [onLine], useful to show progress in the TUI. */
    fun stream(
        cmd: List<String>,
        cwd: File? = null,
        env: Map<String, String> = emptyMap(),
        onLine: (String) -> Unit,
    ): Int {
        interceptor?.invoke(cmd)?.let { r -> (r.out + r.err).lineSequence().filter { it.isNotEmpty() }.forEach(onLine); return r.code }
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        if (cwd != null) pb.directory(cwd)
        pb.environment().putAll(env)
        val p = try {
            pb.start()
        } catch (e: java.io.IOException) {
            throw MiaException("Cannot start '${cmd.first()}': is it installed and on the PATH?", e)
        }
        p.outputStream.close()
        p.inputStream.bufferedReader(Charsets.UTF_8).use { r -> r.forEachLine(onLine) }
        return p.waitFor()
    }

    /** Runs writing stdout (binary) to [outFile]; returns exit code and stderr. */
    fun runToFile(cmd: List<String>, outFile: File, input: ByteArray? = null, timeoutSec: Long = 3600): ProcResult {
        interceptor?.invoke(cmd)?.let { outFile.writeText(it.out); return it.copy(out = "") }
        val pb = ProcessBuilder(cmd).redirectOutput(outFile)
        val p = pb.start()
        val errBuf = StringBuilder()
        val tErr = Thread { p.errorStream.bufferedReader().use { r -> r.forEachLine { errBuf.appendLine(it) } } }
        tErr.start()
        p.outputStream.use { os -> if (input != null) os.write(input) }
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            throw MiaException("Timed out after ${timeoutSec}s:${cmd.joinToString(" ")}")
        }
        tErr.join()
        return ProcResult(p.exitValue(), "", errBuf.toString())
    }

    /** Hands the terminal over to the process (interactive harness, shell). */
    fun interactive(cmd: List<String>, cwd: File? = null): Int {
        val pb = ProcessBuilder(cmd).inheritIO()
        if (cwd != null) pb.directory(cwd)
        return pb.start().waitFor()
    }
}
