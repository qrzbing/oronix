/*
 * Host unit tests for app/jni/pty/ptybridge.c (-DPTYBRIDGE_HOST_TEST):
 * - read_vk_icd() validation, trimming, O_NOFOLLOW, regular-file & length bounds
 * - read_xwayland_display(), format_pulse_server(), has_session_bus()
 * - path_matches_any() / add_prefixes() boundary, colon, (deleted), symlink canonicalization
 * - pre-fork child_env_set/unset/dedup and build_child_envp() override/unset semantics
 */
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

extern char **environ;

struct child_env;
void pty_test_set_pulse_port(int port);
void pty_test_format_pulse_server(char out[32], char **binds, int nbinds);
int pty_test_has_session_bus(char **binds, int nbinds);
void pty_test_read_xwayland_display(char out[16], char **binds, int nbinds);
void pty_test_read_vk_icd(char out[1024], const char *rootfs);
struct child_env *pty_test_env_new(void);
int pty_test_env_set(struct child_env *e, const char *key, const char *val, int overwrite);
void pty_test_env_unset(struct child_env *e, const char *key);
int pty_test_env_push_raw(struct child_env *e, const char *raw);
char *const *pty_test_env_items(const struct child_env *e, size_t *out_len);
void pty_test_env_free(struct child_env *e);
char **pty_test_build_child_envp(const char *pulse_server, int has_bus,
                                 const char *xdisplay, const char *vk_icd);
void pty_test_free_child_envp(char **envp);
int pty_test_path_matches_one(const char *path, const char *prefix, int allow_colon, int cmdline);
int pty_test_path_matches_pair(const char *path, const char *raw_root, const char *raw_rt, int cmdline);

static int g_tests_passed;

static void write_file_bytes(const char *path, const void *data, size_t len) {
    unlink(path);
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    assert(fd >= 0);
    size_t off = 0;
    while (off < len) {
        ssize_t w = write(fd, (const char *)data + off, len - off);
        assert(w > 0);
        off += (size_t)w;
    }
    close(fd);
}

static void fmt_str(char *dst, size_t sz, const char *a, const char *b) {
    int n = snprintf(dst, sz, "%s%s", a, b);
    assert(n >= 0 && (size_t)n < sz);
}

static void mkdir_p(const char *path) {
    char tmp[PATH_MAX];
    snprintf(tmp, sizeof(tmp), "%s", path);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') {
            *p = '\0';
            (void)mkdir(tmp, 0700);
            *p = '/';
        }
    }
    (void)mkdir(tmp, 0700);
}

static const char *find_env_val(char *const *envp, const char *key, int *out_count) {
    size_t klen = strlen(key);
    const char *first = NULL;
    int count = 0;
    for (size_t i = 0; envp && envp[i]; i++) {
        if (strncmp(envp[i], key, klen) == 0 && envp[i][klen] == '=') {
            if (!first) first = envp[i] + klen + 1;
            count++;
        }
    }
    if (out_count) *out_count = count;
    return first;
}

