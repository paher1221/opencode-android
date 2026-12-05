package ai.opencode.workspace

import ai.opencode.core.log.AppLog
import ai.opencode.server.OpenCodeServer
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * `opencode serve` inside the rootfs, reachable at `http://127.0.0.1:<port>`.
 *
 * The app already speaks the OpenCode server protocol; hosting that server on the phone instead of
 * on a computer is the whole change. Nothing here re-implements the protocol: the app's existing
 * `OpenCodeClient`, SSE stream and session store keep working, against loopback.
 */
class LocalOpenCodeServer(private val environment: ProotEnvironment) {

    /** The last port this process used. */
    @Volatile
    var port: Int = 0
        private set

    @Volatile
    private var process: Process? = null

    private val stateFile get() = File(environment.baseDir, "server.state")
    private val logFile get() = File(environment.logDir, "opencode.log")

    /** The `http://127.0.0.1:<port>` server when one is already answering, else null. */
    suspend fun running(): OpenCodeServer? = withContext(Dispatchers.IO) {
        val saved = readState() ?: return@withContext null
        if (!answers(saved.first)) return@withContext null
        port = saved.first
        OpenCodeServer(url = baseURL(saved.first), username = USERNAME, password = ProotEnvironment.LOCAL_SERVER_PASSWORD)
    }

    /**
     * Starts the guest's server and waits for `/api/info`. A previous run's leftovers are killed
     * first: two servers on one port would answer each other's probes.
     */
    suspend fun start(onStatus: (String) -> Unit = {}): OpenCodeServer = withContext(Dispatchers.IO) {
        environment.ensureInstalled()
        if (!environment.guestOpencode.isFile) {
            throw WorkspaceException(
                "opencode is not installed in the Linux system (expected /usr/local/bin/opencode). " +
                    "Restart the workspace to download it again.",
            )
        }
        environment.killLeftovers()
        val chosen = freePort()
        port = chosen
        onStatus("Starting OpenCode in the Linux workspace…")
        val command = environment.prootCommand(
            listOf(
                "/usr/local/bin/opencode", "serve",
                "--hostname", "127.0.0.1",
                "--port", chosen.toString(),
            ),
        )
        val started = environment.start(command)
        process = started
        stateFile.parentFile?.mkdirs()
        // java.lang.Process on Android has no pid(); the recorded pid is informational only —
        // leftover cleanup scans /proc by command line instead (ProotEnvironment.killLeftovers).
        stateFile.writeText("$chosen\n0")
        drain(started)
        awaitInfo(chosen, started)
        AppLog.app.notice { "workspace: opencode serve answered on port $chosen" }
        OpenCodeServer(url = baseURL(chosen), username = USERNAME, password = ProotEnvironment.LOCAL_SERVER_PASSWORD)
    }

    fun stop() {
        val running = process
        process = null
        runCatching { running?.destroy() }
        runCatching { stateFile.delete() }
    }

    /** The last lines `opencode serve` wrote, for the failure dialog. */
    fun logTail(limit: Int = 20): String {
        val file = logFile
        if (!file.isFile) return ""
        return runCatching { file.readLines().takeLast(limit).joinToString("\n") }.getOrDefault("")
    }

    private fun baseURL(port: Int): String = "http://127.0.0.1:$port"

    private fun readState(): Pair<Int, Long>? {
        val lines = runCatching { stateFile.readLines() }.getOrNull() ?: return null
        val port = lines.getOrNull(0)?.trim()?.toIntOrNull() ?: return null
        val pid = lines.getOrNull(1)?.trim()?.toLongOrNull() ?: 0L
        return port to pid
    }

    /** Waits up to [timeoutMillis] for `/api/info`; a dead process fails at once, with its log. */
    private suspend fun awaitInfo(port: Int, process: Process, timeoutMillis: Long = 120_000) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (answers(port)) return
            if (!process.isAlive) {
                val tail = logTail()
                throw WorkspaceException(
                    if (tail.isEmpty()) "opencode serve exited before it answered."
                    else "opencode serve exited before it answered:\n$tail",
                )
            }
            delay(400)
        }
        throw WorkspaceException("opencode serve did not answer within ${timeoutMillis / 1000}s.\n${logTail()}")
    }

    /**
     * A plain GET on `/api/info` with the guest's credentials: the one request that needs no
     * protocol code. A V2 server answers 401 without them, even on loopback.
     */
    private fun answers(port: Int): Boolean {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL("${baseURL(port)}/api/info").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 800
                readTimeout = 800
                useCaches = false
                val credentials = "$USERNAME:${ProotEnvironment.LOCAL_SERVER_PASSWORD}"
                setRequestProperty(
                    "Authorization",
                    "Basic " + java.util.Base64.getEncoder().encodeToString(credentials.toByteArray(Charsets.UTF_8)),
                )
            }
            connection.responseCode == HttpURLConnection.HTTP_OK
        } catch (_: IOException) {
            false
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun freePort(): Int {
        for (candidate in DEFAULT_PORT until DEFAULT_PORT + 10) {
            try {
                ServerSocket().use { socket ->
                    socket.reuseAddress = true
                    socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), candidate))
                }
                return candidate
            } catch (_: IOException) {
                continue
            }
        }
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { return it.localPort }
    }

    /** Keeps the process' output out of a full pipe, into a log the dialog and the terminal read. */
    private fun drain(process: Process) {
        val file = logFile
        file.parentFile?.mkdirs()
        val thread = Thread {
            runCatching {
                file.outputStream().buffered().use { output ->
                    process.inputStream.use { input ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            output.flush()
                        }
                    }
                }
            }
        }
        thread.isDaemon = true
        thread.name = "workspace-opencode-log"
        thread.start()
    }

    companion object {
        const val DEFAULT_PORT = 4096
        const val USERNAME = "opencode"
    }
}
