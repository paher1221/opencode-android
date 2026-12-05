package ai.opencode.workspace

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A workspace failure worth showing as a sentence: a missing payload, a failed unpack. */
class WorkspaceException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * The proot rootfs under the app's private storage.
 *
 * Layout, all inside `filesDir/workspace`:
 *
 * ```
 * rootfs/            the unpacked Linux system (from assets/workspace/rootfs.tar.gz)
 * home/              the guest's /root, kept across restarts
 * tmp/               PROOT_TMP_DIR, and the guest's /tmp
 * logs/              `opencode serve`'s output
 * rootfs.version     the version.txt the unpacked rootfs came from
 * ```
 *
 * proot and its loader are never copied here: they live in `nativeLibraryDir`, the only place on
 * an Android 10+ device where the app may execve from. The guest's own binaries are executed by
 * proot's loader, so they never need the exec permission either.
 */
class ProotEnvironment(private val context: Context) {

    /** `filesDir/workspace`. */
    val baseDir = File(context.filesDir, WORKSPACE)

    val rootfsDir = File(baseDir, "rootfs")

    /** The guest's `/root`, bound in on every launch so its config and sessions outlive a restart. */
    val homeDir = File(baseDir, "home")
    val tmpDir = File(baseDir, "tmp")
    val logDir = File(baseDir, "logs")

    private val versionMarker = File(baseDir, "rootfs.version")

    /** Where Android extracts `libproot.so` and friends (legacy jniLibs packaging). */
    val nativeLibraryDir: File get() = File(context.applicationInfo.nativeLibraryDir)

    val prootBinary: File get() = File(nativeLibraryDir, "libproot.so")
    val prootLoader: File get() = File(nativeLibraryDir, "libprootloader.so")

    /** proot built by Termux links this; a static build doesn't ship it. */
    val tallocLibrary: File get() = File(nativeLibraryDir, "libtalloc.so")

    val guestShell: File get() = File(rootfsDir, "bin/sh")
    val guestOpencode: File get() = File(rootfsDir, "usr/local/bin/opencode")

    /** The version the last successful unpack wrote, or "" when it has never unpacked. */
    val installedVersion: String get() = versionMarker.takeIf { it.isFile }?.readText()?.trim().orEmpty()

    /** The payload's own version: rebuilding the tarball re-unpacks it without touching code. */
    fun bundledVersion(): String =
        runCatching { context.assets.open("workspace/$ASSET_VERSION").bufferedReader().use { it.readText() }.trim() }
            .getOrDefault("")
            .ifEmpty { "0" }

    fun hasRootfsAsset(): Boolean = runCatching { context.assets.open("workspace/$ASSET_ROOTFS").close() }.isSuccess

    suspend fun ensureInstalled(onStatus: (String) -> Unit = {}): File = withContext(Dispatchers.IO) {
        val version = bundledVersion()
        requirePayload()
        baseDir.mkdirs()
        homeDir.mkdirs()
        tmpDir.mkdirs()
        logDir.mkdirs()
        if (guestShell.isFile && installedVersion == version) return@withContext rootfsDir
        onStatus(STATUS_UNPACKING)
        unpack(version)
        rootfsDir
    }

    /**
     * Fails with a sentence instead of a puzzling shell error when the payload wasn't bundled.
     * The three files are all that a working launch needs.
     */
    fun requirePayload() {
        if (!prootBinary.isFile || !prootLoader.isFile) {
            throw WorkspaceException(
                "proot is missing from the app's native libraries (libproot.so, libprootloader.so).",
            )
        }
        if (!hasRootfsAsset()) {
            throw WorkspaceException("The bundled Linux system is missing (assets/workspace/$ASSET_ROOTFS).")
        }
    }