/* ---- Test 1: read_vk_icd() ---- */
static void test_read_vk_icd(const char *tmp) {
    char rootfs[PATH_MAX], dir[PATH_MAX], file[PATH_MAX], target[PATH_MAX];
    fmt_str(rootfs, sizeof(rootfs), tmp, "/rootfs");
    fmt_str(dir, sizeof(dir), rootfs, "/etc/oronix");
    fmt_str(file, sizeof(file), dir, "/vk-icd");
    fmt_str(target, sizeof(target), dir, "/vk-icd-target");
    mkdir_p(dir);

    char out[1024];

    /* Missing file / invalid rootfs */
    out[0] = 'X';
    pty_test_read_vk_icd(out, NULL);
    assert(out[0] == '\0');
    pty_test_read_vk_icd(out, "relative/path");
    assert(out[0] == '\0');
    pty_test_read_vk_icd(out, rootfs);
    assert(out[0] == '\0');

    /* Valid JSON path with trailing LF and CRLF trimming */
    const char *valid = "/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json";
    char buf[1200];
    snprintf(buf, sizeof(buf), "%s\r\n", valid);
    write_file_bytes(file, buf, strlen(buf));
    pty_test_read_vk_icd(out, rootfs);
    assert(strcmp(out, valid) == 0);

    /* Multiple trailing newlines trimmed cleanly */
    snprintf(buf, sizeof(buf), "%s\n\n", valid);
    write_file_bytes(file, buf, strlen(buf));
    pty_test_read_vk_icd(out, rootfs);
    assert(strcmp(out, valid) == 0);

    /* Reject relative path inside file */
    write_file_bytes(file, "freedreno_icd.json\n", 19);
    pty_test_read_vk_icd(out, rootfs);
    assert(out[0] == '\0');

    /* Reject whitespace / control chars / non-ASCII DEL */
    write_file_bytes(file, "/run/icd with space.json\n", 25);
    pty_test_read_vk_icd(out, rootfs);
    assert(out[0] == '\0');
    write_file_bytes(file, "/run/icd\t.json\n", 15);
    pty_test_read_vk_icd(out, rootfs);
    assert(out[0] == '\0');
    write_file_bytes(file, "/run/a\nb\n", 9);
    pty_test_read_vk_icd(out, rootfs);
    assert(out[0] == '\0');
    write_file_bytes(file, "/run/\x7f.json\n", 12);
    pty_test_read_vk_icd(out, rootfs);
    assert(out[0] == '\0');

    /* Reject empty / newline-only file */
    write_file_bytes(file, "", 0);
    pty_test_read_vk_icd(out, rootfs);
    assert(out[0] == '\0');
    write_file_bytes(file, "\r\n", 2);
    pty_test_read_vk_icd(out, rootfs);
    assert(out[0] == '\0');

    /* Boundary lengths: 1023 bytes + '\n' OK; 1024 bytes or >=1025 bytes rejected */
    memset(buf, 'a', 1025);
    buf[0] = '/';
    buf[1023] = '\n';
    write_file_bytes(file, buf, 1024);
    pty_test_read_vk_icd(out, rootfs);
    assert(strlen(out) == 1023 && out[0] == '/' && out[1022] == 'a');

    buf[1023] = 'a';
    write_file_bytes(file, buf, 1024); /* 1024 chars without newline -> n >= 1024 rejected */
    pty_test_read_vk_icd(out, rootfs);
    assert(out[0] == '\0');

    write_file_bytes(file, buf, 1025); /* oversized -> n == sizeof(buf) rejected */
    pty_test_read_vk_icd(out, rootfs);
    assert(out[0] == '\0');

    /* Reject symlink (O_NOFOLLOW) */
    write_file_bytes(target, valid, strlen(valid));
    unlink(file);
    assert(symlink(target, file) == 0);
    pty_test_read_vk_icd(out, rootfs);
    assert(out[0] == '\0');
    unlink(file);
    unlink(target);

    /* Reject directory (!S_ISREG) */
    assert(mkdir(file, 0700) == 0);
    pty_test_read_vk_icd(out, rootfs);
    assert(out[0] == '\0');
    rmdir(file);
}

