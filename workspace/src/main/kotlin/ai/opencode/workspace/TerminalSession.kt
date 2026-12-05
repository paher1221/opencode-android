package ai.opencode.workspace

import ai.opencode.core.log.AppLog
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A shell inside the rootfs, kept open between commands.
 *
 * With the optional PTY bridge this is a real tty (`/dev/pts/N`), so line editing, prompts and
 * full-screen programs behave. Without it, proot's own stdin/stdout are pipes: the same shell runs,
 * but programs that ask the terminal for its size see none.
 */
class TerminalSession(
    private val environment: ProotEnvironment,
    private val argv: List<String> = listOf("/bin/bash", "-l"),
) {

    private val _text = MutableStateFlow("")
    val text: StateFlow<String> = _text

    private val _running = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _running

    private var process: Process? = null
    private var pty: PtyTerminal? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var reader: Thread? = null

    /** Unpacks the rootfs if needed, then starts the shell. */
    suspend fun prepare() {
        environment.ensureInstalled()
        start()
    }

    /** Starts the shell. Safe to call twice: a running session is left alone. */
    fun start() {
        if (_running.value) return
        val command = environment.prootCommand(argv)
        val session = PtyTerminal.open(command, environment.baseDir.absolutePath, environment.guestEnvironment())
        if (session != null) {
            pty = session
            input = session.input
            output = session.output
        } else {
            val started = environment.start(command)
            process = started
            input = started.inputStream
            output = started.outputStream
        }
        _running.value = true
        append("\n$ ")
        reader = Thread { read() }.apply {
            isDaemon = true
            name = "workspace-terminal"
            start()
        }
    }

    /** Sends one line to the shell. */
    fun write(command: String) {
        val stream = output ?: return
        runCatching {
            stream.write((command + "\n").toByteArray())
            stream.flush()
        }.onFailure { AppLog.app.notice { "workspace: terminal write failed (${it.javaClass.simpleName})" } }
    }

    fun resize(rows: Int, cols: Int) {
        pty?.resize(rows, cols)
    }

    fun close() {
        _running.value = false
        runCatching { output?.close() }
        runCatching { input?.close() }
        runCatching { pty?.close() }
        runCatching { process?.destroy() }
        process = null
        pty = null
        input = null
        output = null
        reader = null
    }

    private fun read() {
        val stream = input ?: return
        val buffer = ByteArray(4096)
        try {
            while (true) {
                val read = stream.read(buffer)
                if (read <= 0) break
                append(String(buffer, 0, read, Charsets.UTF_8))
            }
        } catch (error: Exception) {
            AppLog.app.notice { "workspace: terminal closed (${error.javaClass.simpleName})" }
        } finally {
            _running.value = false
        }
    }

    /** Appends output, keeping the last [MAX_LINES] lines: a transcript, not a log file. */
    private fun append(chunk: String) {
        if (chunk.isEmpty()) return
        val combined = _text.value + chunk.replace("\r\n", "\n")
        val lines = combined.split('\n')
        if (lines.size <= MAX_LINES) {
            _text.value = combined
            return
        }
        _text.value = lines.takeLast(MAX_LINES).joinToString("\n")
    }

    companion object {
        const val MAX_LINES = 600
    }
}
