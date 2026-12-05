plugins {
    id("opencode.android.feature")
}

// The workspace runs a Linux rootfs on the phone with proot: no root, no remote server. Two kinds
// of prebuilt binaries ship with it, both arm64-v8a only:
//
//  - proot itself (proot + its loader + libtalloc), as jniLibs. Android 10+ refuses to execve a
//    file in the app's writable data directory, but the native library directory is executable, so
//    `libproot.so` and friends must land there. `useLegacyPackaging` forces them out of the APK
//    onto disk, which is what makes exec work.
android {
    namespace = "ai.opencode.workspace"
    defaultConfig {
        // The rootfs and proot are aarch64: one ABI, on purpose (see workspace/README.md).
        ndk { abiFilters += "arm64-v8a" }
    }
    packaging {
        jniLibs { useLegacyPackaging = true }
    }
}

// The PTY bridge (src/main/cpp/pty.c) is optional: building it needs the NDK. Without it the
// terminal falls back to pipes, which drives a shell but has no line editing or window size.
if (providers.gradleProperty("oc.ptyNative").orNull.toBoolean()) {
    android {
        externalNativeBuild {
            cmake { path = file("src/main/cpp/CMakeLists.txt") }
        }
    }
}

dependencies {
    implementation(libs.androidx.activity.compose)
}