/* ---- Test 2: read_xwayland_display(), format_pulse_server(), has_session_bus() ---- */
static void test_runtime_dir_helpers(const char *tmp) {
    char rtdir[PATH_MAX], xfile[PATH_MAX], xtarget[PATH_MAX], bus_path[PATH_MAX], bind_str[PATH_MAX + 32];
    fmt_str(rtdir, sizeof(rtdir), tmp, "/rt0");
    fmt_str(xfile, sizeof(xfile), rtdir, "/xwayland-display");
    fmt_str(xtarget, sizeof(xtarget), rtdir, "/xwayland-target");
    fmt_str(bus_path, sizeof(bus_path), rtdir, "/bus");
    mkdir_p(rtdir);
    fmt_str(bind_str, sizeof(bind_str), rtdir, ":/run/user/0");

    char *binds_with_rt[2] = { "/tmp/other:/mnt/other", bind_str };
    char *binds_no_rt[1] = { "/tmp/other:/mnt/other" };

    /* read_xwayland_display */
    char disp[16];
    pty_test_read_xwayland_display(disp, binds_no_rt, 1);
    assert(disp[0] == '\0');
    pty_test_read_xwayland_display(disp, binds_with_rt, 2);
    assert(disp[0] == '\0');

    write_file_bytes(xfile, ":0\n", 3);
    pty_test_read_xwayland_display(disp, binds_with_rt, 2);
    assert(strcmp(disp, ":0") == 0);

    write_file_bytes(xfile, ":42\r\n", 5);
    pty_test_read_xwayland_display(disp, binds_with_rt, 2);
    assert(strcmp(disp, ":42") == 0);

    write_file_bytes(xfile, ":9999", 5);
    pty_test_read_xwayland_display(disp, binds_with_rt, 2);
    assert(strcmp(disp, ":9999") == 0);

    /* Reject malformed displays */
    const char *bad_disps[] = { "0\n", ":\n", ":0a\n", ":0.0\n", ":-1\n", ":12345\n", " :0\n", "" };
    for (size_t i = 0; i < sizeof(bad_disps) / sizeof(bad_disps[0]); i++) {
        write_file_bytes(xfile, bad_disps[i], strlen(bad_disps[i]));
        pty_test_read_xwayland_display(disp, binds_with_rt, 2);
        assert(disp[0] == '\0');
    }

    /* Reject symlink (O_NOFOLLOW) */
    write_file_bytes(xtarget, ":7\n", 3);
    unlink(xfile);
    assert(symlink(xtarget, xfile) == 0);
    pty_test_read_xwayland_display(disp, binds_with_rt, 2);
    assert(disp[0] == '\0');
    unlink(xfile);
    unlink(xtarget);

    /* format_pulse_server */
    char psrv[32];
    pty_test_set_pulse_port(0);
    pty_test_format_pulse_server(psrv, binds_with_rt, 2);
    assert(psrv[0] == '\0');

    pty_test_set_pulse_port(4713);
    pty_test_format_pulse_server(psrv, binds_no_rt, 1);
    assert(psrv[0] == '\0');
    pty_test_format_pulse_server(psrv, binds_with_rt, 2);
    assert(strcmp(psrv, "tcp:127.0.0.1:4713") == 0);

    pty_test_set_pulse_port(70000); /* out of range -> cleared to 0 */
    pty_test_format_pulse_server(psrv, binds_with_rt, 2);
    assert(psrv[0] == '\0');

    /* has_session_bus: requires Unix domain socket, not regular file */
    assert(pty_test_has_session_bus(binds_with_rt, 2) == 0);
    write_file_bytes(bus_path, "not-a-sock", 10);
    assert(pty_test_has_session_bus(binds_with_rt, 2) == 0);
    unlink(bus_path);

    int sfd = socket(AF_UNIX, SOCK_STREAM, 0);
    assert(sfd >= 0);
    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    assert(strlen(bus_path) < sizeof(un.sun_path));
    strcpy(un.sun_path, bus_path);
    assert(bind(sfd, (struct sockaddr *)&un, sizeof(un)) == 0);
    assert(pty_test_has_session_bus(binds_with_rt, 2) == 1);
    assert(pty_test_has_session_bus(binds_no_rt, 1) == 0);
    close(sfd);
    unlink(bus_path);
}

