package ai.opencode.workspace

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.server.OpenCodeServer
import android.content.Intent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Where the on-device OpenCode server is in its start-up. */
sealed interface WorkspaceStatus {
    data object Idle : WorkspaceStatus
    data class Preparing(val detail: String?) : WorkspaceStatus
    data class Starting(val detail: String?) : WorkspaceStatus
    /** It answered `/api/info`; [server] is the loopback server the app connects to as any other. */
    data class Running(val server: OpenCodeServer) : WorkspaceStatus
    data class Failed(val message: String) : WorkspaceStatus
}

/**
 * The app's door to the workspace: start the on-device server, stop it, open the terminal. One
 * instance per process behind [Key]; the server it starts is the same OpenCode the app would
 * otherwise reach over a LAN or a tailnet.
 */
interface LocalWorkspaceClient {

    val status: StateFlow<WorkspaceStatus>

    /** Unpacks the rootfs when needed and starts `opencode serve`; progress arrives on [status]. */
    fun start()

    fun cancelStart()

    fun stop()

    fun openTerminal()

    /** The last lines `opencode serve` wrote, for a failure message. */
    fun logTail(): String

    companion object Key : DependencyKey<LocalWorkspaceClient> {
        override val liveValue: LocalWorkspaceClient by lazy {
            ProotLocalWorkspaceClient(ProotEnvironment.shared)
        }
        override val testValue: LocalWorkspaceClient get() = IdleLocalWorkspaceClient
    }
}

private object IdleLocalWorkspaceClient : LocalWorkspaceClient {
    private val state = MutableStateFlow<WorkspaceStatus>(WorkspaceStatus.Idle)
    override val status: StateFlow<WorkspaceStatus> = state
    override fun start() = Unit
    override fun cancelStart() = Unit
    override fun stop() = Unit
    override fun openTerminal() = Unit
    override fun logTail(): String = ""
}

private class ProotLocalWorkspaceClient(private val environment: ProotEnvironment) : LocalWorkspaceClient {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow<WorkspaceStatus>(WorkspaceStatus.Idle)
    override val status: StateFlow<WorkspaceStatus> = _status
    private val server = LocalOpenCodeServer(environment)
    private var job: Job? = null

    override fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            try {
                // A server a previous app process started keeps its port and its rootfs mount.
                server.running()?.let {
                    _status.value = WorkspaceStatus.Running(it)
                    return@launch
                }
                _status.value = WorkspaceStatus.Preparing(null)
                environment.ensureInstalled { detail -> _status.value = WorkspaceStatus.Preparing(detail) }
                _status.value = WorkspaceStatus.Starting(null)
                val started = server.start { detail -> _status.value = WorkspaceStatus.Starting(detail) }
                _status.value = WorkspaceStatus.Running(started)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                val tail = server.logTail()
                val message = buildString {
                    append(error.message ?: error.javaClass.simpleName)
                    if (tail.isNotEmpty()) append("\n\n").append(tail)
                }
                AppLog.app.error { "workspace: start failed (${error.javaClass.simpleName})" }
                _status.value = WorkspaceStatus.Failed(message)
            }
        }
    }

    override fun cancelStart() {
        job?.cancel()
        job = null
        if (_status.value !is WorkspaceStatus.Running) _status.value = WorkspaceStatus.Idle
    }

    override fun stop() {
        job?.cancel()
        job = null
        server.stop()
        environment.killLeftovers()
        _status.value = WorkspaceStatus.Idle
    }

    override fun openTerminal() {
        val context = dependency(AppContext).applicationContext
        val intent = Intent(context, WorkspaceActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { AppLog.app.error { "workspace: terminal did not open (${it.javaClass.simpleName})" } }
    }

    override fun logTail(): String = server.logTail()
}
