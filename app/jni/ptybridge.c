#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

JNIEXPORT jintArray JNICALL
Java_dev_archdroid_PtyBridge_spawn(JNIEnv *env, jclass cls,
                                   jstring jLkernel, jstring jRootfs, jstring jShell,
                                   jobjectArray jBinds, jint cols, jint rows) {
    (void)cls;
    const char *lkernel = (*env)->GetStringUTFChars(env, jLkernel, NULL);
    const char *rootfs  = (*env)->GetStringUTFChars(env, jRootfs, NULL);
    const char *shell   = (*env)->GetStringUTFChars(env, jShell, NULL);
    if (!lkernel || !rootfs || !shell) return NULL;

    char *binds[16];
    int nbinds = 0;
    if (jBinds) {
        jsize n = (*env)->GetArrayLength(env, jBinds);
        if (n > 16) n = 16;
        for (jsize i = 0; i < n; i++) {
            jstring jb = (jstring)(*env)->GetObjectArrayElement(env, jBinds, i);
            if (!jb) continue;
            const char *s = (*env)->GetStringUTFChars(env, jb, NULL);
            if (s) {
                if (s[0] != '\0') binds[nbinds++] = strdup(s);
                (*env)->ReleaseStringUTFChars(env, jb, s);
            }
            (*env)->DeleteLocalRef(env, jb);
        }
    }

    int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (master < 0 || grantpt(master) != 0 || unlockpt(master) != 0) {
        if (master >= 0) close(master);
        for (int i = 0; i < nbinds; i++) free(binds[i]);
        (*env)->ReleaseStringUTFChars(env, jLkernel, lkernel);
        (*env)->ReleaseStringUTFChars(env, jRootfs, rootfs);
        (*env)->ReleaseStringUTFChars(env, jShell, shell);
        return NULL;
    }

    char slave_name[128];
    if (ptsname_r(master, slave_name, sizeof(slave_name)) != 0) {
        close(master);
        for (int i = 0; i < nbinds; i++) free(binds[i]);
        (*env)->ReleaseStringUTFChars(env, jLkernel, lkernel);
        (*env)->ReleaseStringUTFChars(env, jRootfs, rootfs);
        (*env)->ReleaseStringUTFChars(env, jShell, shell);
        return NULL;
    }

    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 24);
    ioctl(master, TIOCSWINSZ, &ws);

    pid_t pid = fork();
    if (pid == 0) {
        close(master);
        setsid();
        int slave = open(slave_name, O_RDWR);
        if (slave < 0) _exit(126);
        ioctl(slave, TIOCSCTTY, 0);
        dup2(slave, 0);
        dup2(slave, 1);
        dup2(slave, 2);
        if (slave > 2) close(slave);

        /* Close inherited Java/Binder FDs above stderr */
        int maxfd = (int)sysconf(_SC_OPEN_MAX);
        if (maxfd < 0 || maxfd > 1024) maxfd = 1024;
        for (int fd = 3; fd < maxfd; fd++) close(fd);

        /* Start guest with a clean unblocked signal mask (don't inherit Zygote/ART blocked signals) */
        sigset_t empty;
        sigemptyset(&empty);
        sigprocmask(SIG_SETMASK, &empty, NULL);

        setenv("TERM", "xterm-256color", 1);
        setenv("XDG_RUNTIME_DIR", "/run/user/0", 1);
        setenv("WAYLAND_DISPLAY", "wayland-0", 1);
        char *argv[1 + 16 * 2 + 4];
        int ac = 0;
        argv[ac++] = (char *)lkernel;
        for (int i = 0; i < nbinds; i++) {
            argv[ac++] = "-b";
            argv[ac++] = binds[i];
        }
        argv[ac++] = (char *)rootfs;
        argv[ac++] = (char *)shell;
        argv[ac++] = "-l";
        argv[ac] = NULL;
        execv(lkernel, argv);
        _exit(127);
    }

    for (int i = 0; i < nbinds; i++) free(binds[i]);
    (*env)->ReleaseStringUTFChars(env, jLkernel, lkernel);
    (*env)->ReleaseStringUTFChars(env, jRootfs, rootfs);
    (*env)->ReleaseStringUTFChars(env, jShell, shell);

    if (pid < 0) {
        close(master);
        return NULL;
    }

    jint pair[2] = { master, (jint)pid };
    jintArray out = (*env)->NewIntArray(env, 2);
    if (out) (*env)->SetIntArrayRegion(env, out, 0, 2, pair);
    return out;
}

JNIEXPORT void JNICALL
Java_dev_archdroid_PtyBridge_setWinsize(JNIEnv *env, jclass cls, jint fd, jint cols, jint rows) {
    (void)env; (void)cls;
    if (fd < 0 || cols <= 0 || rows <= 0) return;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_col = (unsigned short)cols;
    ws.ws_row = (unsigned short)rows;
    ioctl(fd, TIOCSWINSZ, &ws);
}

JNIEXPORT jint JNICALL
Java_dev_archdroid_PtyBridge_readFd(JNIEnv *env, jclass cls, jint fd, jbyteArray jbuf) {
    (void)cls;
    jsize len = (*env)->GetArrayLength(env, jbuf);
    jbyte *buf = (*env)->GetByteArrayElements(env, jbuf, NULL);
    if (!buf) return -1;
    ssize_t n;
    do {
        n = read(fd, buf, (size_t)len);
    } while (n < 0 && errno == EINTR);
    (*env)->ReleaseByteArrayElements(env, jbuf, buf, 0);
    return (jint)n;
}

JNIEXPORT jint JNICALL
Java_dev_archdroid_PtyBridge_writeFd(JNIEnv *env, jclass cls, jint fd, jbyteArray jbuf, jint len) {
    (void)cls;
    if (len <= 0) return 0;
    jbyte *buf = (*env)->GetByteArrayElements(env, jbuf, NULL);
    if (!buf) return -1;
    ssize_t total = 0;
    while (total < len) {
        ssize_t n = write(fd, buf + total, (size_t)(len - total));
        if (n < 0) {
            if (errno == EINTR) continue;
            total = -1;
            break;
        }
        total += n;
    }
    (*env)->ReleaseByteArrayElements(env, jbuf, buf, JNI_ABORT);
    return (jint)total;
}

JNIEXPORT void JNICALL
Java_dev_archdroid_PtyBridge_closeFd(JNIEnv *env, jclass cls, jint fd) {
    (void)env; (void)cls;
    if (fd >= 0) close(fd);
}

JNIEXPORT void JNICALL
Java_dev_archdroid_PtyBridge_killGroup(JNIEnv *env, jclass cls, jint pid) {
    (void)env; (void)cls;
    if (pid > 0) {
        kill(-pid, SIGTERM);
        usleep(50000);
        kill(-pid, SIGKILL);
        int status = 0;
        while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    }
}