/* ---- Test 3: path_matches_any() / prefix boundaries / symlinks ---- */
static void test_path_matches_any(const char *tmp) {
    /* Exact prefix and directory boundary */
    assert(pty_test_path_matches_one("/tmp/foo", "/tmp/foo", 0, 0) == 1);
    assert(pty_test_path_matches_one("/tmp/foo/", "/tmp/foo", 0, 0) == 1);
    assert(pty_test_path_matches_one("/tmp/foo/bin/bash", "/tmp/foo", 0, 0) == 1);

    /* Sibling prefix MUST NOT match */
    assert(pty_test_path_matches_one("/tmp/foobar", "/tmp/foo", 0, 0) == 0);
    assert(pty_test_path_matches_one("/tmp/foo2/bin/sh", "/tmp/foo", 0, 0) == 0);
    assert(pty_test_path_matches_one("/tmp/fo", "/tmp/foo", 0, 0) == 0);

    /* Trailing slash normalization */
    assert(pty_test_path_matches_one("/tmp/foo", "/tmp/foo///", 0, 0) == 1);
    assert(pty_test_path_matches_one("/tmp/foo/bar", "/tmp/foo///", 0, 0) == 1);
    assert(pty_test_path_matches_one("/tmp/foobar", "/tmp/foo///", 0, 0) == 0);

    /* Root "/" or relative prefix MUST NEVER match anything */
    assert(pty_test_path_matches_one("/tmp/foo", "/", 0, 0) == 0);
    assert(pty_test_path_matches_one("/tmp/foo", "///", 0, 0) == 0);
    assert(pty_test_path_matches_one("tmp/foo/bar", "tmp/foo", 0, 0) == 0);

    /* Colon boundary only allowed when allow_colon=1 && cmdline=1 (bind-mount args in /proc/pid/cmdline) */
    assert(pty_test_path_matches_one("/tmp/rt:/run/user/0", "/tmp/rt", 1, 1) == 1);
    assert(pty_test_path_matches_one("/tmp/rt:/run/user/0", "/tmp/rt", 0, 1) == 0);
    assert(pty_test_path_matches_one("/tmp/rt:/run/user/0", "/tmp/rt", 1, 0) == 0);

    /* " (deleted)" suffix only allowed for non-cmdline (/proc/pid/maps, /proc/pid/fd) */
    assert(pty_test_path_matches_one("/tmp/foo (deleted)", "/tmp/foo", 0, 0) == 1);
    assert(pty_test_path_matches_one("/tmp/foo (deleted)", "/tmp/foo", 0, 1) == 0);
    assert(pty_test_path_matches_one("/tmp/foo (deleted)extra", "/tmp/foo", 0, 0) == 0);

    /* Symlink canonicalization via add_prefixes (matches both raw symlink path and realpath target) */
    char real_dir[PATH_MAX], link_dir[PATH_MAX], real_rt[PATH_MAX], probe[PATH_MAX];
    fmt_str(real_dir, sizeof(real_dir), tmp, "/real_inst");
    fmt_str(link_dir, sizeof(link_dir), tmp, "/link_inst");
    fmt_str(real_rt, sizeof(real_rt), tmp, "/rt_inst");
    mkdir_p(real_dir);
    mkdir_p(real_rt);
    unlink(link_dir);
    assert(symlink(real_dir, link_dir) == 0);

    fmt_str(probe, sizeof(probe), real_dir, "/usr/bin/sh");
    assert(pty_test_path_matches_pair(probe, link_dir, real_rt, 0) == 1);
    fmt_str(probe, sizeof(probe), link_dir, "/usr/bin/sh");
    assert(pty_test_path_matches_pair(probe, link_dir, real_rt, 1) == 1);
    fmt_str(probe, sizeof(probe), real_rt, ":/run/user/0");
    assert(pty_test_path_matches_pair(probe, link_dir, real_rt, 1) == 1);
    assert(pty_test_path_matches_pair(probe, link_dir, real_rt, 0) == 0);
    fmt_str(probe, sizeof(probe), real_dir, "_sibling/sh");
    assert(pty_test_path_matches_pair(probe, link_dir, real_rt, 0) == 0);

    unlink(link_dir);
}

