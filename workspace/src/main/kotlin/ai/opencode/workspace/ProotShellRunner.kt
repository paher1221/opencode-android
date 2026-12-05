package ai.opencode.workspace

import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One guest command's outcome. [timedOut] means the process was killed, not that it failed. */
data class ShellResult(val exitCode: Int, val output: String, val timedOut: Boolean = false) {
    val isSuccess: Boolean get() = !timedOut && exitCode == 0
}

/**
 * Runs one command inside the rootfs and collects its output: the non-interactive half of the
 * workspace, enough for `opencode --version`, a package check or a one-off diagnostic. The
 * terminal uses [TerminalSession] instead, which stays open and keeps its stdin.
 */
class ProotShellRunner(private val environment: ProotEnvironment) {

    suspend fun run(
        argv: List<String>,
        timeout: Duration = 60.seconds,
        workdir: String = "/root",
        maxBytes: Int = 256 * 1024,
    ): ShellResult = withContext(Dispatchers.IO) {
        environment.ensureInstalled()
        val process = environment.start(environment.prootCommand(argv, workdir))
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { input ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        synchronized(output) {
                            if (output.length < maxBytes) output.append(buffer, 0, read)
                        }
                    }
                }
            }
        }
        reader.isDaemon = true
        reader.start()
        val finished = process.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
        }
        reader.join(1_000)
        val text = synchronized(output) { output.toString() }
        ShellResult(
            exitCode = if (finished) runCatching { process.exitValue() }.getOrDefault(-1) else -1,
            output = text,
            timedOut = !finished,
        )
    }

    /** `opencode --version` inside the guest, or null when the binary isn't where it should be. */
    suspend fun opencodeVersion(): String? {
        environment.ensureInstalled()
        if (!environment.guestOpencode.isFile) return null
        val result = run(listOf("/usr/local/bin/opencode", "--version"), timeout = 30.seconds)
        return result.output.trim().lines().firstOrNull { it.isNotBlank() }
    }
}
