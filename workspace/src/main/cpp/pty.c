/*
 * A PTY bridge for the workspace, in the shape Termux uses: posix_openpt, fork, setsid,
 * TIOCSCTTY, execve, waitpid. Built only with -Poc.ptyNative=true; the Kotlin side checks
 * PtyBridge.isAvailable and falls back to pipes when this library is absent.
 */
#include <jni.h>

#include <errno.h>
#include <fcntl.h>
#include <pty.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#include <android/log.h>

#define LOG_TAG "OpenCodeWorkspace"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* Java String[] -> char*[], NULL terminated. Caller frees with free_strings. */
static char **to_c_strings(JNIEnv *env, jobjectArray array, int *count_out) {
    if (array == NULL) {
        *count_out = 0;
        return NULL;
    }
    jsize length = (*env)->GetArrayLength(env, array);
    char **result = (char **) calloc((size_t) length + 1, sizeof(char *));
    if (result == NULL) {
        *count_out = 0;
        return NULL;
    }
    for (jsize i = 0; i < length; i++) {
        jstring item = (jstring) (*env)->GetObjectArrayElement(env, array, i);
        const char *chars = item == NULL ? NULL : (*env)->GetStringUTFChars(env, item, NULL);
        result[i] = chars == NULL ? NULL : strdup(chars);
        if (chars != NULL) (*env)->ReleaseStringUTFChars(env, item, chars);
        if (item != NULL) (*env)->DeleteLocalRef(env, item);
    }
    *count_out = (int) length;
    return result;
}

static void free_strings(char **strings, int count) {
    if (strings == NULL) return;
    for (int i = 0; i < count; i++) free(strings[i]);
    free(strings);
}

JNIEXPORT jint JNICALL
Java_ai_opencode_workspace_PtyBridge_open(JNIEnv *env, jobject thiz) {
    (void) env;
    (void) thiz;
    int master = posix_openpt(O_RDWR | O_NOCTTY);
    if (master < 0) {
        LOGE("posix_openpt failed: %s", strerror(errno));
        return -1;
    }
    if (grantpt(master) != 0 || unlockpt(master) != 0) {
        LOGE("grantpt/unlockpt failed: %s", strerror(errno));
        close(master);
        return -1;
    }
    return master;
}

JNIEXPORT jstring JNICALL
Java_ai_opencode_workspace_PtyBridge_ptsName(JNIEnv *env, jobject thiz, jint master) {
    (void) thiz;
    const char *name = ptsname((int) master);
    if (name == NULL) return NULL;
    return (*env)->NewStringUTF(env, name);
}

JNIEXPORT jint JNICALL
Java_ai_opencode_workspace_PtyBridge_spawn(JNIEnv *env, jobject thiz, jint master, jobjectArray argv,
                                           jstring cwd, jobjectArray environment) {
    (void) thiz;
    int argc = 0;
    int envc = 0;
    char **args = to_c_strings(env, argv, &argc);
    char **envp = to_c_strings(env, environment, &envc);
    if (args == NULL || argc == 0) {
        free_strings(args, argc);
        free_strings(envp, envc);
        return -1;
    }
    const char *directory = cwd == NULL ? NULL : (*env)->GetStringUTFChars(env, cwd, NULL);
    const char *slave_name = ptsname((int) master);
    if (slave_name == NULL) {
        LOGE("ptsname failed: %s", strerror(errno));
        if (directory != NULL) (*env)->ReleaseStringUTFChars(env, cwd, directory);
        free_strings(args, argc);
        free_strings(envp, envc);
        return -1;
    }
    /* Copy the name: the child closes `master`, and the pointer is owned by libc. */
    char slave_path[128];
    strncpy(slave_path, slave_name, sizeof(slave_path) - 1);
    slave_path[sizeof(slave_path) - 1] = '\0';

    pid_t pid = fork();
    if (pid < 0) {
        LOGE("fork failed: %s", strerror(errno));
        if (directory != NULL) (*env)->ReleaseStringUTFChars(env, cwd, directory);
        free_strings(args, argc);
        free_strings(envp, envc);
        return -1;
    }
    if (pid == 0) {
        setsid();
        int slave = open(slave_path, O_RDWR);
        if (slave < 0) _exit(126);
        ioctl(slave, TIOCSCTTY, 0);
        dup2(slave, STDIN_FILENO);
        dup2(slave, STDOUT_FILENO);
        dup2(slave, STDERR_FILENO);
        if (slave > STDERR_FILENO) close(slave);
        close((int) master);
        if (directory != NULL) chdir(directory);
        execve(args[0], args, envp);
        _exit(127);
    }
    if (directory != NULL) (*env)->ReleaseStringUTFChars(env, cwd, directory);
    free_strings(args, argc);
    free_strings(envp, envc);
    return (jint) pid;
}

JNIEXPORT void JNICALL
Java_ai_opencode_workspace_PtyBridge_resize(JNIEnv *env, jobject thiz, jint master, jint rows, jint cols) {
    (void) env;
    (void) thiz;
    struct winsize size;
    memset(&size, 0, sizeof(size));
    size.ws_row = (unsigned short) rows;
    size.ws_col = (unsigned short) cols;
    if (ioctl((int) master, TIOCSWINSZ, &size) != 0) {
        LOGE("TIOCSWINSZ failed: %s", strerror(errno));
    }
}

JNIEXPORT jint JNICALL
Java_ai_opencode_workspace_PtyBridge_waitFor(JNIEnv *env, jobject thiz, jint pid) {
    (void) env;
    (void) thiz;
    int status = 0;
    pid_t result;
    do {
        result = waitpid((pid_t) pid, &status, 0);
    } while (result < 0 && errno == EINTR);
    if (result < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}
