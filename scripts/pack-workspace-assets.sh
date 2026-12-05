#!/bin/sh
# Builds the workspace payload: workspace/src/main/assets/workspace/rootfs.tar.gz
#
#   scripts/pack-workspace-assets.sh [--rootfs <dir|tarball>] [--opencode <version>]
#
# Without --rootfs a Debian bookworm arm64 rootfs is made with debootstrap, which needs Linux, root
# (or fakeroot + qemu-user on x86) and network. On the phone itself, `pkg install proot-distro` and
# `proot-distro install debian` gives an equivalent tree to pass with --rootfs.
#
# The opencode binary comes from npm: opencode-linux-arm64 is a single aarch64 ELF that needs
# glibc, which is why the rootfs is Debian and not Alpine.
set -eu

OPENCODE_VERSION="1.19.6"
ROOTFS=""
OUT="workspace/src/main/assets/workspace"

while [ $# -gt 0 ]; do
  case "$1" in
    --rootfs) ROOTFS="$2"; shift 2 ;;
    --opencode) OPENCODE_VERSION="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

if [ -z "$ROOTFS" ]; then
  echo "==> debootstrap bookworm arm64"
  # git and ripgrep are what OpenCode's tools shell out to; ca-certificates lets it reach a model.
  debootstrap --arch=arm64 --variant=minbase \
    --include=git,ripgrep,ca-certificates,curl,bash,procps \
    bookworm "$WORK/rootfs" http://deb.debian.org/debian
else
  echo "==> rootfs from $ROOTFS"
  mkdir -p "$WORK/rootfs"
  case "$ROOTFS" in
    *.tar.gz|*.tgz) tar xzf "$ROOTFS" -C "$WORK/rootfs" ;;
    *.tar) tar xf "$ROOTFS" -C "$WORK/rootfs" ;;
    *) cp -a "$ROOTFS"/. "$WORK/rootfs"/ ;;
  esac
fi

echo "==> opencode $OPENCODE_VERSION (linux-arm64)"
curl -fsSL -o "$WORK/opencode.tgz" \
  "https://registry.npmjs.org/opencode-linux-arm64/-/opencode-linux-arm64-$OPENCODE_VERSION.tgz"
tar xzf "$WORK/opencode.tgz" -C "$WORK"
install -D -m 0755 "$WORK/package/bin/opencode" "$WORK/rootfs/usr/local/bin/opencode"

# A stamp inside the guest too, so `opencode --version` can be compared with the app's expectation.
"$WORK/rootfs/usr/local/bin/opencode" --version > "$WORK/rootfs/etc/opencode-version" 2>/dev/null || true

mkdir -p "$OUT"
echo "==> rootfs.tar.gz"
tar czf "$OUT/rootfs.tar.gz" -C "$WORK/rootfs" .
date -u +%Y%m%d%H%M > "$OUT/version.txt"

echo "done: $OUT/rootfs.tar.gz ($(du -h "$OUT/rootfs.tar.gz" | cut -f1))"
echo "next: proot binaries in workspace/src/main/jniLibs/arm64-v8a/ (see workspace/README.md)"
