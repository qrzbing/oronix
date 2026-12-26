/*
 * Host unit tests for app/jni/pty/ptybridge.c (-DPTYBRIDGE_HOST_TEST):
 * - read_vk_icd() validation, trimming, O_NOFOLLOW, regular-file & length bounds
 * - read_xwayland_display(), format_pulse_server(), has_session_bus()
 * - path_matches_any() / add_prefixes() boundary, colon, (deleted), symlink canonicalization
 * - pre-fork child_env_set/unset/dedup and build_child_envp() override/unset semantics
 */
#define _GNU_SOURCE
#include <assert.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

extern char **environ;

struct child_env;
void pty_test_set_pulse_port(int port);
void pty_test_format_pulse_server(char out[32], char **binds, int nbinds);
int pty_test_has_session_bus(char **binds, int nbinds);
int pty_test_has_wl_dmabuf(char **binds, int nbinds);
int pty_test_has_usb_sdl_hid(char **binds, int nbinds);
void pty_test_read_xwayland_display(char out[16], char **binds, int nbinds);
void pty_test_read_vk_icd(char out[1024], const char *rootfs);
int pty_test_has_custom_vk_icd_marker(const char *rootfs);
void pty_test_resolve_spawn_vk_icd(char out[1024], const char *rootfs, char **binds, int nbinds);
struct child_env *pty_test_env_new(void);
int pty_test_env_set(struct child_env *e, const char *key, const char *val, int overwrite);
void pty_test_env_unset(struct child_env *e, const char *key);
int pty_test_env_push_raw(struct child_env *e, const char *raw);
char *const *pty_test_env_items(const struct child_env *e, size_t *out_len);
void pty_test_env_free(struct child_env *e);
char **pty_test_build_child_envp(const char *pulse_server, int has_bus,
                                 const char *xdisplay, const char *vk_icd);
char **pty_test_build_child_envp_usb(const char *pulse_server, int has_bus,
                                     const char *xdisplay, const char *vk_icd,
                                     int has_sdl_hid_libusb);
void pty_test_free_child_envp(char **envp);
int pty_test_path_matches_one(const char *path, const char *prefix, int allow_colon, int cmdline);
int pty_test_path_matches_pair(const char *path, const char *raw_root, const char *raw_rt, int cmdline);
ssize_t pty_test_recv_unix_fds(int sock_fd, uint8_t *buf, size_t len,
                               int *out_fds, int max_fds, int *out_nfds);
size_t pty_test_format_exec_error(char *buf, size_t cap, int err);
int pty_test_is_valid_sysprop_key(const char *key);
int pty_test_listen_unix_seqpacket(const char *socket_path);
int pty_test_create_wake_pipe(int out_fds[2]);
int pty_test_accept_unix_client(int listen_fd, int cancel_read_fd);
int pty_test_recv_unix_packet(int client_fd, uint8_t *buf, size_t len, int timeout_ms);
int pty_test_send_unix_packet_with_fd(int client_fd, const uint8_t *buf, size_t len,
                                      int fd_to_send, int timeout_ms);
int pty_test_send_unix_packet_nowait(int client_fd, const uint8_t *buf, size_t len);
char **pty_test_build_janux_argv(const char *janux, const char *rootfs, const char *shell,
                                 const char *cmd, char *const *binds, int nbinds,
                                 int fake_root, const char *user);