    private fun unpack(version: String) {
        rootfsDir.deleteRecursively()
        if (!rootfsDir.mkdirs()) throw WorkspaceException("Could not create ${rootfsDir.absolutePath}.")
        val archive = File(baseDir, "rootfs.tar.gz")
        var copied = 0L
        context.assets.open("workspace/$ASSET_ROOTFS").use { input ->
            archive.outputStream().use { output ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    copied += read
                }
            }
        }
        try {
            extract(archive)
            if (!guestShell.isFile) throw WorkspaceException("The Linux system's archive had no bin/sh.")
            versionMarker.writeText(version)
            AppLog.app.notice { "workspace: rootfs $version unpacked, $copied bytes" }
        } finally {
            archive.delete()
        }
    }

    /**
     * `tar xzf`. toybox reports ownership it cannot restore as an error on some builds, so the
     * exit code alone isn't trusted: `bin/sh` after the unpack is the proof.
     */
    private fun extract(archive: File) {
        val process = try {
            ProcessBuilder("/system/bin/tar", "xzf", archive.absolutePath, "-C", rootfsDir.absolutePath)
                .redirectErrorStream(true)
                .start()
        } catch (error: IOException) {
            throw WorkspaceException("Could not run the system tar.", error)
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val code = process.waitFor()
        if (code != 0 && !guestShell.isFile) {
            throw WorkspaceException("Unpacking the Linux system failed (tar exit $code): ${output.take(300)}")
        }
        if (code != 0) AppLog.app.notice { "workspace: tar exited $code but bin/sh is in place" }
    }

    /**
     * Everything proot needs in its environment. `PROOT_LOADER` is the line that makes guest
     * binaries run on Android 10+: proot maps the ELF itself instead of exec'ing it.
     */
    fun guestEnvironment(): Map<String, String> = mapOf(
        "HOME" to "/root",
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "TERM" to "xterm-256color",
        "LANG" to "C.UTF-8",
        "SHELL" to "/bin/bash",
        "TMPDIR" to "/tmp",
        "PROOT_TMP_DIR" to tmpDir.absolutePath,
        "PROOT_LOADER" to prootLoader.absolutePath,
        // Some Android kernels refuse the seccomp acceleration proot tries first.
        "PROOT_NO_SECCOMP" to "1",
        "LD_LIBRARY_PATH" to nativeLibraryDir.absolutePath,
    )

    /**
     * A proot command for [argv] inside the rootfs. `/dev`, `/proc` and `/sys` are bound because a
     * runtime that reads `/proc/self` (Bun does) hangs without them; [homeDir] and [tmpDir] keep
     * the guest's home and tmp across launches.
     */
    fun prootCommand(argv: List<String>, workdir: String = "/root"): List<String> {
        val command = ArrayList<String>(argv.size + 18)
        command += prootBinary.absolutePath
        command += "--link2symlink"
        command += "-0"
        command += "-r"
        command += rootfsDir.absolutePath
        for (device in listOf("/dev", "/proc", "/sys")) {
            if (File(device).exists()) {
                command += "-b"
                command += device
            }
        }
        command += "-b"
        command += "${homeDir.absolutePath}:/root"
        command += "-b"
        command += "${tmpDir.absolutePath}:/tmp"
        command += "-w"
        command += workdir
        command += "--kill-on-exit"
        command += argv
        return command
    }

    /** Starts [command] with the guest environment, from the workspace directory. */
    fun start(command: List<String>): Process {
        baseDir.mkdirs()
        tmpDir.mkdirs()
        val builder = ProcessBuilder(command)
        builder.directory(baseDir)
        builder.environment().putAll(guestEnvironment())
        builder.redirectErrorStream(true)
        return builder.start()
    }

    /**
     * Kills an `opencode serve` a previous app process left behind. Android keeps `/proc` readable
     * for the app's own uid, so the guest's command line — which always carries the rootfs path —
     * finds it without relying on a pid file a crash could have lost.
     */
    fun killLeftovers() {
        val marker = rootfsDir.absolutePath
        val own = android.os.Process.myPid()
        for (dir in File("/proc").listFiles().orEmpty()) {
            val pid = dir.name.toIntOrNull() ?: continue
            if (pid == own) continue
            val bytes = runCatching { File(dir, "cmdline").readBytes() }.getOrNull() ?: continue
            if (bytes.isEmpty()) continue
            val text = String(bytes, Charsets.UTF_8).replace('\u0000', ' ')
            if (!text.contains(marker)) continue
            kill(pid)
            AppLog.app.notice { "workspace: killed leftover process $pid" }
        }
    }

    private fun kill(pid: Int) {
        runCatching { Os.kill(pid, OsConstants.SIGKILL) }
            .onFailure { AppLog.app.notice { "workspace: could not kill $pid (${it.javaClass.simpleName})" } }
    }

    companion object {
        const val WORKSPACE = "workspace"
        const val ASSET_ROOTFS = "rootfs.tar.gz"
        const val ASSET_VERSION = "version.txt"
        const val STATUS_UNPACKING = "Unpacking the Linux system…"

        /** The one workspace for the process, built over the installed application context. */
        val shared: ProotEnvironment by lazy {
            ProotEnvironment(dependency(AppContext).applicationContext)
        }
    }
}
