# `:workspace`

Runs a Linux rootfs on the phone with proot, and `opencode serve` inside it. The app talks to
`http://127.0.0.1:<port>` with the same `OpenCodeClient` it uses for a computer, so nothing about
sessions, streaming or prompts changes: only where the server runs.

Nothing is shipped in the APK. On first use the app downloads and installs the system itself
(the same approach RikkaHub's workspace takes):

- **Linux system**: Ubuntu's arm64 base image (`ubuntu-base-24.04.3-base-arm64.tar.gz` from
  cdimage.ubuntu.com) — glibc, so the dynamically linked `opencode` binary runs. Unpacked with
  the system's `tar`, then patched: DNS (`resolv.conf`), `hosts`, `hostname`, temp dirs.
- **OpenCode**: the V2 server (`opencode-linux-arm64.tar.gz` from the `v2.*` GitHub releases of
  anomalyco/opencode — the npm 1.x line only speaks the V1 contract), unpacked to
  `/usr/local/bin/opencode`. The guest server starts with a fixed password
  (`OPENCODE_SERVER_PASSWORD`), since a V2 server requires authentication even on loopback.
- **proot**: `libproot.so` + `libprootloader.so` (+ `libtalloc.so`) in `jniLibs/arm64-v8a`,
  fetched by CI from the Termux apt pool.

Two Android details make this work:

- **execve.** Since Android 10 an app may not execute a file in its own data directory. proot
  therefore ships as a native library (extracted by `useLegacyPackaging`), and the guest's binaries
  are mapped by proot's loader instead of exec'd.
- **`PROOT_LOADER`.** Points at `libprootloader.so`; without it every guest binary fails with
  `Permission denied`.

First launch downloads ~30 MB of system plus the ~130 MB opencode binary, then unpacks; later
launches compare the `rootfs.version` marker and skip straight to starting the server.