void pty_test_free_child_argv(char **argv);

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

    /* Dynamic wl-dmabuf gating & explicit vk-icd-custom marker in resolve_spawn_vk_icd() */
    char rtdir[PATH_MAX], dmabuf[PATH_MAX], dmabuf_target[PATH_MAX], custom_marker[PATH_MAX], bind_str[PATH_MAX + 32];
    fmt_str(rtdir, sizeof(rtdir), tmp, "/rt_vk");
    fmt_str(dmabuf, sizeof(dmabuf), rtdir, "/wl-dmabuf");
    fmt_str(dmabuf_target, sizeof(dmabuf_target), rtdir, "/wl-dmabuf-target");
    fmt_str(custom_marker, sizeof(custom_marker), dir, "/vk-icd-custom");
    mkdir_p(rtdir);
    fmt_str(bind_str, sizeof(bind_str), rtdir, ":/run/user/0");
    char *binds_with_rt[2] = { "/tmp/other:/mnt/other", bind_str };
    char *binds_no_rt[1] = { "/tmp/other:/mnt/other" };

    snprintf(buf, sizeof(buf), "%s\n", valid);
    write_file_bytes(file, buf, strlen(buf));

    /* Managed ICD (no vk-icd-custom) + no wl-dmabuf -> suppressed */
    assert(pty_test_has_wl_dmabuf(binds_with_rt, 2) == 0);
    assert(pty_test_has_wl_dmabuf(binds_no_rt, 1) == 0);
    assert(pty_test_has_custom_vk_icd_marker(rootfs) == 0);
    assert(pty_test_has_custom_vk_icd_marker(NULL) == 0);
    assert(pty_test_has_custom_vk_icd_marker("relative/rootfs") == 0);
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_with_rt, 2);
    assert(out[0] == '\0');
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_no_rt, 1);
    assert(out[0] == '\0');

    /* Managed ICD + symlink/dir wl-dmabuf -> rejected */
    write_file_bytes(dmabuf_target, "1\n", 2);
    assert(symlink(dmabuf_target, dmabuf) == 0);
    assert(pty_test_has_wl_dmabuf(binds_with_rt, 2) == 0);
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_with_rt, 2);
    assert(out[0] == '\0');
    unlink(dmabuf);
    unlink(dmabuf_target);
    assert(mkdir(dmabuf, 0700) == 0);
    assert(pty_test_has_wl_dmabuf(binds_with_rt, 2) == 0);
    rmdir(dmabuf);

    /* Managed ICD + regular wl-dmabuf -> exported (including alongside :ro /run/oronix/gpu bind) */
    write_file_bytes(dmabuf, "1\n", 2);
    char *binds_with_ro_gpu[3] = {
        "/data/user/0/today.honkai.oronix/files/gpu-guest:/run/oronix/gpu:ro",
        "/tmp/other:/mnt/other",
        bind_str
    };
    assert(pty_test_has_wl_dmabuf(binds_with_rt, 2) == 1);
    assert(pty_test_has_wl_dmabuf(binds_with_ro_gpu, 3) == 1);
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_with_rt, 2);
    assert(strcmp(out, valid) == 0);
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_with_ro_gpu, 3);
    assert(strcmp(out, valid) == 0);
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_no_rt, 1);
    assert(out[0] == '\0');
    unlink(dmabuf);

    /* Explicit custom ICD (vk-icd-custom regular file) -> exported even without wl-dmabuf or rt bind */
    write_file_bytes(custom_marker, "1\n", 2);
    assert(pty_test_has_custom_vk_icd_marker(rootfs) == 1);
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_with_rt, 2);
    assert(strcmp(out, valid) == 0);
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_no_rt, 1);
    assert(strcmp(out, valid) == 0);

    /* Custom marker symlink or dir rejected when wl-dmabuf absent */
    unlink(custom_marker);
    assert(symlink(file, custom_marker) == 0);
    assert(pty_test_has_custom_vk_icd_marker(rootfs) == 0);
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_with_rt, 2);
    assert(out[0] == '\0');
    unlink(custom_marker);
    assert(mkdir(custom_marker, 0700) == 0);
    assert(pty_test_has_custom_vk_icd_marker(rootfs) == 0);
    rmdir(custom_marker);

    /* Custom marker + malformed vk-icd -> still rejected by read_vk_icd validation */
    write_file_bytes(custom_marker, "1\n", 2);
    write_file_bytes(file, "relative.json\n", 14);
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_with_rt, 2);
    assert(out[0] == '\0');
    unlink(custom_marker);

    /* Managed software Lavapipe / swrast ICDs -> exported even when wl-dmabuf is absent */
    const char *lvp = "/run/opengl-driver/share/vulkan/icd.d/lvp_icd.aarch64.json";
    snprintf(buf, sizeof(buf), "%s\n", lvp);
    write_file_bytes(file, buf, strlen(buf));
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_with_rt, 2);
    assert(strcmp(out, lvp) == 0);
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_no_rt, 1);
    assert(strcmp(out, lvp) == 0);

    const char *sw_multi = "/run/opengl-driver/share/vulkan/icd.d/LVP_icd.json:/usr/share/vulkan/icd.d/swrast_icd.json";
    snprintf(buf, sizeof(buf), "%s\n", sw_multi);
    write_file_bytes(file, buf, strlen(buf));
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_with_rt, 2);
    assert(strcmp(out, sw_multi) == 0);

    /* Mixed hardware + software ICD without wl-dmabuf -> still suppressed */
    char mixed[512];
    snprintf(mixed, sizeof(mixed), "%s:%s\n", valid, lvp);
    write_file_bytes(file, mixed, strlen(mixed));
    pty_test_resolve_spawn_vk_icd(out, rootfs, binds_with_rt, 2);
    assert(out[0] == '\0');

    unlink(file);
    rmdir(rtdir);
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

    /* has_usb_sdl_hid: regular file only (rejects symlink, dir, absent, no rt bind) */
    char sdl_hid[PATH_MAX], sdl_hid_target[PATH_MAX];
    fmt_str(sdl_hid, sizeof(sdl_hid), rtdir, "/usb-sdl-hid");
    fmt_str(sdl_hid_target, sizeof(sdl_hid_target), rtdir, "/usb-sdl-hid-target");
    assert(pty_test_has_usb_sdl_hid(binds_with_rt, 2) == 0);
    assert(pty_test_has_usb_sdl_hid(binds_no_rt, 1) == 0);

    write_file_bytes(sdl_hid_target, "1\n", 2);
    assert(symlink(sdl_hid_target, sdl_hid) == 0);
    assert(pty_test_has_usb_sdl_hid(binds_with_rt, 2) == 0);
    unlink(sdl_hid);
    unlink(sdl_hid_target);

    assert(mkdir(sdl_hid, 0700) == 0);
    assert(pty_test_has_usb_sdl_hid(binds_with_rt, 2) == 0);
    rmdir(sdl_hid);

    write_file_bytes(sdl_hid, "1\n", 2);
    assert(pty_test_has_usb_sdl_hid(binds_with_rt, 2) == 1);
    assert(pty_test_has_usb_sdl_hid(binds_no_rt, 1) == 0);
    unlink(sdl_hid);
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
    assert(strcmp(find_env_val(envp, "GTK_A11Y", &cnt), "none") == 0 && cnt == 1);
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

    /* Case D: overwrite=0 preserves explicit pre-existing APPIMAGE_EXTRACT_AND_RUN=0 and GTK_A11Y */
    char *override_env[] = {
        "PATH=/usr/bin:/bin",
        "APPIMAGE_EXTRACT_AND_RUN=0",
        "GTK_A11Y=atspi",
        NULL,
    };
    environ = override_env;
    envp = pty_test_build_child_envp("", 1, "", "");
    assert(envp != NULL);
    assert(strcmp(find_env_val(envp, "APPIMAGE_EXTRACT_AND_RUN", &cnt), "0") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "GTK_A11Y", &cnt), "atspi") == 0 && cnt == 1);
    assert(strcmp(find_env_val(envp, "NO_AT_BRIDGE", &cnt), "1") == 0 && cnt == 1);
    pty_test_free_child_envp(envp);

    /* Case E: usb-sdl-hid marker toggles SDL_HINT_HIDAPI_LIBUSB=1 vs 0 while preserving overwrite=0 */
    char *clean_env[] = { "PATH=/usr/bin:/bin", NULL };
    environ = clean_env;
    envp = pty_test_build_child_envp_usb("", 0, "", "", 0);
    assert(envp != NULL);
    assert(strcmp(find_env_val(envp, "SDL_HINT_HIDAPI_LIBUSB", &cnt), "0") == 0 && cnt == 1);
    pty_test_free_child_envp(envp);

    envp = pty_test_build_child_envp_usb("", 0, "", "", 1);
    assert(envp != NULL);
    assert(strcmp(find_env_val(envp, "SDL_HINT_HIDAPI_LIBUSB", &cnt), "1") == 0 && cnt == 1);
    pty_test_free_child_envp(envp);

    char *preset_sdl_env[] = { "PATH=/usr/bin:/bin", "SDL_HINT_HIDAPI_LIBUSB=0", NULL };
    environ = preset_sdl_env;
    envp = pty_test_build_child_envp_usb("", 0, "", "", 1);
    assert(envp != NULL);
    assert(strcmp(find_env_val(envp, "SDL_HINT_HIDAPI_LIBUSB", &cnt), "0") == 0 && cnt == 1);
    pty_test_free_child_envp(envp);

    environ = saved_environ;
}

