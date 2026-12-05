package ai.opencode.app

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.cancellable
import ai.opencode.workspace.LocalWorkspaceClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.workspace.WorkspaceStatus

/** Whether this server is the one the workspace hosts on this phone. */
internal val OpenCodeServer.isOnDevice: Boolean
    get() = url.startsWith("http://127.0.0.1:") || url.startsWith("http://localhost:")

/**
 * The on-device workspace: a proot rootfs with `opencode` inside it, answering on 127.0.0.1.
 * Starting it is the only new step in the app's flow; once it answers, the app connects exactly as
 * it would to a computer, so pairing, the session store and the event stream are untouched.
 *
 * Progress comes from the client's [LocalWorkspaceClient.status] flow rather than the effect: the
 * unpack reports byte counts and the server reports its wait for `/api/info`.
 */
internal fun startLocalWorkspace(state: AppFeature.State): Reduced<AppFeature.State, AppFeature.Action> {
    val runtime = dependency(LocalWorkspaceClient)
    return Reduced(
        state.copy(
            localRuntime = WorkspaceStatus.Preparing(null),
            isEditingServer = false,
            isScanningPairingCode = false,
            pasteError = null,
        ),
        Effect.merge(
            Effect.run<AppFeature.Action> { send ->
                runtime.status.collect { send(AppFeature.Action.LocalRuntimeStatus(it)) }
            }.cancellable(AppFeature.CancelID.LocalRuntime, cancelInFlight = true),
            Effect.run { runtime.start() },
        ),
    )
}

internal fun AppFeature.localRuntimeStatus(
    status: WorkspaceStatus,
    state: AppFeature.State,
): Reduced<AppFeature.State, AppFeature.Action> = when (status) {
    WorkspaceStatus.Idle -> Reduced(state.copy(localRuntime = null))
    is WorkspaceStatus.Running -> {
        // Loopback: no local-network permission, no pairing code. The same protocol as a computer.
        val connected = selectServer(status.server, state.copy(localRuntime = null))
        Reduced(connected.state, Effect.merge(connected.effect, Effect.cancel(AppFeature.CancelID.LocalRuntime)))
    }
    is WorkspaceStatus.Failed -> {
        dependency(HapticsClient).play(Haptic.error)
        Reduced(state.copy(localRuntime = status))
    }
    is WorkspaceStatus.Preparing, is WorkspaceStatus.Starting -> Reduced(state.copy(localRuntime = status))
}
