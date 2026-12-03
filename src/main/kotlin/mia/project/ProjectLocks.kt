package mia.project

import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption

/**
 * Per-project session lock, so two Mia instances do not run a session (sync in, harness, review, stop) on the
 * same project at once. It is an OS file lock on `<project>/session.lock`: the OS releases it when the process
 * ends, even abruptly, so a crash never leaves a project locked. A second instance can still open a shell.
 */
class ProjectLocks(private val kind: String = "session", private val dirOf: (String) -> File) {
    private val held = HashMap<String, Pair<FileChannel, FileLock>>()

    private fun file(name: String): File = File(dirOf(name), "$kind.lock")

    /** Takes the lock (re-entrant in this process); false if another Mia instance holds it. */
    @Synchronized
    fun acquire(name: String): Boolean {
        if (held.containsKey(name)) return true
        val f = file(name)
        f.parentFile?.mkdirs()
        val ch = FileChannel.open(f.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        val lock = try { ch.tryLock() } catch (_: OverlappingFileLockException) { null }
        if (lock == null) { ch.close(); return false }
        held[name] = ch to lock
        // who holds it, for the other instances: the OS lock does not say, and on Windows a locked file cannot be read
        runCatching { owner(name).writeText("${ProcessHandle.current().pid()}\t${java.time.LocalDateTime.now().withNano(0)}\n") }
        return true
    }

    private fun owner(name: String): File = File(dirOf(name), "$kind.owner")

    /** The Mia instance that last took the lock: its process id and when, or null if unknown. */
    fun holder(name: String): Pair<Long, String>? = runCatching {
        val (pid, since) = owner(name).readText().trim().split('\t', limit = 2)
        pid.toLong() to since
    }.getOrNull()

    @Synchronized
    fun release(name: String) {
        held.remove(name)?.let { (ch, lock) -> runCatching { lock.release() }; runCatching { ch.close() } }
    }

    /** Releases every lock this process holds, except those in [keep]. */
    @Synchronized
    fun releaseAllExcept(keep: Set<String>) {
        (held.keys - keep).toList().forEach { release(it) }
    }

    @Synchronized
    fun holds(name: String): Boolean = held.containsKey(name)

    /** Whether another Mia instance is running a session on the project (this one's own lock does not count). */
    @Synchronized
    fun heldElsewhere(name: String): Boolean {
        if (held.containsKey(name)) return false
        if (!dirOf(name).isDirectory) return false
        if (!acquire(name)) return true
        release(name)
        return false
    }
}