static int count_open_fds(void) {
    DIR *d = opendir("/proc/self/fd");
    assert(d != NULL);
    int n = 0;
    struct dirent *ent;
    while ((ent = readdir(d)) != NULL) {
        if (ent->d_name[0] >= '0' && ent->d_name[0] <= '9') n++;
    }
    closedir(d);
    return n;
}

static void send_unix_fds(int sock_fd, const void *data, size_t len, const int *fds, int nfds) {
    struct iovec iov = { .iov_base = (void *)data, .iov_len = len };
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;

    union {
        char buf[CMSG_SPACE(16 * sizeof(int))];
        struct cmsghdr align;
    } ctrl;
    if (nfds > 0) {
        memset(&ctrl, 0, sizeof(ctrl));
        msg.msg_control = ctrl.buf;
        msg.msg_controllen = CMSG_SPACE((size_t)nfds * sizeof(int));
        struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
        cm->cmsg_level = SOL_SOCKET;
        cm->cmsg_type = SCM_RIGHTS;
        cm->cmsg_len = CMSG_LEN((size_t)nfds * sizeof(int));
        memcpy(CMSG_DATA(cm), fds, (size_t)nfds * sizeof(int));
    }
    ssize_t w = sendmsg(sock_fd, &msg, 0);
    assert(w == (ssize_t)len);
}

/* ---- Test 5: recv_unix_fds() SCM_RIGHTS + MSG_CMSG_CLOEXEC + leak guards ---- */
static void test_recv_unix_fds(void) {
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);

    uint8_t buf[64];
    int rx_fds[16];
    int nfds = -1;

    /* Invalid arguments */
    errno = 0;
    assert(pty_test_recv_unix_fds(-1, buf, sizeof(buf), rx_fds, 16, &nfds) == -1 && errno == EINVAL && nfds == 0);
    errno = 0;
    assert(pty_test_recv_unix_fds(sv[1], NULL, 8, rx_fds, 16, &nfds) == -1 && errno == EINVAL && nfds == 0);
    errno = 0;
    assert(pty_test_recv_unix_fds(sv[1], buf, 0, rx_fds, 16, &nfds) == -1 && errno == EINVAL && nfds == 0);

    /* Plain payload without ancillary FDs */
    send_unix_fds(sv[0], "hello", 5, NULL, 0);
    ssize_t n = pty_test_recv_unix_fds(sv[1], buf, sizeof(buf), rx_fds, 16, &nfds);
    assert(n == 5 && memcmp(buf, "hello", 5) == 0 && nfds == 0);

    /* Single FD with MSG_CMSG_CLOEXEC verification */
    int p1[2];
    assert(pipe2(p1, O_CLOEXEC) == 0);
    assert(write(p1[1], "PDF!", 4) == 4);
    send_unix_fds(sv[0], "OPEN", 4, &p1[0], 1);
    n = pty_test_recv_unix_fds(sv[1], buf, sizeof(buf), rx_fds, 16, &nfds);
    assert(n == 4 && memcmp(buf, "OPEN", 4) == 0 && nfds == 1);
    assert(rx_fds[0] >= 0 && rx_fds[0] != p1[0]);
    int fl = fcntl(rx_fds[0], F_GETFD);
    assert(fl >= 0 && (fl & FD_CLOEXEC) != 0);
    char peek[8];
    assert(read(rx_fds[0], peek, 4) == 4 && memcmp(peek, "PDF!", 4) == 0);
    close(rx_fds[0]);
    close(p1[0]);
    close(p1[1]);

    /* Multi-FD transfer preserves order and sets FD_CLOEXEC on all */
    int pa[2], pb[2], pc[2];
    assert(pipe2(pa, O_CLOEXEC) == 0 && pipe2(pb, O_CLOEXEC) == 0 && pipe2(pc, O_CLOEXEC) == 0);
    assert(write(pa[1], "A", 1) == 1 && write(pb[1], "B", 1) == 1 && write(pc[1], "C", 1) == 1);
    int send3[3] = { pa[0], pb[0], pc[0] };
    send_unix_fds(sv[0], "3FD", 3, send3, 3);
    n = pty_test_recv_unix_fds(sv[1], buf, sizeof(buf), rx_fds, 16, &nfds);
    assert(n == 3 && memcmp(buf, "3FD", 3) == 0 && nfds == 3);
    const char expected[3] = { 'A', 'B', 'C' };
    for (int i = 0; i < 3; i++) {
        int f = fcntl(rx_fds[i], F_GETFD);
        assert(f >= 0 && (f & FD_CLOEXEC) != 0);
        char c = 0;
        assert(read(rx_fds[i], &c, 1) == 1 && c == expected[i]);
        close(rx_fds[i]);
    }
    close(pa[0]); close(pa[1]);
    close(pb[0]); close(pb[1]);
    close(pc[0]); close(pc[1]);

    /* Overflow (max_fds < received): returns -1/EMSGSIZE and leaks zero FDs */
    int fd_before = count_open_fds();
    assert(pipe2(pa, O_CLOEXEC) == 0 && pipe2(pb, O_CLOEXEC) == 0);
    int send2[2] = { pa[0], pb[0] };
    send_unix_fds(sv[0], "OV", 2, send2, 2);
    errno = 0;
    n = pty_test_recv_unix_fds(sv[1], buf, sizeof(buf), rx_fds, 1, &nfds);
    assert(n == -1 && errno == EMSGSIZE && nfds == 0);
    close(pa[0]); close(pa[1]);
    close(pb[0]); close(pb[1]);
    assert(count_open_fds() == fd_before);

    /* Discard mode (out_fds == NULL): closes stray FD and leaks zero FDs */
    assert(pipe2(pa, O_CLOEXEC) == 0);
    send_unix_fds(sv[0], "NOFD", 4, &pa[0], 1);
    n = pty_test_recv_unix_fds(sv[1], buf, sizeof(buf), NULL, 0, &nfds);
    assert(n == 4 && memcmp(buf, "NOFD", 4) == 0 && nfds == 0);
    close(pa[0]); close(pa[1]);
    assert(count_open_fds() == fd_before);

    /* Clean EOF */
    assert(shutdown(sv[0], SHUT_WR) == 0);
    n = pty_test_recv_unix_fds(sv[1], buf, sizeof(buf), rx_fds, 16, &nfds);
    assert(n == 0 && nfds == 0);

    close(sv[0]);
    close(sv[1]);
}

