#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static int copy_binds(JNIEnv *env, jobjectArray jBinds, char *binds[16]) {
    int nbinds = 0;
    if (!jBinds) return 0;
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
    return nbinds;
}

static void free_binds(char *binds[16], int nbinds) {
    for (int i = 0; i < nbinds; i++) free(binds[i]);
}

static int g_pulse_port = 0;

static int find_runtime_dir(char *binds[16], int nbinds, char out[4096], size_t *out_len) {
    const char *suf = ":/run/user/0";
    size_t slen = strlen(suf);
    for (int i = 0; i < nbinds; i++) {
        size_t blen = strlen(binds[i]);
        if (blen > slen && strcmp(binds[i] + blen - slen, suf) == 0) {
            size_t hlen = blen - slen;
            if (hlen + 32 > 4096) return 0;
            memcpy(out, binds[i], hlen);
            out[hlen] = '\0';
            if (out_len) *out_len = hlen;
            return 1;
        }
    }
    return 0;
}

static void format_pulse_server(char out[32], char *binds[16], int nbinds) {
    out[0] = '\0';
    int port = __atomic_load_n(&g_pulse_port, __ATOMIC_ACQUIRE);
    if (port <= 0 || port > 65535) return;
    /* Only expose PULSE_SERVER when /run/user/0 (holding pulse-cookie) is bind-mounted. */
    char rt[4096];
    if (find_runtime_dir(binds, nbinds, rt, NULL)) {
        snprintf(out, 32, "tcp:127.0.0.1:%d", port);
    }
}

static int has_session_bus(char *binds[16], int nbinds) {
    char path[4096];
    size_t hlen = 0;
    if (!find_runtime_dir(binds, nbinds, path, &hlen)) return 0;
    memcpy(path + hlen, "/bus", 5);
    struct stat st;
    return lstat(path, &st) == 0 && S_ISSOCK(st.st_mode);
}

static void read_xwayland_display(char out[16], char *binds[16], int nbinds) {
    out[0] = '\0';
    char path[4096];
    size_t hlen = 0;
    if (!find_runtime_dir(binds, nbinds, path, &hlen)) return;
    memcpy(path + hlen, "/xwayland-display", 18);
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return;
    char buf[16];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 1) return;
    while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r')) n--;
    if (n < 2 || n > 5 || buf[0] != ':') return;
    for (ssize_t i = 1; i < n; i++) {
        if (buf[i] < '0' || buf[i] > '9') return;
    }
    memcpy(out, buf, (size_t)n);
    out[n] = '\0';
}

static void child_exec(const char *lkernel, const char *rootfs, const char *shell,
                       const char *cmd, char *binds[16], int nbinds, int fake_root,
                       const char *pulse_server, int has_bus, const char *xdisplay) {
    int maxfd = (int)sysconf(_SC_OPEN_MAX);
    if (maxfd < 0 || maxfd > 1024) maxfd = 1024;
    for (int fd = 3; fd < maxfd; fd++) close(fd);

    /* Unblock signals so guest does not inherit Zygote/ART blocked masks */
    sigset_t empty;
    sigemptyset(&empty);
    sigprocmask(SIG_SETMASK, &empty, NULL);

    setenv("TERM", "xterm-256color", 1);
    setenv("XDG_RUNTIME_DIR", "/run/user/0", 1);
    setenv("WAYLAND_DISPLAY", "wayland-0", 1);
    if (pulse_server && pulse_server[0] != '\0') {
        setenv("PULSE_SERVER", pulse_server, 1);
        setenv("PULSE_COOKIE", "/run/user/0/pulse-cookie", 1);
    }
    if (has_bus) setenv("DBUS_SESSION_BUS_ADDRESS", "unix:path=/run/user/0/bus", 1);
    else unsetenv("DBUS_SESSION_BUS_ADDRESS");
    if (xdisplay && xdisplay[0] != '\0') {
        setenv("DISPLAY", xdisplay, 1);
        /* xwayland-satellite is non-reparenting; without this OpenJDK AWT ignores WM resizes. */
        setenv("_JAVA_AWT_WM_NONREPARENTING", "1", 0);
    } else {
        unsetenv("DISPLAY");
    }

    char *argv[1 + 1 + 16 * 2 + 5];
    int ac = 0;
    argv[ac++] = (char *)lkernel;
    if (!fake_root) argv[ac++] = "--no-fake-root";
    for (int i = 0; i < nbinds; i++) {
        argv[ac++] = "-b";
        argv[ac++] = binds[i];
    }
    argv[ac++] = "--";
    argv[ac++] = (char *)rootfs;
    argv[ac++] = (char *)shell;
    if (cmd && cmd[0] != '\0') {
        argv[ac++] = "-lc";
        argv[ac++] = (char *)cmd;
    } else {
        argv[ac++] = "-l";
    }
    argv[ac] = NULL;
    execv(lkernel, argv);
    _exit(127);
}

