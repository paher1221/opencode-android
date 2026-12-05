The proot executables go here, renamed so Android extracts them as native libraries:

  libproot.so         the proot binary
  libprootloader.so   proot's `loader` (PROOT_LOADER; needed on Android 10+)
  libtalloc.so        proot's libtalloc.so.2
  libandroid-shmem.so optional, if the proot build needs it

`useLegacyPackaging = true` in build.gradle.kts extracts them into nativeLibraryDir, the one
place on the device where the app may execve from.