/* ---- Test 6: format_exec_error() async-signal-safe execve errno formatting ---- */
static void test_format_exec_error(void) {
    char buf[128];
    char expect[128];

    size_t n = pty_test_format_exec_error(buf, sizeof(buf) - 1, ENOEXEC);
    buf[n] = '\0';
    snprintf(expect, sizeof(expect), "ptybridge: execve libjanux.so failed (errno=%d, ENOEXEC)\n", ENOEXEC);
    assert(strcmp(buf, expect) == 0);

    n = pty_test_format_exec_error(buf, sizeof(buf) - 1, ENOENT);
    buf[n] = '\0';
    snprintf(expect, sizeof(expect), "ptybridge: execve libjanux.so failed (errno=%d, ENOENT)\n", ENOENT);
    assert(strcmp(buf, expect) == 0);

    n = pty_test_format_exec_error(buf, sizeof(buf) - 1, EACCES);
    buf[n] = '\0';
    snprintf(expect, sizeof(expect), "ptybridge: execve libjanux.so failed (errno=%d, EACCES)\n", EACCES);
    assert(strcmp(buf, expect) == 0);

    n = pty_test_format_exec_error(buf, sizeof(buf) - 1, 999);
    buf[n] = '\0';
    assert(strcmp(buf, "ptybridge: execve libjanux.so failed (errno=999)\n") == 0);

    n = pty_test_format_exec_error(buf, sizeof(buf) - 1, 0);
    buf[n] = '\0';
    assert(strcmp(buf, "ptybridge: execve libjanux.so failed (errno=0)\n") == 0);

    /* Truncation & NULL/zero-cap safety */
    assert(pty_test_format_exec_error(NULL, 32, ENOEXEC) == 0);
    assert(pty_test_format_exec_error(buf, 0, ENOEXEC) == 0);
    memset(buf, 'Z', sizeof(buf));
    n = pty_test_format_exec_error(buf, 10, ENOEXEC);
    assert(n == 10 && memcmp(buf, "ptybridge:", 10) == 0 && buf[10] == 'Z');
}

/* ---- Test 7: is_valid_sysprop_key() validation ---- */
static void test_is_valid_sysprop_key(void) {
    assert(pty_test_is_valid_sysprop_key("persist.sys.fflag.override.settings_enable_monitor_phantom_procs") == 1);
    assert(pty_test_is_valid_sysprop_key("ro.build.version.oneui") == 1);
    assert(pty_test_is_valid_sysprop_key(NULL) == 0);
    assert(pty_test_is_valid_sysprop_key("") == 0);
    assert(pty_test_is_valid_sysprop_key("persist.sys.with space") == 0);
    assert(pty_test_is_valid_sysprop_key("persist.sys.\nline") == 0);
    assert(pty_test_is_valid_sysprop_key("persist.sys.\x7f" "del") == 0);

    char max_ok[257];
    memset(max_ok, 'a', 256);
    max_ok[256] = '\0';
    assert(pty_test_is_valid_sysprop_key(max_ok) == 1);

    char too_long[258];
    memset(too_long, 'a', 257);
    too_long[257] = '\0';
    assert(pty_test_is_valid_sysprop_key(too_long) == 0);
}

static int64_t monotonic_ms(void) {
    struct timespec ts;
    assert(clock_gettime(CLOCK_MONOTONIC, &ts) == 0);
    return (int64_t)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

static int connect_seqpacket_path(const char *path) {
    int cfd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    assert(cfd >= 0);
    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    size_t len = strlen(path);
    int dfd = -1;
    socklen_t slen = 0;
    if (len < sizeof(un.sun_path)) {
        memcpy(un.sun_path, path, len + 1);
        slen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + len + 1);
    } else {
        const char *slash = strrchr(path, '/');
        assert(slash != NULL && slash[1] != '\0');
        char dir[PATH_MAX];
        size_t dlen = (size_t)(slash - path);
        memcpy(dir, path, dlen);
        dir[dlen] = '\0';
        dfd = open(dir, O_PATH | O_DIRECTORY | O_CLOEXEC);
        assert(dfd >= 0);
        int pn = snprintf(un.sun_path, sizeof(un.sun_path), "/proc/self/fd/%d/%s", dfd, slash + 1);
        assert(pn > 0 && (size_t)pn < sizeof(un.sun_path));
        slen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + (size_t)pn + 1);
    }
    int r = connect(cfd, (struct sockaddr *)&un, slen);
    if (dfd >= 0) close(dfd);
    assert(r == 0);
    return cfd;
}