static jintArray make_pair(JNIEnv *env, int fd, pid_t pid) {
    jint pair[2] = { (jint)fd, (jint)pid };
    jintArray out = (*env)->NewIntArray(env, 2);
    if (out) (*env)->SetIntArrayRegion(env, out, 0, 2, pair);
    return out;
}

JNIEXPORT void JNICALL
Java_today_honkai_lgd_PtyBridge_setPulsePort(JNIEnv *env, jclass cls, jint port) {
    (void)env; (void)cls;
    __atomic_store_n(&g_pulse_port, (port > 0 && port <= 65535) ? (int)port : 0, __ATOMIC_RELEASE);
}

JNIEXPORT jintArray JNICALL
Java_today_honkai_lgd_PtyBridge_spawn(JNIEnv *env, jclass cls,
                                      jstring jLkernel, jstring jRootfs, jstring jShell,
                                      jstring jCmd, jobjectArray jBinds, jboolean fakeRoot,
                                      jint cols, jint rows) {
    (void)cls;
    const char *lkernel = (*env)->GetStringUTFChars(env, jLkernel, NULL);
    const char *rootfs  = (*env)->GetStringUTFChars(env, jRootfs, NULL);
    const char *shell   = (*env)->GetStringUTFChars(env, jShell, NULL);
    const char *cmd     = jCmd ? (*env)->GetStringUTFChars(env, jCmd, NULL) : NULL;
    if (!lkernel || !rootfs || !shell) goto fail_str;

    char *binds[16];
    int nbinds = copy_binds(env, jBinds, binds);

    int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    char slave_name[128];
    if (master < 0 || grantpt(master) != 0 || unlockpt(master) != 0 ||
        ptsname_r(master, slave_name, sizeof(slave_name)) != 0) {
        if (master >= 0) close(master);
        free_binds(binds, nbinds);
        goto fail_str;
    }

    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 24);
    ioctl(master, TIOCSWINSZ, &ws);

    char pulse_srv[32];
    format_pulse_server(pulse_srv, binds, nbinds);
    int has_bus = has_session_bus(binds, nbinds);
    char xdisplay[16];
    read_xwayland_display(xdisplay, binds, nbinds);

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
        child_exec(lkernel, rootfs, shell, cmd, binds, nbinds, fakeRoot == JNI_TRUE, pulse_srv, has_bus, xdisplay);
    }

    free_binds(binds, nbinds);
    (*env)->ReleaseStringUTFChars(env, jLkernel, lkernel);
    (*env)->ReleaseStringUTFChars(env, jRootfs, rootfs);
    (*env)->ReleaseStringUTFChars(env, jShell, shell);
    if (jCmd && cmd) (*env)->ReleaseStringUTFChars(env, jCmd, cmd);

    if (pid < 0) {
        close(master);
        return NULL;
    }
    return make_pair(env, master, pid);

fail_str:
    if (lkernel) (*env)->ReleaseStringUTFChars(env, jLkernel, lkernel);
    if (rootfs)  (*env)->ReleaseStringUTFChars(env, jRootfs, rootfs);
    if (shell)   (*env)->ReleaseStringUTFChars(env, jShell, shell);
    if (jCmd && cmd) (*env)->ReleaseStringUTFChars(env, jCmd, cmd);
    return NULL;
}

