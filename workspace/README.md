# `:workspace`

Runs a Linux rootfs on the phone with proot, and `opencode serve` inside it. The app talks to
`http://127.0.0.1:<port>` with the same `OpenCodeClient` it uses for a computer, so nothing about
sessions, streaming or prompts changes: only where the server runs.

```
assets/workspace/rootfs.tar.gz   Debian arm64 minirootfs + /usr/local/bin/opencode
assets/workspace/version.txt     bump to re-unpack
jniLibs/arm64-v8a/libproot.so    proot
jniLibs/arm64-v8a/libprootloader.so  proot's loader (PROOT_LOADER)
jniLibs/arm64-v8a/libtalloc.so   proot's dependency, when it isn't static
src/main/cpp/pty.c               optional PTY bridge (-Poc.ptyNative=true, needs the NDK)
```

Nothing in `assets/` or `jniLibs/` is committed: the payload is ~270 MB. Build it with
`scripts/pack-workspace-assets.sh`.

Two Android details make this work:

- **execve.** Since Android 10 an app may not execute a file in its own data directory. proot
  therefore ships as a native library (extracted by `useLegacyPackaging`), and the guest's binaries
  are mapped by proot's loader instead of exec'd.
- **`PROOT_LOADER`.** Points at `libprootloader.so`; without it every guest binary fails with
  `Permission denied`.

First launch copies the tarball out of assets and unpacks it with the system's `tar`, which takes a
few seconds for ~270 MB. Later launches compare `version.txt` with the unpacked marker and skip it.