/* ---- Test 8: Generic Unix SOCK_SEQPACKET + SCM_RIGHTS server helpers ---- */
static void test_unix_seqpacket_helpers(const char *tmp) {
    int fds_start = count_open_fds();

    /* Invalid paths rejected cleanly */
    assert(pty_test_listen_unix_seqpacket(NULL) == -EINVAL);
    assert(pty_test_listen_unix_seqpacket("") == -EINVAL);
    assert(pty_test_listen_unix_seqpacket("/tmp/trailing/") == -EINVAL);
    char missing_path[PATH_MAX];
    fmt_str(missing_path, sizeof(missing_path), tmp, "/no_such_dir/ctl");
    assert(pty_test_listen_unix_seqpacket(missing_path) == -ENOENT);

    /* Short path listen + stale file unlink + chmod 0600 + SOCK_SEQPACKET + FD_CLOEXEC */
    char short_sock[PATH_MAX];
    fmt_str(short_sock, sizeof(short_sock), tmp, "/seq_ctl");
    write_file_bytes(short_sock, "stale", 5);
    int lfd = pty_test_listen_unix_seqpacket(short_sock);
    assert(lfd >= 0);
    int lfl = fcntl(lfd, F_GETFD);
    assert(lfl >= 0 && (lfl & FD_CLOEXEC) != 0);
    int stype = 0;
    socklen_t stlen = sizeof(stype);
    assert(getsockopt(lfd, SOL_SOCKET, SO_TYPE, &stype, &stlen) == 0 && stype == SOCK_SEQPACKET);
    struct stat st;
    assert(lstat(short_sock, &st) == 0 && S_ISSOCK(st.st_mode) && (st.st_mode & 0777) == 0600);

    /* create_wake_pipe: non-blocking + CLOEXEC */
    int wake[2] = { -1, -1 };
    assert(pty_test_create_wake_pipe(NULL) == -EINVAL);
    assert(pty_test_create_wake_pipe(wake) == 0);
    assert(wake[0] >= 0 && wake[1] >= 0);
    assert((fcntl(wake[0], F_GETFD) & FD_CLOEXEC) != 0);
    assert((fcntl(wake[1], F_GETFD) & FD_CLOEXEC) != 0);
    assert((fcntl(wake[0], F_GETFL) & O_NONBLOCK) != 0);
    assert((fcntl(wake[1], F_GETFL) & O_NONBLOCK) != 0);

    /* accept_unix_client invalid listen fd */
    assert(pty_test_accept_unix_client(-1, wake[0]) == -1);

    /* accept_unix_client blocking wakeup via wake pipe from forked child */
    pid_t wp = fork();
    assert(wp >= 0);
    if (wp == 0) {
        usleep(30000);
        char b = 1;
        ssize_t w = write(wake[1], &b, 1);
        (void)w;
        _exit(0);
    }
    int64_t t0 = monotonic_ms();
    assert(pty_test_accept_unix_client(lfd, wake[0]) == -2);
    int64_t dt = monotonic_ms() - t0;
    assert(dt >= 15 && dt < 2000);
    int wst = 0;
    assert(waitpid(wp, &wst, 0) == wp && WIFEXITED(wst) && WEXITSTATUS(wst) == 0);
    /* Drain wake byte so pipe is quiet again */
    char drain = 0;
    assert(read(wake[0], &drain, 1) == 1);

    /* accept_unix_client POLLHUP when wake write end closed */
    int wake2[2] = { -1, -1 };
    assert(pty_test_create_wake_pipe(wake2) == 0);
    close(wake2[1]);
    assert(pty_test_accept_unix_client(lfd, wake2[0]) == -2);
    close(wake2[0]);

    /* End-to-end connect, accept (SOCK_CLOEXEC), recv_unix_packet, send_unix_packet_with_fd */
    int cfd = connect_seqpacket_path(short_sock);
    int sfd = pty_test_accept_unix_client(lfd, wake[0]);
    assert(sfd >= 0);
    assert((fcntl(sfd, F_GETFD) & FD_CLOEXEC) != 0);

    /* Invalid arguments on recv_unix_packet & send_unix_packet_with_fd */
    uint8_t rbuf[64];
    assert(pty_test_recv_unix_packet(-1, rbuf, sizeof(rbuf), 100) == -1);
    assert(pty_test_recv_unix_packet(sfd, NULL, 16, 100) == -1);
    assert(pty_test_recv_unix_packet(sfd, rbuf, 0, 100) == -1);
    assert(pty_test_send_unix_packet_with_fd(-1, (const uint8_t *)"x", 1, -1, 100) == -EINVAL);
    assert(pty_test_send_unix_packet_with_fd(sfd, NULL, 1, -1, 100) == -EINVAL);
    assert(pty_test_send_unix_packet_with_fd(sfd, (const uint8_t *)"x", 0, -1, 100) == -EINVAL);

    /* Plain packet without FD */
    const uint8_t msg1[] = "REQ_USB_OPEN";
    assert(pty_test_send_unix_packet_with_fd(cfd, msg1, sizeof(msg1) - 1, -1, 500) == (int)(sizeof(msg1) - 1));
    int n = pty_test_recv_unix_packet(sfd, rbuf, sizeof(rbuf), 500);
    assert(n == (int)(sizeof(msg1) - 1) && memcmp(rbuf, msg1, (size_t)n) == 0);

    /* Truncation detection via MSG_TRUNC -> -2 */
    const uint8_t big_msg[32] = "0123456789ABCDEF0123456789ABCDEF";
    assert(pty_test_send_unix_packet_with_fd(cfd, big_msg, sizeof(big_msg), -1, 500) == (int)sizeof(big_msg));
    assert(pty_test_recv_unix_packet(sfd, rbuf, 16, 500) == -2);

    /* Timeout detection (timeoutMs=1 clamped to 100ms) -> -2 */
    t0 = monotonic_ms();
    assert(pty_test_recv_unix_packet(sfd, rbuf, sizeof(rbuf), 1) == -2);
    dt = monotonic_ms() - t0;
    assert(dt >= 80 && dt < 2000);

    /* SCM_RIGHTS FD passing from server to client */
    int pfd[2];
    assert(pipe2(pfd, O_CLOEXEC) == 0);
    assert(write(pfd[1], "USB_FD_OK", 9) == 9);
    const uint8_t resp_hdr[] = "RESP_OK_WITH_FD!";
    assert(pty_test_send_unix_packet_with_fd(sfd, resp_hdr, sizeof(resp_hdr) - 1, pfd[0], 500) ==
           (int)(sizeof(resp_hdr) - 1));
    /* Sender's FD remains valid until sender closes it */
    assert(fcntl(pfd[0], F_GETFD) >= 0);

    int rx_fds[4] = { -1, -1, -1, -1 };
    int rx_nfds = 0;
    ssize_t rn = pty_test_recv_unix_fds(cfd, rbuf, sizeof(rbuf), rx_fds, 4, &rx_nfds);
    assert(rn == (ssize_t)(sizeof(resp_hdr) - 1) && memcmp(rbuf, resp_hdr, (size_t)rn) == 0);
    assert(rx_nfds == 1 && rx_fds[0] >= 0 && rx_fds[0] != pfd[0]);
    assert((fcntl(rx_fds[0], F_GETFD) & FD_CLOEXEC) != 0);
    char pdata[16] = {0};
    assert(read(rx_fds[0], pdata, 9) == 9 && memcmp(pdata, "USB_FD_OK", 9) == 0);
    close(rx_fds[0]);
    close(pfd[0]);
    close(pfd[1]);

    /* Clean EOF returns 0; send to closed peer fails with negative errno without SIGPIPE */
    close(cfd);
    assert(pty_test_recv_unix_packet(sfd, rbuf, sizeof(rbuf), 500) == 0);
    int sres = pty_test_send_unix_packet_with_fd(sfd, msg1, 4, -1, 500);
    assert(sres == -EPIPE || sres == -ECONNRESET);
    close(sfd);
    close(lfd);
    unlink(short_sock);

    /* Long path (>108 bytes) listen + chmod 0600 + connect + accept + packet exchange */
    char long_dir[PATH_MAX], long_sock[PATH_MAX];
    snprintf(long_dir, sizeof(long_dir),
             "%s/long_a_12345678901234567890/long_b_12345678901234567890/"
             "long_c_12345678901234567890/long_d_12345678901234567890", tmp);
    mkdir_p(long_dir);
    fmt_str(long_sock, sizeof(long_sock), long_dir, "/ctl");
    assert(strlen(long_sock) > sizeof(((struct sockaddr_un *)0)->sun_path));

    int llfd = pty_test_listen_unix_seqpacket(long_sock);
    assert(llfd >= 0);
    assert(lstat(long_sock, &st) == 0 && S_ISSOCK(st.st_mode) && (st.st_mode & 0777) == 0600);

    int lcfd = connect_seqpacket_path(long_sock);
    int lsfd = pty_test_accept_unix_client(llfd, wake[0]);
    assert(lsfd >= 0);
    assert(pty_test_send_unix_packet_with_fd(lcfd, (const uint8_t *)"LONG_OK", 7, -1, 500) == 7);
    n = pty_test_recv_unix_packet(lsfd, rbuf, sizeof(rbuf), 500);
    assert(n == 7 && memcmp(rbuf, "LONG_OK", 7) == 0);

    close(lcfd);
    close(lsfd);
    close(llfd);
    unlink(long_sock);
    /* Remove nested long_dir leaves best-effort */
    for (int i = 0; i < 4; i++) {
        (void)rmdir(long_dir);
        char *sl = strrchr(long_dir, '/');
        if (!sl) break;
        *sl = '\0';
    }

    close(wake[0]);
    close(wake[1]);
    assert(count_open_fds() == fds_start);
}