JNIEXPORT jintArray JNICALL
Java_today_honkai_lgd_PtyBridge_spawnPipe(JNIEnv *env, jclass cls,
                                          jstring jLkernel, jstring jRootfs, jstring jShell,
                                          jstring jCmd, jobjectArray jBinds, jboolean fakeRoot) {
    (void)cls;
    const char *lkernel = (*env)->GetStringUTFChars(env, jLkernel, NULL);
    const char *rootfs  = (*env)->GetStringUTFChars(env, jRootfs, NULL);
    const char *shell   = (*env)->GetStringUTFChars(env, jShell, NULL);
    const char *cmd     = (*env)->GetStringUTFChars(env, jCmd, NULL);
    if (!lkernel || !rootfs || !shell || !cmd) goto fail_str;

    char *binds[16];
    int nbinds = copy_binds(env, jBinds, binds);

    int pfd[2];
    if (pipe2(pfd, O_CLOEXEC) != 0) {
        free_binds(binds, nbinds);
        goto fail_str;
    }

    char pulse_srv[32];
    format_pulse_server(pulse_srv, binds, nbinds);
    int has_bus = has_session_bus(binds, nbinds);
    char xdisplay[16];
    read_xwayland_display(xdisplay, binds, nbinds);

    pid_t pid = fork();
    if (pid == 0) {
        close(pfd[0]);
        setsid();
        int dn = open("/dev/null", O_RDONLY);
        if (dn >= 0) {
            dup2(dn, 0);
            if (dn > 2) close(dn);
        }
        dup2(pfd[1], 1);
        dup2(pfd[1], 2);
        if (pfd[1] > 2) close(pfd[1]);
        child_exec(lkernel, rootfs, shell, cmd, binds, nbinds, fakeRoot == JNI_TRUE, pulse_srv, has_bus, xdisplay);
    }

    close(pfd[1]);
    free_binds(binds, nbinds);
    (*env)->ReleaseStringUTFChars(env, jLkernel, lkernel);
    (*env)->ReleaseStringUTFChars(env, jRootfs, rootfs);
    (*env)->ReleaseStringUTFChars(env, jShell, shell);
    (*env)->ReleaseStringUTFChars(env, jCmd, cmd);

    if (pid < 0) {
        close(pfd[0]);
        return NULL;
    }
    return make_pair(env, pfd[0], pid);

fail_str:
    if (lkernel) (*env)->ReleaseStringUTFChars(env, jLkernel, lkernel);
    if (rootfs)  (*env)->ReleaseStringUTFChars(env, jRootfs, rootfs);
    if (shell)   (*env)->ReleaseStringUTFChars(env, jShell, shell);
    if (cmd)     (*env)->ReleaseStringUTFChars(env, jCmd, cmd);
    return NULL;
}

JNIEXPORT void JNICALL
Java_today_honkai_lgd_PtyBridge_setWinsize(JNIEnv *env, jclass cls, jint fd, jint cols, jint rows) {
    (void)env; (void)cls;
    if (fd < 0 || cols <= 0 || rows <= 0) return;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_col = (unsigned short)cols;
    ws.ws_row = (unsigned short)rows;
    ioctl(fd, TIOCSWINSZ, &ws);
}

JNIEXPORT jint JNICALL
Java_today_honkai_lgd_PtyBridge_readFd(JNIEnv *env, jclass cls, jint fd, jbyteArray jbuf) {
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
Java_today_honkai_lgd_PtyBridge_writeFd(JNIEnv *env, jclass cls, jint fd, jbyteArray jbuf, jint len) {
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
Java_today_honkai_lgd_PtyBridge_closeFd(JNIEnv *env, jclass cls, jint fd) {
    (void)env; (void)cls;
    if (fd >= 0) close(fd);
}

JNIEXPORT void JNICALL
Java_today_honkai_lgd_PtyBridge_killGroup(JNIEnv *env, jclass cls, jint pid, jboolean reap) {
    (void)env; (void)cls;
    if (pid <= 0) return;
    kill(-pid, SIGTERM);
    usleep(50000);
    kill(-pid, SIGKILL);
    if (reap == JNI_TRUE) {
        int status = 0;
        while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    }
}

JNIEXPORT jint JNICALL
Java_today_honkai_lgd_PtyBridge_waitPid(JNIEnv *env, jclass cls, jint pid) {
    (void)env; (void)cls;
    if (pid <= 0) return -1;
    int status = 0;
    pid_t r;
    do {
        r = waitpid(pid, &status, 0);
    } while (r < 0 && errno == EINTR);
    if (r < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}
