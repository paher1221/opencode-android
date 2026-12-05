Drop the workspace payload here before building:

  rootfs.tar.gz   Debian bookworm arm64 minirootfs with opencode installed at
                  /usr/local/bin/opencode (see scripts/pack-workspace-assets.sh)
  version.txt     Any string; changing it re-unpacks rootfs.tar.gz on next launch

Both files are gitignored, on purpose: the payload is ~270 MB.