/* ---- Test 9: send_unix_packet_nowait() non-blocking EAGAIN + EPIPE without SIGPIPE ---- */
static void test_send_unix_packet_nowait(void) {
    int fds_start = count_open_fds();
    int sv[2] = { -1, -1 };
    assert(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) == 0);

    /* Invalid arguments */
    const uint8_t sample[] = "add@/devices/virtual/usb/1-2";
    assert(pty_test_send_unix_packet_nowait(-1, sample, sizeof(sample)) == -EINVAL);
    assert(pty_test_send_unix_packet_nowait(sv[0], NULL, sizeof(sample)) == -EINVAL);
    assert(pty_test_send_unix_packet_nowait(sv[0], sample, 0) == -EINVAL);

    /* Normal datagram delivery */
    assert(pty_test_send_unix_packet_nowait(sv[0], sample, sizeof(sample)) == (int)sizeof(sample));
    uint8_t rbuf[64] = {0};
    ssize_t rn = recv(sv[1], rbuf, sizeof(rbuf), MSG_DONTWAIT);
    assert(rn == (ssize_t)sizeof(sample) && memcmp(rbuf, sample, sizeof(sample)) == 0);

    /* Saturate socket buffer with unread packets: must return -EAGAIN/-EWOULDBLOCK immediately */
    int small_buf = 4096;
    (void)setsockopt(sv[0], SOL_SOCKET, SO_SNDBUF, &small_buf, sizeof(small_buf));
    (void)setsockopt(sv[1], SOL_SOCKET, SO_RCVBUF, &small_buf, sizeof(small_buf));
    uint8_t chunk[1024];
    memset(chunk, 'U', sizeof(chunk));
    int hit_eagain = 0;
    int64_t t0 = monotonic_ms();
    for (int i = 0; i < 4096; i++) {
        int r = pty_test_send_unix_packet_nowait(sv[0], chunk, sizeof(chunk));
        if (r == -EAGAIN || r == -EWOULDBLOCK) {
            hit_eagain = 1;
            break;
        }
        assert(r == (int)sizeof(chunk));
    }
    int64_t dt = monotonic_ms() - t0;
    assert(hit_eagain == 1 && dt < 1000);

    /* Peer close returns -EPIPE / -ECONNRESET cleanly without raising SIGPIPE */
    close(sv[1]);
    int perr = pty_test_send_unix_packet_nowait(sv[0], sample, sizeof(sample));
    assert(perr == -EPIPE || perr == -ECONNRESET);

    close(sv[0]);
    assert(count_open_fds() == fds_start);
}

