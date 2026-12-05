package ai.opencode.workspace

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A workspace failure worth showing as a sentence: a failed download, a failed unpack. */
class WorkspaceException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * The proot rootfs under the app's private storage.
 *
 * Layout, all inside `filesDir/workspace`:
 *
 * ```
 * rootfs/            the unpacked Linux system (downloaded on first use, RikkaHub-style)
 * home/              the guest's /root, kept across restarts
 * tmp/               PROOT_TMP_DIR, and the guest's /tmp
 * logs/              `opencode serve`'s output
 * rootfs.version     what the unpacked rootfs was built from
 * ```
 *
 * Nothing is shipped in the APK: on first use the app downloads Ubuntu's arm64 base image
 * (glibc, so the dynamically linked `opencode` binary runs), unpacks it with the system `tar`,
 * drops `opencode` into `/usr/local/bin` and patches the usual proot suspects (DNS, hosts,
 * hostname). Later launches compare the version marker and skip the download.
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

    /** The version the last successful install wrote, or "" when it has never installed. */
    val installedVersion: String get() = versionMarker.takeIf { it.isFile }?.readText()?.trim().orEmpty()

    suspend fun ensureInstalled(onStatus: (String) -> Unit = {}): File = withContext(Dispatchers.IO) {
        requirePayload()
        baseDir.mkdirs()
        homeDir.mkdirs()
        tmpDir.mkdirs()
        logDir.mkdirs()
        if (guestShell.isFile && guestOpencode.isFile && installedVersion == expectedVersion) {
            return@withContext rootfsDir
        }
        install(onStatus)
        rootfsDir
    }

    /**
     * Fails with a sentence instead of a puzzling shell error when proot didn't ship. The rootfs
     * itself is downloaded on demand, so only the two native libraries block a launch here.
     */
    fun requirePayload() {
        if (!prootBinary.isFile || !prootLoader.isFile) {
            throw WorkspaceException(
                "proot is missing from the app's native libraries (libproot.so, libprootloader.so).",
            )
        }
    }

    /** Downloads and unpacks the rootfs, then installs `opencode` into it. Idempotent. */
    private fun install(onStatus: (String) -> Unit) {
        rootfsDir.deleteRecursively()
        if (!rootfsDir.mkdirs()) throw WorkspaceException("Could not create ${rootfsDir.absolutePath}.")

        val rootfsArchive = File(baseDir, "rootfs.tar.gz")
        val opencodeArchive = File(baseDir, "opencode.tgz")
        try {
            onStatus(STATUS_DOWNLOADING)
            download(ROOTFS_URL, rootfsArchive, onStatus, STATUS_DOWNLOADING)
            extract(rootfsArchive)
            if (!guestShell.isFile) throw WorkspaceException("The Linux system's archive had no bin/sh.")

            onStatus(STATUS_DOWNLOADING_OPENCODE)
            download(OPENCODE_URL, opencodeArchive, onStatus, STATUS_DOWNLOADING_OPENCODE)
            installOpencode(opencodeArchive)

            patchRootfs()
            versionMarker.writeText(expectedVersion)
            AppLog.app.notice { "workspace: rootfs $expectedVersion installed" }
        } finally {
            rootfsArchive.delete()
            opencodeArchive.delete()
        }
    }

    /**
     * The release tarball unpacks to `opencode` at its root (the npm one to `package/bin/opencode`);
     * move the binary to where the app expects it.
     */
    private fun installOpencode(archive: File) {
        val staging = File(baseDir, "opencode-pkg")
        try {
            staging.deleteRecursively()
            staging.mkdirs()
            extractTo(archive, staging)
            val binary = sequenceOf("package/bin/opencode", "opencode")
                .map { File(staging, it) }
                .firstOrNull { it.isFile }
                ?: throw WorkspaceException("OpenCode's archive had no opencode binary.")
            val target = guestOpencode
            target.parentFile?.mkdirs()
            if (!binary.renameTo(target)) {
                binary.copyTo(target, overwrite = true)
                binary.delete()
            }
            target.setExecutable(true, false)
        } finally {
            staging.deleteRecursively()
        }
    }

    /**
     * The usual proot suspects, the same ones RikkaHub patches after a rootfs download: DNS (the
     * stock resolv.conf is a systemd symlink that leads nowhere here), hosts, hostname and the
     * writable temp directories.
     */
    private fun patchRootfs() {
        val etcDir = File(rootfsDir, "etc")
        if (etcDir.isDirectory) {
            val resolvConf = File(etcDir, "resolv.conf")
            if (resolvConf.exists() || java.nio.file.Files.isSymbolicLink(resolvConf.toPath())) {
                resolvConf.delete()
            }
            resolvConf.writeText(
                buildString {
                    appendLine("# Generated by opencode-android workspace.")
                    DEFAULT_DNS_SERVERS.forEach { appendLine("nameserver $it") }
                },
            )

            val hosts = File(etcDir, "hosts")
            if (!hosts.isFile || hosts.readText().isEmpty()) {
                hosts.writeText("127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n")
            }
            val hostname = File(etcDir, "hostname")
            if (!hostname.isFile || hostname.readText().trim().isEmpty()) {
                hostname.writeText("localhost\n")
            }
        }
        listOf("tmp", "var/tmp", "root").forEach { File(rootfsDir, it).mkdirs() }
    }

    /** Streams [url] into [target], reporting progress through [onStatus] as `label… 42%`. */
    private fun download(url: String, target: File, onStatus: (String) -> Unit, label: String) {
        target.parentFile?.mkdirs()
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = true
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw WorkspaceException("Downloading $label failed: HTTP $code.")
            val total = connection.contentLengthLong.takeIf { it > 0 } ?: -1L
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(1 shl 16)
                    var copied = 0L
                    var lastReport = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (total > 0 && copied - lastReport >= total / 100) {
                            lastReport = copied
                            onStatus("$label ${copied * 100 / total}%")
                        }
                    }
                }
            }
        } catch (error: IOException) {
            throw if (error is WorkspaceException) error else WorkspaceException("Downloading $label failed.", error)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * `tar xzf` into the rootfs. toybox reports ownership it cannot restore as an error on some
     * builds, so the exit code alone isn't trusted: `bin/sh` after the unpack is the proof.
     */
    private fun extract(archive: File) = extractTo(archive, rootfsDir)

    private fun extractTo(archive: File, targetDir: File) {
        val process = try {
            ProcessBuilder("/system/bin/tar", "xzf", archive.absolutePath, "-C", targetDir.absolutePath)
                .redirectErrorStream(true)
                .start()
        } catch (error: IOException) {
            throw WorkspaceException("Could not run the system tar.", error)
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val code = process.waitFor()
        if (code != 0 && !File(targetDir, "bin/sh").isFile && targetDir == rootfsDir) {
            throw WorkspaceException("Unpacking the Linux system failed (tar exit $code): ${output.take(300)}")
        }
        if (code != 0 && targetDir == rootfsDir) {
            AppLog.app.notice { "workspace: tar exited $code but bin/sh is in place" }
        }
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
        "OPENCODE_SERVER_PASSWORD" to LOCAL_SERVER_PASSWORD,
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
        const val STATUS_DOWNLOADING = "Downloading the Linux system…"
        const val STATUS_DOWNLOADING_OPENCODE = "Downloading OpenCode…"

        /**
         * Ubuntu's arm64 base image: glibc, so the dynamically linked opencode binary runs, and
         * small enough (~30 MB) to download on first use. Same source RikkaHub's workspace uses.
         */
        const val ROOTFS_URL =
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-arm64.tar.gz"

        /**
         * The guest's OpenCode, the V2 server from the GitHub release at install time. The app
         * speaks the V2 contract (`/api/info` with `version`, `pid` and `urls`), which the npm
         * 1.x line never implemented — its `/api/info` is the web app's HTML.
         */
        const val OPENCODE_VERSION = "2.4.5"
        const val OPENCODE_URL =
            "https://github.com/anomalyco/opencode/releases/download/v$OPENCODE_VERSION/opencode-linux-arm64.tar.gz"

        /**
         * The guest server's password. A V2 server requires authentication even on loopback, so
         * `opencode serve` starts with this fixed value (OPENCODE_SERVER_PASSWORD) and the app
         * connects with it as it would with any password-protected server.
         */
        const val LOCAL_SERVER_PASSWORD = "opencode-local-workspace"

        /** Bump when [ROOTFS_URL] or [OPENCODE_URL] changes; re-downloads without touching code. */
        const val expectedVersion = "ubuntu-base-24.04.3-arm64/opencode-$OPENCODE_VERSION"

        private val DEFAULT_DNS_SERVERS = listOf("1.1.1.1", "8.8.8.8", "223.5.5.5")
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000

        /** The one workspace for the process, built over the installed application context. */
        val shared: ProotEnvironment by lazy {
            ProotEnvironment(dependency(AppContext).applicationContext)
        }
    }
}