/* ---- Test 4: Pre-fork envp[] builder (child_env_set/unset/dedup & build_child_envp) ---- */
static void test_child_env_and_builder(void) {
    struct child_env *e = pty_test_env_new();
    assert(e != NULL);

    /* Invalid keys/values rejected */
    assert(pty_test_env_set(e, NULL, "v", 1) == -1);
    assert(pty_test_env_set(e, "", "v", 1) == -1);
    assert(pty_test_env_set(e, "K", NULL, 1) == -1);

    /* Set, preserve (overwrite=0), override (overwrite=1), empty value, prefix boundary */
    assert(pty_test_env_set(e, "FOO", "1", 1) == 0);
    assert(pty_test_env_set(e, "FOOBAR", "2", 1) == 0);
    assert(pty_test_env_set(e, "FOO", "ignored", 0) == 0);
    size_t len = 0;
    char *const *items = pty_test_env_items(e, &len);
    assert(len == 2 && items[2] == NULL);
    int cnt = 0;
    assert(strcmp(find_env_val(items, "FOO", &cnt), "1") == 0 && cnt == 1);
    assert(strcmp(find_env_val(items, "FOOBAR", &cnt), "2") == 0 && cnt == 1);

    assert(pty_test_env_set(e, "FOO", "", 1) == 0);
    items = pty_test_env_items(e, &len);
    assert(strcmp(find_env_val(items, "FOO", &cnt), "") == 0 && cnt == 1);
    assert(strcmp(find_env_val(items, "FOOBAR", &cnt), "2") == 0 && cnt == 1);

    /* Deduplication when duplicate keys already exist */
    assert(pty_test_env_push_raw(e, "DUP=first") == 0);
    assert(pty_test_env_push_raw(e, "KEEP=yes") == 0);
    assert(pty_test_env_push_raw(e, "DUP=second") == 0);
    assert(pty_test_env_push_raw(e, "DUP=third") == 0);
    assert(pty_test_env_set(e, "DUP", "merged", 1) == 0);
    items = pty_test_env_items(e, &len);
    assert(items[len] == NULL);
    assert(strcmp(find_env_val(items, "DUP", &cnt), "merged") == 0 && cnt == 1);
    assert(strcmp(find_env_val(items, "KEEP", &cnt), "yes") == 0 && cnt == 1);

    /* Unset removes all matching duplicates and leaves similar-prefix keys intact */
    assert(pty_test_env_push_raw(e, "FOO=dup2") == 0);
    pty_test_env_unset(e, "FOO");
    pty_test_env_unset(e, "NO_SUCH_KEY");
    items = pty_test_env_items(e, &len);
    assert(items[len] == NULL);
    assert(find_env_val(items, "FOO", &cnt) == NULL && cnt == 0);
    assert(strcmp(find_env_val(items, "FOOBAR", &cnt), "2") == 0 && cnt == 1);

    /* Dynamic growth well past initial capacity */
    for (int i = 0; i < 80; i++) {
        char k[32], v[32];
        snprintf(k, sizeof(k), "GROW_KEY_%d", i);
        snprintf(v, sizeof(v), "val_%d", i);
        assert(pty_test_env_set(e, k, v, 1) == 0);
    }
    items = pty_test_env_items(e, &len);
    assert(items[len] == NULL);
    assert(strcmp(find_env_val(items, "GROW_KEY_0", &cnt), "val_0") == 0 && cnt == 1);
    assert(strcmp(find_env_val(items, "GROW_KEY_79", &cnt), "val_79") == 0 && cnt == 1);
    pty_test_env_free(e);

    /* build_child_envp() with controlled synthetic environ */
    char **saved_environ = environ;
    char *fake_env[] = {
        "PATH=/usr/bin:/bin",
        "TERM=dumb",
        "TERM=vt100",
        "DISPLAY=:99",
        "DBUS_SESSION_BUS_ADDRESS=unix:path=/old/bus",
        "VK_DRIVER_FILES=/old/icd.json",
        "VK_ICD_FILENAMES=/old/icd.json",
        "SDL_JOYSTICK_DISABLE_UDEV=custom0",
        NULL,
    };
    environ = fake_env;

    /* Case A: all optional bridges enabled */
    char **envp = pty_test_build_child_envp("tcp:127.0.0.1:4713", 1, ":3", "/run/opengl-driver/icd.json");
    assert(envp != NULL);
    assert(strcmp(find_env_val(envp, "PATH", &cnt), "/usr/bin:/bin") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "TERM", &cnt), "xterm-256color") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "XDG_RUNTIME_DIR", &cnt), "/run/user/0") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "WAYLAND_DISPLAY", &cnt), "wayland-0") == 0 && cnt == 1);
    /* overwrite=0 preserves pre-existing SDL_JOYSTICK_DISABLE_UDEV, sets missing SDL_HINT_HIDAPI_LIBUSB & APPIMAGE_EXTRACT_AND_RUN */
    assert(strcmp(find_env_val(envp, "SDL_JOYSTICK_DISABLE_UDEV", &cnt), "custom0") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "SDL_HINT_HIDAPI_LIBUSB", &cnt), "0") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "APPIMAGE_EXTRACT_AND_RUN", &cnt), "1") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "PULSE_SERVER", &cnt), "tcp:127.0.0.1:4713") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "PULSE_COOKIE", &cnt), "/run/user/0/pulse-cookie") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "ALSOFT_DRIVERS", &cnt), "pulse,null") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "DBUS_SESSION_BUS_ADDRESS", &cnt), "unix:path=/run/user/0/bus") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "NO_AT_BRIDGE", &cnt), "1") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "DISPLAY", &cnt), ":3") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "_JAVA_AWT_WM_NONREPARENTING", &cnt), "1") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "VK_DRIVER_FILES", &cnt), "/run/opengl-driver/icd.json") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "VK_ICD_FILENAMES", &cnt), "/run/opengl-driver/icd.json") == 0 && cnt == 1);
    pty_test_free_child_envp(envp);

    /* Case B: optional bridges disabled -> stale inherited DISPLAY / DBUS / VK_* are unset */
    envp = pty_test_build_child_envp("", 0, "", "");
    assert(envp != NULL);
    assert(find_env_val(envp, "PULSE_SERVER", &cnt) == NULL && cnt == 0);
    assert(find_env_val(envp, "DBUS_SESSION_BUS_ADDRESS", &cnt) == NULL && cnt == 0);
    assert(find_env_val(envp, "DISPLAY", &cnt) == NULL && cnt == 0);
    assert(find_env_val(envp, "VK_DRIVER_FILES", &cnt) == NULL && cnt == 0);
    assert(find_env_val(envp, "VK_ICD_FILENAMES", &cnt) == NULL && cnt == 0);
    assert(strcmp(find_env_val(envp, "TERM", &cnt), "xterm-256color") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "APPIMAGE_EXTRACT_AND_RUN", &cnt), "1") == 0 && cnt == 1);
    pty_test_free_child_envp(envp);

    /* Case C: NULL environ still builds a valid NULL-terminated envp */
    environ = NULL;
    envp = pty_test_build_child_envp(NULL, 0, NULL, NULL);
    assert(envp != NULL);
    assert(strcmp(find_env_val(envp, "WAYLAND_DISPLAY", &cnt), "wayland-0") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "SDL_JOYSTICK_DISABLE_UDEV", &cnt), "1") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "APPIMAGE_EXTRACT_AND_RUN", &cnt), "1") == 0 && cnt == 1);
    pty_test_free_child_envp(envp);

    /* Case D: overwrite=0 preserves explicit pre-existing APPIMAGE_EXTRACT_AND_RUN=0 */
    char *override_env[] = {
        "PATH=/usr/bin:/bin",
        "APPIMAGE_EXTRACT_AND_RUN=0",
        NULL,
    };
    environ = override_env;
    envp = pty_test_build_child_envp("", 0, "", "");
    assert(envp != NULL);
    assert(strcmp(find_env_val(envp, "APPIMAGE_EXTRACT_AND_RUN", &cnt), "0") == 0 && cnt == 1);
    pty_test_free_child_envp(envp);

    environ = saved_environ;
}