static int argv_has_flag(char *const *argv, const char *flag) {
    for (size_t i = 0; argv && argv[i]; i++) {
        if (strcmp(argv[i], "--") == 0) break;
        if (strcmp(argv[i], flag) == 0) return 1;
    }
    return 0;
}

static int argv_count_pair(char *const *argv, const char *flag, const char *val) {
    int cnt = 0;
    for (size_t i = 0; argv && argv[i]; i++) {
        if (strcmp(argv[i], "--") == 0) break;
        if (strcmp(argv[i], flag) == 0 && argv[i + 1] && strcmp(argv[i + 1], val) == 0) {
            cnt++;
            i++;
        }
    }
    return cnt;
}

static int argv_count_flag(char *const *argv, const char *flag) {
    int cnt = 0;
    for (size_t i = 0; argv && argv[i]; i++) {
        if (strcmp(argv[i], "--") == 0) break;
        if (strcmp(argv[i], flag) == 0) {
            cnt++;
            if (argv[i + 1]) i++;
        }
    }
    return cnt;
}

/* ---- Test 10: build_janux_argv() --ro-root & -w whitelist policy ---- */
static void test_build_janux_argv(void) {
    /* NULL required inputs return NULL */
    assert(pty_test_build_janux_argv(NULL, "/r", "/bin/sh", "id", NULL, 0, 1, NULL) == NULL);
    assert(pty_test_build_janux_argv("/j", NULL, "/bin/sh", "id", NULL, 0, 1, NULL) == NULL);
    assert(pty_test_build_janux_argv("/j", "/r", NULL, "id", NULL, 0, 1, NULL) == NULL);

    char *sample_binds[] = {
        "/data/nix:/nix",
        "/data/rt:/run/user/0",
        "/data/vinput:/dev/input",
        "/data/vusb:/dev/bus/usb",
        "/data/syschar:/sys/dev/char",
        "/data/sysusb:/sys/bus/usb/devices",
        "/data/udev:/run/udev/data",
        "/data/etc_ov:/etc/custom",
        "/data/usr_ov:/usr/local",
        "/data/root_ov:/root/.ssh",
        "/storage/emulated/0:/mnt/sdcard",
        "/data/usb-storage:/mnt/usb",
        "/storage:/mnt/.android-storage",
        "/data/ssh:/home/office/.ssh",
        "/data/tmp_sub:/tmp/sub",
        "/storage/emulated/0/Work:/work",
        "/storage/emulated/0/Work2:/work/",
        "/storage/emulated/0:/sdcard/",
        "/storage/emulated/0/App:/opt/myproj",
        "/storage/emulated/0/Shared:/home/shared",
        "/data/bad1:/",
        "/data/bad2:relative",
        "/data/bad3:/work/../etc",
        "/data/bad4:/work/.",
    };
    int n_sample = (int)(sizeof(sample_binds) / sizeof(sample_binds[0]));

    /* Case A: fake_root=1 -> NO --no-fake-root, NO --ro-root, NO -w; all -b preserved */
    char **argv = pty_test_build_janux_argv("/lib/libjanux.so", "/data/rootfs", "/bin/sh",
                                            "echo ok", sample_binds, n_sample, 1, "office");
    assert(argv != NULL);
    assert(strcmp(argv[0], "/lib/libjanux.so") == 0);
    assert(argv_has_flag(argv, "--no-fake-root") == 0);
    assert(argv_has_flag(argv, "--ro-root") == 0);
    assert(argv_count_flag(argv, "-w") == 0);
    assert(argv_count_flag(argv, "-b") == n_sample);
    size_t argc = 0;
    while (argv[argc]) argc++;
    assert(argc >= 5);
    assert(strcmp(argv[argc - 5], "--") == 0);
    assert(strcmp(argv[argc - 4], "/data/rootfs") == 0);
    assert(strcmp(argv[argc - 3], "/bin/sh") == 0);
    assert(strcmp(argv[argc - 2], "-lc") == 0);
    assert(strcmp(argv[argc - 1], "echo ok") == 0);
    pty_test_free_child_argv(argv);

    /* Case B: fake_root=0, user="office" -> --no-fake-root --user office --ro-root + base & custom -w */
    argv = pty_test_build_janux_argv("/lib/libjanux.so", "/data/rootfs", "/bin/bash",
                                     "wps", sample_binds, n_sample, 0, "office");
    assert(argv != NULL);
    assert(argv_has_flag(argv, "--no-fake-root") == 1);
    assert(argv_count_pair(argv, "--user", "office") == 1);
    assert(argv_has_flag(argv, "--ro-root") == 1);

    /* Base writable paths present exactly once */
    assert(argv_count_pair(argv, "-w", "/tmp") == 1);
    assert(argv_count_pair(argv, "-w", "/var/tmp") == 1);
    assert(argv_count_pair(argv, "-w", "/run/user/0") == 1);
    assert(argv_count_pair(argv, "-w", "/home/office") == 1);
    assert(argv_count_pair(argv, "-w", "/mnt") == 1);

    /* Custom user binds normalized, deduplicated, and whitelisted */
    assert(argv_count_pair(argv, "-w", "/work") == 1);
    assert(argv_count_pair(argv, "-w", "/sdcard") == 1);
    assert(argv_count_pair(argv, "-w", "/opt/myproj") == 1);
    assert(argv_count_pair(argv, "-w", "/home/shared") == 1);

    /* System, /nix, device, /root, already-covered, and malformed binds MUST NOT appear in -w */
    assert(argv_count_pair(argv, "-w", "/nix") == 0);
    assert(argv_count_pair(argv, "-w", "/dev/input") == 0);
    assert(argv_count_pair(argv, "-w", "/dev/bus/usb") == 0);
    assert(argv_count_pair(argv, "-w", "/sys/dev/char") == 0);
    assert(argv_count_pair(argv, "-w", "/sys/bus/usb/devices") == 0);
    assert(argv_count_pair(argv, "-w", "/run/udev/data") == 0);
    assert(argv_count_pair(argv, "-w", "/etc/custom") == 0);
    assert(argv_count_pair(argv, "-w", "/usr/local") == 0);
    assert(argv_count_pair(argv, "-w", "/root") == 0);
    assert(argv_count_pair(argv, "-w", "/root/.ssh") == 0);
    assert(argv_count_pair(argv, "-w", "/mnt/sdcard") == 0);
    assert(argv_count_pair(argv, "-w", "/mnt/usb") == 0);
    assert(argv_count_pair(argv, "-w", "/mnt/.android-storage") == 0);
    assert(argv_count_pair(argv, "-w", "/home/office/.ssh") == 0);
    assert(argv_count_pair(argv, "-w", "/tmp/sub") == 0);
    assert(argv_count_pair(argv, "-w", "/") == 0);
    assert(argv_count_pair(argv, "-w", "relative") == 0);
    assert(argv_count_pair(argv, "-w", "/work/../etc") == 0);
    assert(argv_count_pair(argv, "-w", "/work/.") == 0);
    assert(argv_count_flag(argv, "-w") == 5 + 4);
    assert(argv_count_flag(argv, "-b") == n_sample);
    pty_test_free_child_argv(argv);

    /* Case C: fake_root=0, user=NULL, cmd=NULL (interactive login shell) -> base -w uses /root and ends with -l */
    argv = pty_test_build_janux_argv("/lib/libjanux.so", "/data/rootfs", "/bin/sh",
                                     NULL, NULL, 0, 0, NULL);
    assert(argv != NULL);
    assert(argv_has_flag(argv, "--no-fake-root") == 1);
    assert(argv_has_flag(argv, "--user") == 0);
    assert(argv_has_flag(argv, "--ro-root") == 1);
    assert(argv_count_pair(argv, "-w", "/root") == 1);
    assert(argv_count_flag(argv, "-w") == 5);
    argc = 0;
    while (argv[argc]) argc++;
    assert(argc >= 4 && strcmp(argv[argc - 4], "--") == 0 && strcmp(argv[argc - 1], "-l") == 0);
    pty_test_free_child_argv(argv);

    /* Case D: MAX_BINDS (128) unique custom binds caps -w at 128 without overflow and preserves all 128 -b */
    char *many_binds[128];
    char many_buf[128][64];
    for (int i = 0; i < 128; i++) {
        snprintf(many_buf[i], sizeof(many_buf[i]), "/host/d%d:/custom/d%d", i, i);
        many_binds[i] = many_buf[i];
    }
    argv = pty_test_build_janux_argv("/lib/libjanux.so", "/data/rootfs", "/bin/sh",
                                     "true", many_binds, 128, 0, "alice");
    assert(argv != NULL);
    assert(argv_count_flag(argv, "-w") == 128);
    assert(argv_count_flag(argv, "-b") == 128);
    pty_test_free_child_argv(argv);

    /* Case E: :ro / :rw bind suffix handling under non-root --ro-root mode */
    char *opt_binds[] = {
        "/data/gpu-guest:/run/oronix/gpu:ro",
        "/data/custom:/work:ro",
        "/data/custom2:/work_slash/:ro",
        "/data/custom3:/opt/rw_dir:rw",
        "/data/custom4:/opt/rw_dir/:rw",
        "/data/custom5:/etc/protected:rw",
        "/data/custom6:/opt/bad_opt:bad",
        "/data/custom7:/opt/empty_opt:",
    };
    int n_opt = (int)(sizeof(opt_binds) / sizeof(opt_binds[0]));
    argv = pty_test_build_janux_argv("/lib/libjanux.so", "/data/rootfs", "/bin/sh",
                                     "vulkaninfo", opt_binds, n_opt, 0, "alice");
    assert(argv != NULL);
    /* Every -b spec is passed verbatim to janux */
    assert(argv_count_flag(argv, "-b") == n_opt);
    assert(argv_count_pair(argv, "-b", "/data/gpu-guest:/run/oronix/gpu:ro") == 1);
    assert(argv_count_pair(argv, "-b", "/data/custom:/work:ro") == 1);
    assert(argv_count_pair(argv, "-b", "/data/custom3:/opt/rw_dir:rw") == 1);
    /* :ro and invalid options MUST NEVER appear in -w (even for custom user paths like /work) */
    assert(argv_count_pair(argv, "-w", "/run/oronix/gpu") == 0);
    assert(argv_count_pair(argv, "-w", "/run/oronix/gpu:ro") == 0);
    assert(argv_count_pair(argv, "-w", "/work") == 0);
    assert(argv_count_pair(argv, "-w", "/work:ro") == 0);
    assert(argv_count_pair(argv, "-w", "/work_slash") == 0);
    assert(argv_count_pair(argv, "-w", "/etc/protected") == 0);
    assert(argv_count_pair(argv, "-w", "/opt/bad_opt") == 0);
    assert(argv_count_pair(argv, "-w", "/opt/empty_opt") == 0);
    /* Explicit :rw custom bind strips :rw cleanly and deduplicates trailing slash */
    assert(argv_count_pair(argv, "-w", "/opt/rw_dir") == 1);
    assert(argv_count_pair(argv, "-w", "/opt/rw_dir:rw") == 0);
    assert(argv_count_flag(argv, "-w") == 5 + 1);
    pty_test_free_child_argv(argv);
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

    test_recv_unix_fds();
    g_tests_passed++;
    printf("  PASS: test_recv_unix_fds\n");

    test_format_exec_error();
    g_tests_passed++;
    printf("  PASS: test_format_exec_error\n");

    test_is_valid_sysprop_key();
    g_tests_passed++;
    printf("  PASS: test_is_valid_sysprop_key\n");

    test_unix_seqpacket_helpers(tmp);
    g_tests_passed++;
    printf("  PASS: test_unix_seqpacket_helpers\n");

    test_send_unix_packet_nowait();
    g_tests_passed++;
    printf("  PASS: test_send_unix_packet_nowait\n");

    test_build_janux_argv();
    g_tests_passed++;
    printf("  PASS: test_build_janux_argv\n");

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
