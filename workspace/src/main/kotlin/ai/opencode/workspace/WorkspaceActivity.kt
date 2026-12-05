package ai.opencode.workspace

import ai.opencode.core.ui.OpenCodeAppTheme
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch

/**
 * The workspace's terminal: a shell inside the rootfs, on the phone. Opened from the connection
 * screen; `MODE_SERVE` opens it running `opencode serve` instead, which is the quickest way to see
 * why the server didn't answer.
 */
class WorkspaceActivity : ComponentActivity() {

    private lateinit var session: TerminalSession

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val environment = ProotEnvironment(applicationContext)
        val argv = when (intent.getStringExtra(EXTRA_MODE)) {
            MODE_SERVE -> listOf(
                "/usr/local/bin/opencode", "serve", "--hostname", "127.0.0.1", "--port", DEFAULT_PORT.toString(),
            )
            else -> listOf("/bin/bash", "-l")
        }
        session = TerminalSession(environment, argv)
        setContent {
            OpenCodeAppTheme {
                val text by session.text.collectAsState()
                val running by session.isRunning.collectAsState()
                var error by remember { mutableStateOf<String?>(null) }
                val scope = rememberCoroutineScope()
                LaunchedEffect(Unit) {
                    try {
                        session.prepare()
                    } catch (failure: Throwable) {
                        error = failure.message ?: failure.javaClass.simpleName
                    }
                }
                WorkspaceView(
                    text = text,
                    isRunning = running,
                    error = error,
                    onSend = { line -> session.write(line) },
                    onRestart = {
                        scope.launch {
                            session.close()
                            error = null
                            try {
                                session.prepare()
                            } catch (failure: Throwable) {
                                error = failure.message ?: failure.javaClass.simpleName
                            }
                        }
                    },
                    onClose = { finish() },
                )
            }
        }
    }

    override fun onDestroy() {
        if (::session.isInitialized) session.close()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_MODE = "ai.opencode.workspace.mode"
        const val MODE_SERVE = "serve"
        const val DEFAULT_PORT = 4096
    }
}
