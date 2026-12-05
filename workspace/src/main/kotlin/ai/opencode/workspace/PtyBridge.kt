package ai.opencode.workspace

import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * A real terminal for the guest: `posix_openpt` → `fork` → `setsid` → `TIOCSCTTY` → `execve`,
 * the same shape Termux uses. Built only with `-Poc.ptyNative=true` (needs the NDK); without it
 * the terminal falls back to pipes, which runs a shell but has no line editing or window size.
 */
object PtyBridge {

    /** Whether `libpty.so` is in this build and loaded. */
    val isAvailable: Boolean by lazy {
        runCatching { System.loadLibrary("pty") }.isSuccess
    }

    /** The master side of a new pseudo-terminal, or -1. */
    external fun open(): Int

    /** `/dev/pts/N` for [master], or null. */
    external fun ptsName(master: Int): String?

    /** Forks [argv] onto [master] with [environment] (`KEY=value`), from [cwd]; returns the pid. */
    external fun spawn(master: Int, argv: Array<String>, cwd: String, environment: Array<String>): Int

    /** `TIOCSWINSZ`. */
    external fun resize(master: Int, rows: Int, cols: Int)

    /** Blocks until [pid] exits; its status. */
    external fun waitFor(pid: Int): Int
}

/** One open PTY session: [input] and [output] are the master side of the terminal. */
class PtyTerminal private constructor(
    private val master: Int,
    val pid: Int,
    val input: InputStream,
    val output: OutputStream,
) {

    fun resize(rows: Int, cols: Int) {
        if (rows > 0 && cols > 0) runCatching { PtyBridge.resize(master, rows, cols) }
    }

    fun close() {
        runCatching { input.close() }
        runCatching { output.close() }
    }

    companion object {
        /**
         * Starts [command] on a new PTY. Returns null when the bridge is missing or the kernel
         * refuses a terminal, so the caller can fall back to pipes.
         */
        fun open(command: List<String>, cwd: String, environment: Map<String, String>): PtyTerminal? {
            if (!PtyBridge.isAvailable) return null
            val master = runCatching { PtyBridge.open() }.getOrDefault(-1)
            if (master < 0) return null
            val descriptor = runCatching { ParcelFileDescriptor.adoptFd(master) }.getOrNull()
                ?: return null
            val pid = runCatching {
                PtyBridge.spawn(
                    master,
                    command.toTypedArray(),
                    cwd,
                    environment.map { (key, value) -> "$key=$value" }.toTypedArray(),
                )
            }.getOrDefault(-1)
            if (pid <= 0) {
                runCatching { descriptor.close() }
                return null
            }
            return PtyTerminal(
                master = master,
                pid = pid,
                input = FileInputStream(descriptor.fileDescriptor),
                output = FileOutputStream(descriptor.fileDescriptor),
            )
        }
    }
}