int main(void) {
    char tmpl[] = "/tmp/oronix_ptybridge_test_XXXXXX";
    char *tmp = mkdtemp(tmpl);
    assert(tmp != NULL);

    printf("Running ptybridge_test...\n");
    test_read_vk_icd(tmp);
    g_tests_passed++;
    printf("  PASS: test_read_vk_icd\n");

    test_runtime_dir_helpers(tmp);
    g_tests_passed++;
    printf("  PASS: test_runtime_dir_helpers\n");

    test_path_matches_any(tmp);
    g_tests_passed++;
    printf("  PASS: test_path_matches_any\n");

    test_child_env_and_builder();
    g_tests_passed++;
    printf("  PASS: test_child_env_and_builder\n");

    /* Best-effort cleanup of temp dirs */
    char cmd[PATH_MAX + 32];
    snprintf(cmd, sizeof(cmd), "%s/rootfs/etc/oronix", tmp);
    (void)rmdir(cmd);
    snprintf(cmd, sizeof(cmd), "%s/rootfs/etc", tmp);
    (void)rmdir(cmd);
    snprintf(cmd, sizeof(cmd), "%s/rootfs", tmp);
    (void)rmdir(cmd);
    snprintf(cmd, sizeof(cmd), "%s/rt0", tmp);
    (void)rmdir(cmd);
    snprintf(cmd, sizeof(cmd), "%s/real_inst", tmp);
    (void)rmdir(cmd);
    snprintf(cmd, sizeof(cmd), "%s/rt_inst", tmp);
    (void)rmdir(cmd);
    (void)rmdir(tmp);

    printf("ptybridge_test: %d/%d tests passed.\n", g_tests_passed, g_tests_passed);
    return 0;
}
