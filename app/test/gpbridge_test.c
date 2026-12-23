/*
 * Native host unit test suite for app/jni/gpbridge.c (-DGPBRIDGE_HOST_TEST).
 *
 * Verifies:
 *   1. sysfs / udev tree + inotify IN_CREATE / IN_DELETE ordering
 *   2. All EVIOC* ioctl handlers & bitmap/string/absinfo ABI exactness
 *   3. SOCK_SEQPACKET 1-event-per-packet delivery, sendFrame, clockid
 *   4. EVIOCSFF (id=-1 writeback, update, ENOSPC, ownership), EVIOCRMFF,
 *      O_RDONLY -> -EACCES, write(EV_FF) play/stop & GP_FF_GAIN scaling
 *   5. Strict linearizability: write(EV_FF) drained before EVIOCRMFF
 *   6. POLLHUP auto-stop rumble & auto-ungrab
 *   7. Multi-instance isolation & Neutralize on focus switch
 *   8. NeutralizeSlot & StopAllRumble
 *   9. Watchdog expiry (replay_length & 5000ms-style cap + renewal)
 *  10. EAGAIN -> SYN_DROPPED recovery
 */
#define _GNU_SOURCE
#include "jx_vinput_proto.h"

#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

/* Host-test exports from app/jni/gpbridge.c */
typedef void (*gp_rumble_cb_t)(int slot, int strong_mag, int weak_mag, int duration_ms, void *ud);
void gp_test_set_rumble_cb(gp_rumble_cb_t cb, void *ud);
void gp_test_set_watchdog_ms(uint64_t ms);
void gp_test_sync(void);
void gp_test_pause(void);
void gp_test_resume(void);
int  gp_start(void);
void gp_stop(void);
int  gp_register_instance(const char *inst_id, const char *vinput_dir);
void gp_unregister_instance(const char *inst_id);
void gp_set_focused_instance(const char *inst_id);
int  gp_add_device(int32_t android_dev_id, const char *name,
                   int32_t caps, int32_t flat_x, int32_t flat_y);
void gp_remove_device(int32_t slot);
void gp_send_button(int32_t slot, int32_t linux_code, int32_t value);
void gp_send_axis(int32_t slot, int32_t linux_abs_code, int32_t value);
void gp_send_sync(int32_t slot);
void gp_send_frame(int32_t slot, const int32_t *types, const int32_t *codes,
                   const int32_t *values, int32_t count);
void gp_neutralize_slot(int32_t slot);
void gp_stop_all_rumble(void);

/* ---- Mock rumble recorder ---- */

struct rumble_rec {
    int slot;
    int strong_mag;
    int weak_mag;
    int duration_ms;
    uint64_t ts_ms;
};

static pthread_mutex_t g_rec_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t  g_rec_cv = PTHREAD_COND_INITIALIZER;
static struct rumble_rec g_recs[256];
static int g_rec_count = 0;

static uint64_t test_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
}

static void mock_rumble_cb(int slot, int strong_mag, int weak_mag, int duration_ms, void *ud) {
    (void)ud;
    pthread_mutex_lock(&g_rec_lock);
    if (g_rec_count < 256) {
        g_recs[g_rec_count++] = (struct rumble_rec){
            slot, strong_mag, weak_mag, duration_ms, test_now_ms()
        };
    }
    pthread_cond_broadcast(&g_rec_cv);
    pthread_mutex_unlock(&g_rec_lock);
}

static void rumble_reset(void) {
    pthread_mutex_lock(&g_rec_lock);
    g_rec_count = 0;
    pthread_mutex_unlock(&g_rec_lock);
}

static int rumble_wait_count(int target, int timeout_ms) {
    struct timespec dl;
    clock_gettime(CLOCK_REALTIME, &dl);
    dl.tv_sec += timeout_ms / 1000;
    dl.tv_nsec += (long)(timeout_ms % 1000) * 1000000L;
    if (dl.tv_nsec >= 1000000000L) {
        dl.tv_sec++;
        dl.tv_nsec -= 1000000000L;
    }
    pthread_mutex_lock(&g_rec_lock);
    while (g_rec_count < target) {
        if (pthread_cond_timedwait(&g_rec_cv, &g_rec_lock, &dl) == ETIMEDOUT) break;
    }
    int c = g_rec_count;
    pthread_mutex_unlock(&g_rec_lock);
    return c;
}

/* ---- Socket & filesystem test helpers ---- */

static void make_temp_dir(char *buf, size_t sz) {
    snprintf(buf, sz, "/tmp/gpbridge_test_XXXXXX");
    assert(mkdtemp(buf) != NULL);
}

static void cleanup_dir_tree(const char *dir) {
    char cmd[512];
    snprintf(cmd, sizeof(cmd), "rm -rf '%s'", dir);
    int r = system(cmd);
    (void)r;
}

static void read_file_str(const char *path, char *buf, size_t sz) {
    int fd = open(path, O_RDONLY);
    assert(fd >= 0);
    ssize_t n = read(fd, buf, sz - 1);
    assert(n >= 0);
    buf[n] = '\0';
    close(fd);
}

static int connect_data_client(const char *vinput_dir, int slot, int writable, uint64_t cookie) {
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    assert(fd >= 0);

    if (cookie != 0) {
        struct sockaddr_un self_addr;
        memset(&self_addr, 0, sizeof(self_addr));
        self_addr.sun_family = AF_UNIX;
        self_addr.sun_path[0] = '\0';
        int n = snprintf(self_addr.sun_path + 1, sizeof(self_addr.sun_path) - 1,
                         "oxvd:e%d%c:%016llx", slot, writable ? 'w' : 'r',
                         (unsigned long long)cookie);
        assert(n > 0);
        socklen_t slen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + (size_t)n);
        assert(bind(fd, (struct sockaddr *)&self_addr, slen) == 0);
    }

    struct sockaddr_un srv;
    memset(&srv, 0, sizeof(srv));
    srv.sun_family = AF_UNIX;
    int m = snprintf(srv.sun_path, sizeof(srv.sun_path), "%s/e%d", vinput_dir, slot);
    assert(m > 0 && (size_t)m < sizeof(srv.sun_path));
    socklen_t srv_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + (size_t)m + 1);
    assert(connect(fd, (struct sockaddr *)&srv, srv_len) == 0);
    return fd;
}

static int connect_ctl_client(const char *vinput_dir) {
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    assert(fd >= 0);
    struct sockaddr_un srv;
    memset(&srv, 0, sizeof(srv));
    srv.sun_family = AF_UNIX;
    int m = snprintf(srv.sun_path, sizeof(srv.sun_path), "%s/ctl", vinput_dir);
    assert(m > 0 && (size_t)m < sizeof(srv.sun_path));
    socklen_t srv_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + (size_t)m + 1);
    assert(connect(fd, (struct sockaddr *)&srv, srv_len) == 0);
    return fd;
}

static void send_ctl_req(int ctl_fd, uint8_t dev_idx, uint64_t cookie, uint32_t cmd,
                         uint32_t flags, uint64_t raw_arg,
                         const void *in_buf, uint32_t in_len, uint32_t out_cap) {
    uint8_t tx[sizeof(struct gp_ctl_req) + GP_MAX_IOCTL_PAYLOAD];
    struct gp_ctl_req req;
    memset(&req, 0, sizeof(req));
    req.magic = GP_CTL_MAGIC;
    req.version = GP_PROTO_VER;
    req.kind = GP_KIND_EVDEV;
    req.dev_idx = dev_idx;
    req.cookie = cookie;
    req.cmd = cmd;
    req.in_len = in_len;
    req.out_cap = out_cap;
    req.flags = flags;
    req.raw_arg = raw_arg;
    memcpy(tx, &req, sizeof(req));
    if (in_len > 0 && in_buf) memcpy(tx + sizeof(req), in_buf, in_len);

    ssize_t sn = send(ctl_fd, tx, sizeof(req) + in_len, MSG_NOSIGNAL);
    assert(sn == (ssize_t)(sizeof(req) + in_len));
}

static struct gp_ctl_resp recv_ctl_resp(int ctl_fd, void *out_buf, uint32_t out_cap) {
    uint8_t rx[sizeof(struct gp_ctl_resp) + GP_MAX_IOCTL_PAYLOAD];
    struct pollfd pfd = { .fd = ctl_fd, .events = POLLIN };
    int pr = poll(&pfd, 1, 2000);
    assert(pr == 1 && (pfd.revents & POLLIN));

    ssize_t rn = recv(ctl_fd, rx, sizeof(rx), 0);
    assert(rn >= (ssize_t)sizeof(struct gp_ctl_resp));
    struct gp_ctl_resp resp;
    memcpy(&resp, rx, sizeof(resp));
    assert(resp.magic == GP_CTL_MAGIC);
    assert(rn == (ssize_t)(sizeof(resp) + resp.out_len));
    if (resp.out_len > 0 && out_buf) {
        assert(resp.out_len <= out_cap);
        memcpy(out_buf, rx + sizeof(resp), resp.out_len);
    }
    return resp;
}

static struct gp_ctl_resp do_ctl_rpc(int ctl_fd, uint8_t dev_idx, uint64_t cookie, uint32_t cmd,
                                     uint32_t flags, uint64_t raw_arg,
                                     const void *in_buf, uint32_t in_len,
                                     void *out_buf, uint32_t out_cap) {
    send_ctl_req(ctl_fd, dev_idx, cookie, cmd, flags, raw_arg, in_buf, in_len, out_cap);
    return recv_ctl_resp(ctl_fd, out_buf, out_cap);
}

static int recv_ev_timeout(int fd, struct gp_input_event *out, int timeout_ms) {
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    int pr = poll(&pfd, 1, timeout_ms);
    if (pr <= 0) return 0;
    ssize_t n = recv(fd, out, sizeof(*out), 0);
    if (n <= 0) return -1;
    assert(n == (ssize_t)sizeof(*out));
    return 1;
}

static int wait_inotify_event(int ifd, uint32_t want_mask, const char *want_name, int timeout_ms) {
    struct pollfd pfd = { .fd = ifd, .events = POLLIN };
    int pr = poll(&pfd, 1, timeout_ms);
    if (pr <= 0) return 0;
    uint8_t buf[1024] __attribute__((aligned(__alignof__(struct inotify_event))));
    ssize_t n = read(ifd, buf, sizeof(buf));
    if (n <= 0) return 0;
    ssize_t off = 0;
    while (off < n) {
        struct inotify_event *ie = (struct inotify_event *)(buf + off);
        if ((ie->mask & want_mask) && ie->len > 0 && strcmp(ie->name, want_name) == 0) {
            return 1;
        }
        off += (ssize_t)(sizeof(struct inotify_event) + ie->len);
    }
    return 0;
}

static int bit_is_set(const uint8_t *buf, size_t len, uint32_t bit) {
    size_t idx = bit >> 3U;
    assert(idx < len);
    return (buf[idx] & (uint8_t)(1U << (bit & 7U))) != 0;
}

/* ---- Test 1: sysfs / udev tree + inotify IN_CREATE / IN_DELETE ---- */
static void test_sysfs_udev_and_inotify_lifecycle(void) {
    char dir[128];
    make_temp_dir(dir, sizeof(dir));
    assert(gp_start() == 1);
    assert(gp_register_instance("inst1", dir) == 1);

    char dev_dir[256];
    snprintf(dev_dir, sizeof(dev_dir), "%s/dev", dir);
    int ifd = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    assert(ifd >= 0);
    assert(inotify_add_watch(ifd, dev_dir, IN_CREATE | IN_DELETE) >= 0);

    /* Add rumble-capable gamepad -> slot 0 */
    int slot0 = gp_add_device(101, "Xbox Wireless Controller", 1, 256, 512);
    assert(slot0 == 0);
    assert(wait_inotify_event(ifd, IN_CREATE, "event0", 1000) == 1);

    /* Idempotent re-add with same androidDevId returns same slot */
    assert(gp_add_device(101, "Xbox Wireless Controller", 1, 256, 512) == 0);

    /* Verify sysfs/udev files & symlinks */
    char p[320], content[512], linkbuf[256];
    snprintf(p, sizeof(p), "%s/sys-dev-input/input0/name", dir);
    read_file_str(p, content, sizeof(content));
    assert(strcmp(content, "Xbox Wireless Controller\n") == 0);

    snprintf(p, sizeof(p), "%s/sys-dev-input/input0/id/bustype", dir);
    read_file_str(p, content, sizeof(content));
    assert(strcmp(content, "0006\n") == 0);
    snprintf(p, sizeof(p), "%s/sys-dev-input/input0/id/vendor", dir);
    read_file_str(p, content, sizeof(content));
    assert(strcmp(content, "1d6b\n") == 0);
    snprintf(p, sizeof(p), "%s/sys-dev-input/input0/id/product", dir);
    read_file_str(p, content, sizeof(content));
    assert(strcmp(content, "045e\n") == 0);
    snprintf(p, sizeof(p), "%s/sys-dev-input/input0/id/version", dir);
    read_file_str(p, content, sizeof(content));
    assert(strcmp(content, "0100\n") == 0);

    snprintf(p, sizeof(p), "%s/sys-dev-input/input0/capabilities/ev", dir);
    read_file_str(p, content, sizeof(content));
    assert(strcmp(content, "20000b\n") == 0);
    snprintf(p, sizeof(p), "%s/sys-dev-input/input0/capabilities/abs", dir);
    read_file_str(p, content, sizeof(content));
    assert(strcmp(content, "3003f\n") == 0);
    snprintf(p, sizeof(p), "%s/sys-dev-input/input0/capabilities/ff", dir);
    read_file_str(p, content, sizeof(content));
    assert(strcmp(content, "100010000 0\n") == 0);

    snprintf(p, sizeof(p), "%s/sys-dev-input/input0/subsystem", dir);
    ssize_t rl = readlink(p, linkbuf, sizeof(linkbuf) - 1);
    assert(rl > 0); linkbuf[rl] = '\0';
    assert(strcmp(linkbuf, "../../../../class/input") == 0);

    snprintf(p, sizeof(p), "%s/sys-dev-input/input0/event0/uevent", dir);
    read_file_str(p, content, sizeof(content));
    assert(strcmp(content, "MAJOR=13\nMINOR=64\nDEVNAME=input/event0\n") == 0);

    snprintf(p, sizeof(p), "%s/sys-dev-input/input0/event0/device", dir);
    rl = readlink(p, linkbuf, sizeof(linkbuf) - 1);
    assert(rl > 0); linkbuf[rl] = '\0';
    assert(strcmp(linkbuf, "..") == 0);

    snprintf(p, sizeof(p), "%s/sys-dev-input/input0/event0/subsystem", dir);
    rl = readlink(p, linkbuf, sizeof(linkbuf) - 1);
    assert(rl > 0); linkbuf[rl] = '\0';
    assert(strcmp(linkbuf, "../../../../../class/input") == 0);

    snprintf(p, sizeof(p), "%s/sys-class-input/input0", dir);
    rl = readlink(p, linkbuf, sizeof(linkbuf) - 1);
    assert(rl > 0); linkbuf[rl] = '\0';
    assert(strcmp(linkbuf, "../../devices/virtual/input/input0") == 0);

    snprintf(p, sizeof(p), "%s/sys-class-input/event0", dir);
    rl = readlink(p, linkbuf, sizeof(linkbuf) - 1);
    assert(rl > 0); linkbuf[rl] = '\0';
    assert(strcmp(linkbuf, "../../devices/virtual/input/input0/event0") == 0);

    snprintf(p, sizeof(p), "%s/sys-dev-char/13:64", dir);
    rl = readlink(p, linkbuf, sizeof(linkbuf) - 1);
    assert(rl > 0); linkbuf[rl] = '\0';
    assert(strcmp(linkbuf, "../../devices/virtual/input/input0/event0") == 0);

    snprintf(p, sizeof(p), "%s/udev-data/c13:64", dir);
    read_file_str(p, content, sizeof(content));
    assert(strcmp(content, "E:ID_INPUT=1\nE:ID_INPUT_JOYSTICK=1\n") == 0);

    /* Non-rumble device in slot 1 */
    int slot1 = gp_add_device(102, "Simple Pad", 0, 0, 0);
    assert(slot1 == 1);
    assert(wait_inotify_event(ifd, IN_CREATE, "event1", 1000) == 1);
    snprintf(p, sizeof(p), "%s/sys-dev-input/input1/capabilities/ev", dir);
    read_file_str(p, content, sizeof(content));
    assert(strcmp(content, "b\n") == 0);
    snprintf(p, sizeof(p), "%s/sys-dev-input/input1/capabilities/ff", dir);
    read_file_str(p, content, sizeof(content));
    assert(strcmp(content, "0\n") == 0);

    /* Remove slot 0 -> triggers IN_DELETE & cleans all nodes */
    gp_remove_device(0);
    assert(wait_inotify_event(ifd, IN_DELETE, "event0", 1000) == 1);
    struct stat st;
    snprintf(p, sizeof(p), "%s/dev/event0", dir);       assert(lstat(p, &st) != 0);
    snprintf(p, sizeof(p), "%s/e0", dir);               assert(lstat(p, &st) != 0);
    snprintf(p, sizeof(p), "%s/udev-data/c13:64", dir); assert(lstat(p, &st) != 0);
    snprintf(p, sizeof(p), "%s/sys-dev-char/13:64", dir); assert(lstat(p, &st) != 0);
    snprintf(p, sizeof(p), "%s/sys-dev-input/input0", dir); assert(lstat(p, &st) != 0);

    close(ifd);
    gp_stop();
    cleanup_dir_tree(dir);
    printf("[PASS] test_sysfs_udev_and_inotify_lifecycle\n");
}

/* ---- Test 2: All EVIOC* ioctl handlers ---- */
static void test_all_evioc_ioctls(void) {
    char dir[128];
    make_temp_dir(dir, sizeof(dir));
    assert(gp_start() == 1);
    assert(gp_register_instance("inst1", dir) == 1);
    gp_set_focused_instance("inst1");
    int s0 = gp_add_device(201, "DualSense Pad", 1, 300, 400);
    int s1 = gp_add_device(202, "No-FF Pad", 0, 0, 0);
    assert(s0 == 0 && s1 == 1);

    int ctl = connect_ctl_client(dir);
    int data = connect_data_client(dir, 0, 1, 0x1111222233334444ULL);

    /* EVIOCGVERSION */
    int32_t ver = 0;
    struct gp_ctl_resp r = do_ctl_rpc(ctl, 0, 0x1111222233334444ULL, GP_EVIOCGVERSION, 0, 0, NULL, 0, &ver, 4);
    assert(r.ret == 0 && r.out_len == 4 && ver == (int32_t)GP_EV_VERSION);

    /* EVIOCGID */
    struct gp_input_id id;
    r = do_ctl_rpc(ctl, 0, 0, GP_EVIOCGID, 0, 0, NULL, 0, &id, sizeof(id));
    assert(r.ret == 0 && r.out_len == sizeof(id));
    assert(id.bustype == GP_BUS_VIRTUAL && id.vendor == GP_VIRTUAL_VENDOR &&
           id.product == GP_VIRTUAL_PRODUCT && id.version == GP_VIRTUAL_VERSION);

    /* EVIOCGNAME / GPHYS / GUNIQ (return byte len including NUL) */
    char sbuf[128];
    uint32_t cmd_gname = GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GNAME, sizeof(sbuf));
    r = do_ctl_rpc(ctl, 0, 0, cmd_gname, 0, 0, NULL, 0, sbuf, sizeof(sbuf));
    assert(r.ret == (int32_t)(strlen("DualSense Pad") + 1) && r.out_len == (uint32_t)r.ret);
    assert(strcmp(sbuf, "DualSense Pad") == 0);

    uint32_t cmd_gphys = GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GPHYS, sizeof(sbuf));
    r = do_ctl_rpc(ctl, 0, 0, cmd_gphys, 0, 0, NULL, 0, sbuf, sizeof(sbuf));
    assert(r.ret == (int32_t)(strlen("oronix/vinput0") + 1) && strcmp(sbuf, "oronix/vinput0") == 0);

    uint32_t cmd_guniq = GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GUNIQ, sizeof(sbuf));
    r = do_ctl_rpc(ctl, 0, 0, cmd_guniq, 0, 0, NULL, 0, sbuf, sizeof(sbuf));
    assert(r.ret == (int32_t)(strlen("oronix-gp-0") + 1) && strcmp(sbuf, "oronix-gp-0") == 0);

    /* EVIOCGPROP */
    uint8_t prop[8];
    memset(prop, 0xFF, sizeof(prop));
    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GPROP, 8), 0, 0, NULL, 0, prop, 8);
    assert(r.ret == 8 && prop[0] == 0 && prop[7] == 0);

    /* EVIOCGBIT(0 / EV_KEY / EV_ABS / EV_FF / EV_REL) */
    uint8_t evb[8] = {0};
    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GBIT_MIN + 0, 8), 0, 0, NULL, 0, evb, 8);
    assert(r.ret == 8);
    assert(bit_is_set(evb, 8, GP_EV_SYN) && bit_is_set(evb, 8, GP_EV_KEY) &&
           bit_is_set(evb, 8, GP_EV_ABS) && bit_is_set(evb, 8, GP_EV_FF));

    uint8_t keyb[96] = {0};
    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GBIT_MIN + GP_EV_KEY, 96), 0, 0, NULL, 0, keyb, 96);
    assert(r.ret == 96);
    assert(bit_is_set(keyb, 96, GP_BTN_SOUTH) && bit_is_set(keyb, 96, GP_BTN_EAST) &&
           bit_is_set(keyb, 96, GP_BTN_NORTH) && bit_is_set(keyb, 96, GP_BTN_WEST) &&
           bit_is_set(keyb, 96, GP_BTN_TL) && bit_is_set(keyb, 96, GP_BTN_TR) &&
           bit_is_set(keyb, 96, GP_BTN_TL2) && bit_is_set(keyb, 96, GP_BTN_TR2) &&
           bit_is_set(keyb, 96, GP_BTN_SELECT) && bit_is_set(keyb, 96, GP_BTN_START) &&
           bit_is_set(keyb, 96, GP_BTN_MODE) && bit_is_set(keyb, 96, GP_BTN_THUMBL) &&
           bit_is_set(keyb, 96, GP_BTN_THUMBR));

    uint8_t absb[8] = {0};
    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GBIT_MIN + GP_EV_ABS, 8), 0, 0, NULL, 0, absb, 8);
    assert(r.ret == 8);
    assert(bit_is_set(absb, 8, GP_ABS_X) && bit_is_set(absb, 8, GP_ABS_Y) &&
           bit_is_set(absb, 8, GP_ABS_Z) && bit_is_set(absb, 8, GP_ABS_RX) &&
           bit_is_set(absb, 8, GP_ABS_RY) && bit_is_set(absb, 8, GP_ABS_RZ) &&
           bit_is_set(absb, 8, GP_ABS_HAT0X) && bit_is_set(absb, 8, GP_ABS_HAT0Y));

    uint8_t ffb[16] = {0};
    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GBIT_MIN + GP_EV_FF, 16), 0, 0, NULL, 0, ffb, 16);
    assert(r.ret == 16 && bit_is_set(ffb, 16, GP_FF_RUMBLE) && bit_is_set(ffb, 16, GP_FF_GAIN));

    uint8_t relb[8];
    memset(relb, 0xAA, sizeof(relb));
    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GBIT_MIN + 0x02, 8), 0, 0, NULL, 0, relb, 8);
    assert(r.ret == 8 && relb[0] == 0);

    /* EVIOCGABS + live state via EVIOCGKEY / EVIOCGABS */
    gp_send_button(0, GP_BTN_NORTH, 1);
    gp_send_axis(0, GP_ABS_X, -12345);
    gp_send_sync(0);
    gp_test_sync();

    struct gp_input_absinfo ai;
    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GABS_MIN + GP_ABS_X, sizeof(ai)), 0, 0, NULL, 0, &ai, sizeof(ai));
    assert(r.ret == 0 && ai.minimum == -32768 && ai.maximum == 32767 && ai.flat == 300 && ai.value == -12345);

    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GABS_MIN + GP_ABS_Y, sizeof(ai)), 0, 0, NULL, 0, &ai, sizeof(ai));
    assert(r.ret == 0 && ai.flat == 400 && ai.value == 0);

    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GABS_MIN + GP_ABS_Z, sizeof(ai)), 0, 0, NULL, 0, &ai, sizeof(ai));
    assert(r.ret == 0 && ai.minimum == 0 && ai.maximum == 1023);

    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GABS_MIN + GP_ABS_HAT0X, sizeof(ai)), 0, 0, NULL, 0, &ai, sizeof(ai));
    assert(r.ret == 0 && ai.minimum == -1 && ai.maximum == 1);

    uint8_t cur_keys[96] = {0};
    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GKEY, 96), 0, 0, NULL, 0, cur_keys, 96);
    assert(r.ret == 96 && bit_is_set(cur_keys, 96, GP_BTN_NORTH) && !bit_is_set(cur_keys, 96, GP_BTN_SOUTH));

    /* EVIOCGLED / GSND / GSW */
    uint8_t z8[8];
    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GLED, 8), 0, 0, NULL, 0, z8, 8);
    assert(r.ret == 8 && z8[0] == 0);
    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GSND, 8), 0, 0, NULL, 0, z8, 8);
    assert(r.ret == 8 && z8[0] == 0);
    r = do_ctl_rpc(ctl, 0, 0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GSW, 8), 0, 0, NULL, 0, z8, 8);
    assert(r.ret == 8 && z8[0] == 0);

    /* EVIOCGEFFECTS: 16 for rumble slot 0, 0 for non-rumble slot 1 */
    int32_t neff = -1;
    r = do_ctl_rpc(ctl, 0, 0, GP_EVIOCGEFFECTS, 0, 0, NULL, 0, &neff, 4);
    assert(r.ret == 0 && neff == GP_MAX_EFFECTS);
    r = do_ctl_rpc(ctl, 1, 0, GP_EVIOCGEFFECTS, 0, 0, NULL, 0, &neff, 4);
    assert(r.ret == 0 && neff == 0);

    /* EVIOCSCLOCKID: valid vs invalid */
    int32_t clk_mono = CLOCK_MONOTONIC;
    r = do_ctl_rpc(ctl, 0, 0x1111222233334444ULL, GP_EVIOCSCLOCKID, 0, 0, &clk_mono, 4, NULL, 0);
    assert(r.ret == 0);
    int32_t clk_bad = 99999;
    r = do_ctl_rpc(ctl, 0, 0x1111222233334444ULL, GP_EVIOCSCLOCKID, 0, 0, &clk_bad, 4, NULL, 0);
    assert(r.ret == -EINVAL);

    /* Inactive slot returns -ENODEV */
    r = do_ctl_rpc(ctl, 5, 0, GP_EVIOCGVERSION, 0, 0, NULL, 0, &ver, 4);
    assert(r.ret == -ENODEV);

    close(data);
    close(ctl);
    gp_stop();
    cleanup_dir_tree(dir);
    printf("[PASS] test_all_evioc_ioctls\n");
}

/* ---- Test 3: SOCK_SEQPACKET delivery & sendFrame ---- */
static void test_seqpacket_events_and_send_frame(void) {
    char dir[128];
    make_temp_dir(dir, sizeof(dir));
    assert(gp_start() == 1);
    assert(gp_register_instance("inst1", dir) == 1);
    gp_set_focused_instance("inst1");
    assert(gp_add_device(301, "Frame Pad", 1, 100, 100) == 0);

    int data = connect_data_client(dir, 0, 1, 0x3333ULL);
    int ctl = connect_ctl_client(dir);
    int32_t clk_mono = CLOCK_MONOTONIC;
    assert(do_ctl_rpc(ctl, 0, 0x3333ULL, GP_EVIOCSCLOCKID, 0, 0, &clk_mono, 4, NULL, 0).ret == 0);

    int32_t types[4]  = { GP_EV_ABS, GP_EV_ABS, GP_EV_KEY, GP_EV_SYN };
    int32_t codes[4]  = { GP_ABS_X,  GP_ABS_Z,  GP_BTN_SOUTH, GP_SYN_REPORT };
    int32_t values[4] = { 16384,     1023,      1,         0 };
    gp_send_frame(0, types, codes, values, 4);

    for (int i = 0; i < 4; i++) {
        struct gp_input_event ev;
        assert(recv_ev_timeout(data, &ev, 1000) == 1);
        assert(ev.type == (uint16_t)types[i] && ev.code == (uint16_t)codes[i] && ev.value == values[i]);
        assert(ev.tv_sec >= 0 && ev.tv_usec >= 0 && ev.tv_usec < 1000000);
    }

    close(data);
    close(ctl);
    gp_stop();
    cleanup_dir_tree(dir);
    printf("[PASS] test_seqpacket_events_and_send_frame\n");
}

/* ---- Test 4: EVIOCSFF / EVIOCRMFF / O_RDONLY -> -EACCES / FF_GAIN ---- */
static void test_ff_effects_rdonly_and_gain(void) {
    char dir[128];
    make_temp_dir(dir, sizeof(dir));
    rumble_reset();
    gp_test_set_rumble_cb(mock_rumble_cb, NULL);

    assert(gp_start() == 1);
    assert(gp_register_instance("inst1", dir) == 1);
    gp_set_focused_instance("inst1");
    assert(gp_add_device(401, "Rumble Pad", 1, 0, 0) == 0);

    uint64_t cookie_w = 0xAAAA000000000001ULL;
    uint64_t cookie_r = 0xBBBB000000000002ULL;
    int data_w = connect_data_client(dir, 0, 1, cookie_w);
    int data_r = connect_data_client(dir, 0, 0, cookie_r);
    int ctl = connect_ctl_client(dir);

    struct gp_ff_effect eff, out_eff;
    memset(&eff, 0, sizeof(eff));
    eff.type = GP_FF_RUMBLE;
    eff.id = -1;
    eff.replay_length = 1000;
    eff.u.rumble.strong_magnitude = 40000;
    eff.u.rumble.weak_magnitude = 20000;

    /* O_RDONLY -> -EACCES on EVIOCSFF & EVIOCRMFF */
    struct gp_ctl_resp r = do_ctl_rpc(ctl, 0, cookie_r, GP_EVIOCSFF, 0, 0,
                                      &eff, sizeof(eff), &out_eff, sizeof(out_eff));
    assert(r.ret == -EACCES);
    r = do_ctl_rpc(ctl, 0, cookie_r, GP_EVIOCRMFF, 0, 0, NULL, 0, NULL, 0);
    assert(r.ret == -EACCES);

    /* Writable EVIOCSFF with id=-1 allocates id=0 and writes it back */
    memset(&out_eff, 0, sizeof(out_eff));
    r = do_ctl_rpc(ctl, 0, cookie_w, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                   &eff, sizeof(eff), &out_eff, sizeof(out_eff));
    assert(r.ret == 0 && r.out_len == sizeof(out_eff) && out_eff.id == 0);

    /* Read-only data socket write(EV_FF) must be ignored */
    struct gp_input_event play0 = { 0, 0, GP_EV_FF, 0, 1 };
    assert(send(data_r, &play0, sizeof(play0), MSG_NOSIGNAL) == (ssize_t)sizeof(play0));
    gp_test_sync();
    assert(g_rec_count == 0);

    /* Writable data socket write(EV_FF) starts rumble */
    assert(send(data_w, &play0, sizeof(play0), MSG_NOSIGNAL) == (ssize_t)sizeof(play0));
    assert(rumble_wait_count(1, 1000) >= 1);
    assert(g_recs[0].slot == 0 && g_recs[0].strong_mag == 40000 && g_recs[0].weak_mag == 20000);

    /* GP_FF_GAIN = 50% scales active rumble immediately */
    struct gp_input_event gain50 = { 0, 0, GP_EV_FF, GP_FF_GAIN, 0x8000 };
    assert(send(data_w, &gain50, sizeof(gain50), MSG_NOSIGNAL) == (ssize_t)sizeof(gain50));
    assert(rumble_wait_count(2, 1000) >= 2);
    assert(g_recs[1].strong_mag >= 19999 && g_recs[1].strong_mag <= 20001);
    assert(g_recs[1].weak_mag >= 9999 && g_recs[1].weak_mag <= 10001);

    /* Different connected writable client trying to erase effect 0 gets -EACCES */
    int data_w2 = connect_data_client(dir, 0, 1, 0xCCCCULL);
    r = do_ctl_rpc(ctl, 0, 0xCCCCULL, GP_EVIOCRMFF, GP_REQ_F_WRITABLE, 0, NULL, 0, NULL, 0);
    assert(r.ret == -EACCES);
    close(data_w2);

    /* EVIOCRMFF by owner erases effect 0 and stops rumble */
    r = do_ctl_rpc(ctl, 0, cookie_w, GP_EVIOCRMFF, GP_REQ_F_WRITABLE, 0, NULL, 0, NULL, 0);
    assert(r.ret == 0);
    assert(rumble_wait_count(3, 1000) >= 3);
    assert(g_recs[2].strong_mag == 0 && g_recs[2].weak_mag == 0);

    /* Fill all GP_MAX_EFFECTS slots -> next fails with -ENOSPC */
    for (int i = 0; i < GP_MAX_EFFECTS; i++) {
        eff.id = -1;
        r = do_ctl_rpc(ctl, 0, cookie_w, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                       &eff, sizeof(eff), &out_eff, sizeof(out_eff));
        assert(r.ret == 0 && out_eff.id == i);
    }
    eff.id = -1;
    r = do_ctl_rpc(ctl, 0, cookie_w, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                   &eff, sizeof(eff), &out_eff, sizeof(out_eff));
    assert(r.ret == -ENOSPC);

    close(data_w);
    close(data_r);
    close(ctl);
    gp_stop();
    cleanup_dir_tree(dir);
    printf("[PASS] test_ff_effects_rdonly_and_gain\n");
}

/* ---- Test 5: Strict linearizability of write(EV_FF) before EVIOCRMFF ---- */
static void test_linearized_write_ev_ff_before_eviocrmff(void) {
    char dir[128];
    make_temp_dir(dir, sizeof(dir));
    gp_test_set_rumble_cb(mock_rumble_cb, NULL);

    assert(gp_start() == 1);
    assert(gp_register_instance("inst1", dir) == 1);
    gp_set_focused_instance("inst1");
    assert(gp_add_device(501, "Linear Pad", 1, 0, 0) == 0);

    uint64_t cookie = 0x5555666677778888ULL;
    int data = connect_data_client(dir, 0, 1, cookie);
    int ctl = connect_ctl_client(dir);

    for (int iter = 0; iter < 20; iter++) {
        rumble_reset();
        struct gp_ff_effect eff, out_eff;
        memset(&eff, 0, sizeof(eff));
        eff.type = GP_FF_RUMBLE;
        eff.id = -1;
        eff.replay_length = 2000;
        eff.u.rumble.strong_magnitude = 50000;
        eff.u.rumble.weak_magnitude = 10000;

        struct gp_ctl_resp r = do_ctl_rpc(ctl, 0, cookie, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                                          &eff, sizeof(eff), &out_eff, sizeof(out_eff));
        assert(r.ret == 0 && out_eff.id == 0);

        /* Fire write(EV_FF play) on data socket and IMMEDIATELY EVIOCRMFF on ctl socket */
        struct gp_input_event play = { 0, 0, GP_EV_FF, (uint16_t)out_eff.id, 1 };
        assert(send(data, &play, sizeof(play), MSG_NOSIGNAL) == (ssize_t)sizeof(play));
        r = do_ctl_rpc(ctl, 0, cookie, GP_EVIOCRMFF, GP_REQ_F_WRITABLE, (uint64_t)out_eff.id,
                       NULL, 0, NULL, 0);
        assert(r.ret == 0);

        /* Strict causal ordering: play MUST have executed BEFORE remove, leaving rumble stopped! */
        assert(rumble_wait_count(2, 1000) == 2);
        assert(g_recs[0].strong_mag == 50000 && g_recs[0].weak_mag == 10000);
        assert(g_recs[1].strong_mag == 0 && g_recs[1].weak_mag == 0);
    }

    close(data);
    close(ctl);
    gp_stop();
    cleanup_dir_tree(dir);
    printf("[PASS] test_linearized_write_ev_ff_before_eviocrmff\n");
}

/* ---- Test 6: POLLHUP auto-stop rumble & auto-ungrab ---- */
static void test_pollhup_auto_stop_and_ungrab(void) {
    char dir[128];
    make_temp_dir(dir, sizeof(dir));
    rumble_reset();
    gp_test_set_rumble_cb(mock_rumble_cb, NULL);

    assert(gp_start() == 1);
    assert(gp_register_instance("inst1", dir) == 1);
    gp_set_focused_instance("inst1");
    assert(gp_add_device(601, "Grab Pad", 1, 0, 0) == 0);

    uint64_t cA = 0xA000000000000001ULL;
    uint64_t cB = 0xB000000000000002ULL;
    int dA = connect_data_client(dir, 0, 1, cA);
    int dB = connect_data_client(dir, 0, 1, cB);
    int ctl = connect_ctl_client(dir);

    /* Client A grabs slot 0; Client B gets -EBUSY */
    assert(do_ctl_rpc(ctl, 0, cA, GP_EVIOCGRAB, 0, 1, NULL, 0, NULL, 0).ret == 0);
    assert(do_ctl_rpc(ctl, 0, cB, GP_EVIOCGRAB, 0, 1, NULL, 0, NULL, 0).ret == -EBUSY);

    /* Only Client A receives input while grabbed */
    gp_send_button(0, GP_BTN_SOUTH, 1);
    struct gp_input_event ev;
    assert(recv_ev_timeout(dA, &ev, 1000) == 1 && ev.code == GP_BTN_SOUTH && ev.value == 1);
    assert(recv_ev_timeout(dB, &ev, 60) == 0);

    /* Client A starts rumble */
    struct gp_ff_effect eff, out_eff;
    memset(&eff, 0, sizeof(eff));
    eff.type = GP_FF_RUMBLE;
    eff.id = -1;
    eff.u.rumble.strong_magnitude = 60000;
    assert(do_ctl_rpc(ctl, 0, cA, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                      &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == 0);
    struct gp_input_event play = { 0, 0, GP_EV_FF, (uint16_t)out_eff.id, 1 };
    assert(send(dA, &play, sizeof(play), MSG_NOSIGNAL) == (ssize_t)sizeof(play));
    assert(rumble_wait_count(1, 1000) >= 1 && g_recs[0].strong_mag == 60000);

    /* Client A crashes / closes socket -> POLLHUP must stop rumble AND release grab! */
    close(dA);
    assert(rumble_wait_count(2, 1000) >= 2);
    assert(g_recs[1].strong_mag == 0 && g_recs[1].weak_mag == 0);

    /* Client B can now grab & receive events! */
    assert(do_ctl_rpc(ctl, 0, cB, GP_EVIOCGRAB, 0, 1, NULL, 0, NULL, 0).ret == 0);
    gp_send_button(0, GP_BTN_EAST, 1);
    assert(recv_ev_timeout(dB, &ev, 1000) == 1 && ev.code == GP_BTN_EAST && ev.value == 1);

    close(dB);
    close(ctl);
    gp_stop();
    cleanup_dir_tree(dir);
    printf("[PASS] test_pollhup_auto_stop_and_ungrab\n");
}

/* ---- Test 7: Multi-instance isolation & Neutralize on focus switch ---- */
static void test_multi_instance_isolation_and_focus_neutralize(void) {
    char dirA[128], dirB[128];
    make_temp_dir(dirA, sizeof(dirA));
    make_temp_dir(dirB, sizeof(dirB));
    rumble_reset();
    gp_test_set_rumble_cb(mock_rumble_cb, NULL);

    assert(gp_start() == 1);
    /* Add device BEFORE registering instances to test pre-existing slot materialization! */
    assert(gp_add_device(701, "Shared Pad", 1, 0, 0) == 0);
    assert(gp_register_instance("instA", dirA) == 1);
    assert(gp_register_instance("instB", dirB) == 1);

    uint64_t cA = 0x1001ULL, cB = 0x2002ULL;
    int dA = connect_data_client(dirA, 0, 1, cA);
    int dB = connect_data_client(dirB, 0, 1, cB);
    int ctlA = connect_ctl_client(dirA);
    int ctlB = connect_ctl_client(dirB);

    /* Focus instA */
    gp_set_focused_instance("instA");
    gp_send_button(0, GP_BTN_SOUTH, 1);
    gp_send_axis(0, GP_ABS_X, 25000);
    gp_send_sync(0);

    struct gp_input_event ev;
    assert(recv_ev_timeout(dA, &ev, 1000) == 1 && ev.type == GP_EV_KEY && ev.code == GP_BTN_SOUTH && ev.value == 1);
    assert(recv_ev_timeout(dA, &ev, 1000) == 1 && ev.type == GP_EV_ABS && ev.code == GP_ABS_X && ev.value == 25000);
    assert(recv_ev_timeout(dA, &ev, 1000) == 1 && ev.type == GP_EV_SYN && ev.code == GP_SYN_REPORT);

    /* Unfocused instB gets ZERO events and sees neutral state via EVIOCGKEY/EVIOCGABS */
    assert(recv_ev_timeout(dB, &ev, 60) == 0);
    uint8_t kb[96] = {0};
    assert(do_ctl_rpc(ctlB, 0, cB, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GKEY, 96), 0, 0, NULL, 0, kb, 96).ret == 96);
    assert(!bit_is_set(kb, 96, GP_BTN_SOUTH));
    struct gp_input_absinfo ai;
    assert(do_ctl_rpc(ctlB, 0, cB, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GABS_MIN + GP_ABS_X, sizeof(ai)), 0, 0, NULL, 0, &ai, sizeof(ai)).ret == 0);
    assert(ai.value == 0);

    /* Start rumble in focused instA */
    struct gp_ff_effect eff, out_eff;
    memset(&eff, 0, sizeof(eff));
    eff.type = GP_FF_RUMBLE;
    eff.id = -1;
    eff.u.rumble.strong_magnitude = 35000;
    assert(do_ctl_rpc(ctlA, 0, cA, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0, &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == 0);
    struct gp_input_event play = { 0, 0, GP_EV_FF, (uint16_t)out_eff.id, 1 };
    assert(send(dA, &play, sizeof(play), MSG_NOSIGNAL) == (ssize_t)sizeof(play));
    assert(rumble_wait_count(1, 1000) >= 1 && g_recs[0].strong_mag == 35000);

    /* Switch focus to instB -> instA MUST receive Neutralize (key=0, axis=0, SYN_REPORT) AND rumble stops! */
    gp_set_focused_instance("instB");
    assert(recv_ev_timeout(dA, &ev, 1000) == 1 && ev.type == GP_EV_KEY && ev.code == GP_BTN_SOUTH && ev.value == 0);
    assert(recv_ev_timeout(dA, &ev, 1000) == 1 && ev.type == GP_EV_ABS && ev.code == GP_ABS_X && ev.value == 0);
    assert(recv_ev_timeout(dA, &ev, 1000) == 1 && ev.type == GP_EV_SYN && ev.code == GP_SYN_REPORT);
    assert(rumble_wait_count(2, 1000) >= 2 && g_recs[1].strong_mag == 0 && g_recs[1].weak_mag == 0);

    /* Unfocused instA attempting to replay rumble MUST NOT trigger physical hardware! */
    assert(send(dA, &play, sizeof(play), MSG_NOSIGNAL) == (ssize_t)sizeof(play));
    gp_test_sync();
    assert(g_rec_count == 2);

    /* New input goes ONLY to instB */
    gp_send_button(0, GP_BTN_WEST, 1);
    gp_send_sync(0);
    assert(recv_ev_timeout(dB, &ev, 1000) == 1 && ev.type == GP_EV_KEY && ev.code == GP_BTN_WEST && ev.value == 1);
    assert(recv_ev_timeout(dB, &ev, 1000) == 1 && ev.type == GP_EV_SYN);
    assert(recv_ev_timeout(dA, &ev, 60) == 0);

    close(dA); close(dB); close(ctlA); close(ctlB);
    gp_stop();
    cleanup_dir_tree(dirA);
    cleanup_dir_tree(dirB);
    printf("[PASS] test_multi_instance_isolation_and_focus_neutralize\n");
}

/* ---- Test 8: NeutralizeSlot & StopAllRumble ---- */
static void test_neutralize_and_stop_all_rumble(void) {
    char dir[128];
    make_temp_dir(dir, sizeof(dir));
    rumble_reset();
    gp_test_set_rumble_cb(mock_rumble_cb, NULL);

    assert(gp_start() == 1);
    assert(gp_register_instance("inst1", dir) == 1);
    gp_set_focused_instance("inst1");
    assert(gp_add_device(801, "Pad 0", 1, 0, 0) == 0);
    assert(gp_add_device(802, "Pad 1", 1, 0, 0) == 1);

    int d0 = connect_data_client(dir, 0, 1, 0x8001ULL);
    int d1 = connect_data_client(dir, 1, 1, 0x8002ULL);
    int ctl = connect_ctl_client(dir);

    /* Start rumble on both slots */
    struct gp_ff_effect eff, out_eff;
    memset(&eff, 0, sizeof(eff));
    eff.type = GP_FF_RUMBLE; eff.id = -1; eff.u.rumble.strong_magnitude = 30000;
    assert(do_ctl_rpc(ctl, 0, 0x8001ULL, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0, &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == 0);
    struct gp_input_event play = { 0, 0, GP_EV_FF, 0, 1 };
    assert(send(d0, &play, sizeof(play), MSG_NOSIGNAL) == (ssize_t)sizeof(play));
    assert(do_ctl_rpc(ctl, 1, 0x8002ULL, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0, &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == 0);
    assert(send(d1, &play, sizeof(play), MSG_NOSIGNAL) == (ssize_t)sizeof(play));
    assert(rumble_wait_count(2, 1000) >= 2);

    /* gp_stop_all_rumble stops BOTH slots */
    gp_stop_all_rumble();
    assert(rumble_wait_count(4, 1000) == 4);
    assert(g_recs[2].strong_mag == 0 && g_recs[3].strong_mag == 0);

    /* Press buttons/axes on slot 0 and call gp_neutralize_slot(0) */
    gp_send_button(0, GP_BTN_START, 1);
    gp_send_axis(0, GP_ABS_RY, -30000);
    gp_send_sync(0);
    struct gp_input_event ev;
    assert(recv_ev_timeout(d0, &ev, 1000) == 1);
    assert(recv_ev_timeout(d0, &ev, 1000) == 1);
    assert(recv_ev_timeout(d0, &ev, 1000) == 1);

    gp_neutralize_slot(0);
    assert(recv_ev_timeout(d0, &ev, 1000) == 1 && ev.type == GP_EV_KEY && ev.code == GP_BTN_START && ev.value == 0);
    assert(recv_ev_timeout(d0, &ev, 1000) == 1 && ev.type == GP_EV_ABS && ev.code == GP_ABS_RY && ev.value == 0);
    assert(recv_ev_timeout(d0, &ev, 1000) == 1 && ev.type == GP_EV_SYN && ev.code == GP_SYN_REPORT);

    close(d0); close(d1); close(ctl);
    gp_stop();
    cleanup_dir_tree(dir);
    printf("[PASS] test_neutralize_and_stop_all_rumble\n");
}

/* ---- Test 9: Anti-stuck-rumble watchdog & replay_length expiry ---- */
static void test_watchdog_and_replay_expiry(void) {
    char dir[128];
    make_temp_dir(dir, sizeof(dir));
    gp_test_set_rumble_cb(mock_rumble_cb, NULL);
    gp_test_set_watchdog_ms(140);

    assert(gp_start() == 1);
    assert(gp_register_instance("inst1", dir) == 1);
    gp_set_focused_instance("inst1");
    assert(gp_add_device(901, "Watchdog Pad", 1, 0, 0) == 0);

    uint64_t cookie = 0x9001ULL;
    int data = connect_data_client(dir, 0, 1, cookie);
    int ctl = connect_ctl_client(dir);

    /* Case A: Finite replay_length = 45ms auto-stops promptly */
    rumble_reset();
    struct gp_ff_effect eff, out_eff;
    memset(&eff, 0, sizeof(eff));
    eff.type = GP_FF_RUMBLE; eff.id = -1;
    eff.replay_length = 45;
    eff.u.rumble.strong_magnitude = 45000;
    assert(do_ctl_rpc(ctl, 0, cookie, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0, &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == 0);
    struct gp_input_event play = { 0, 0, GP_EV_FF, (uint16_t)out_eff.id, 1 };
    assert(send(data, &play, sizeof(play), MSG_NOSIGNAL) == (ssize_t)sizeof(play));
    assert(rumble_wait_count(2, 500) == 2);
    assert(g_recs[0].strong_mag == 45000 && g_recs[1].strong_mag == 0);
    uint64_t elapsed_a = g_recs[1].ts_ms - g_recs[0].ts_ms;
    assert(elapsed_a >= 35 && elapsed_a < 250);

    /* Case B: Infinite effect (replay_length = 0) auto-stops via watchdog (140ms) */
    rumble_reset();
    eff.id = out_eff.id;
    eff.replay_length = 0;
    eff.u.rumble.strong_magnitude = 55000;
    assert(do_ctl_rpc(ctl, 0, cookie, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0, &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == 0);
    assert(send(data, &play, sizeof(play), MSG_NOSIGNAL) == (ssize_t)sizeof(play));
    assert(rumble_wait_count(2, 600) == 2);
    assert(g_recs[0].strong_mag == 55000 && g_recs[1].strong_mag == 0);
    uint64_t elapsed_b = g_recs[1].ts_ms - g_recs[0].ts_ms;
    assert(elapsed_b >= 120 && elapsed_b < 400);

    gp_test_set_watchdog_ms(5000);
    close(data);
    close(ctl);
    gp_stop();
    cleanup_dir_tree(dir);
    printf("[PASS] test_watchdog_and_replay_expiry\n");
}

/* ---- Test 10: EAGAIN -> SYN_DROPPED recovery ---- */
static void test_syn_dropped_recovery(void) {
    char dir[128];
    make_temp_dir(dir, sizeof(dir));
    assert(gp_start() == 1);
    assert(gp_register_instance("inst1", dir) == 1);
    gp_set_focused_instance("inst1");
    assert(gp_add_device(1001, "Flood Pad", 0, 0, 0) == 0);

    int data = connect_data_client(dir, 0, 1, 0x10001ULL);
    int ctl = connect_ctl_client(dir);
    /* Ensure worker has accepted data client before flooding */
    int32_t ver = 0;
    assert(do_ctl_rpc(ctl, 0, 0x10001ULL, GP_EVIOCGVERSION, 0, 0, NULL, 0, &ver, 4).ret == 0);

    /* Flood 6400 events (200 frames x 32 events) without reading to overflow AF_UNIX SNDBUF -> EAGAIN */
    int32_t types[32], codes[32], values[32];
    for (int j = 0; j < 32; j++) {
        types[j] = GP_EV_ABS;
        codes[j] = GP_ABS_X;
    }
    for (int f = 0; f < 200; f++) {
        for (int j = 0; j < 32; j++) values[j] = f * 32 + j;
        gp_send_frame(0, types, codes, values, 32);
    }
    gp_test_sync();

    /* Drain all currently buffered events */
    int drained = 0;
    struct gp_input_event ev;
    while (recv_ev_timeout(data, &ev, 20) == 1) {
        drained++;
    }
    assert(drained > 0 && drained < 6400);

    /* Next event MUST trigger SYN_DROPPED first, followed by fresh event! */
    gp_send_button(0, GP_BTN_SOUTH, 1);
    gp_send_sync(0);

    int saw_dropped = 0, saw_btn = 0;
    for (int i = 0; i < 8; i++) {
        if (recv_ev_timeout(data, &ev, 500) != 1) break;
        if (ev.type == GP_EV_SYN && ev.code == GP_SYN_DROPPED) saw_dropped = 1;
        if (ev.type == GP_EV_KEY && ev.code == GP_BTN_SOUTH && ev.value == 1) saw_btn = 1;
    }
    assert(saw_dropped == 1 && saw_btn == 1);

    close(ctl);
    close(data);
    gp_stop();
    cleanup_dir_tree(dir);
    printf("[PASS] test_syn_dropped_recovery\n");
}

static int connect_data_client_raw_addr(const char *vinput_dir, int slot, const char *abstract_name) {
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    assert(fd >= 0);

    if (abstract_name != NULL) {
        struct sockaddr_un self_addr;
        memset(&self_addr, 0, sizeof(self_addr));
        self_addr.sun_family = AF_UNIX;
        self_addr.sun_path[0] = '\0';
        size_t n = strlen(abstract_name);
        assert(n < sizeof(self_addr.sun_path) - 1);
        memcpy(self_addr.sun_path + 1, abstract_name, n);
        socklen_t slen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n);
        assert(bind(fd, (struct sockaddr *)&self_addr, slen) == 0);
    }

    struct sockaddr_un srv;
    memset(&srv, 0, sizeof(srv));
    srv.sun_family = AF_UNIX;
    int m = snprintf(srv.sun_path, sizeof(srv.sun_path), "%s/e%d", vinput_dir, slot);
    assert(m > 0 && (size_t)m < sizeof(srv.sun_path));
    socklen_t srv_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + (size_t)m + 1);
    assert(connect(fd, (struct sockaddr *)&srv, srv_len) == 0);
    return fd;
}

/* ---- Test 11: Per-instance ff_gain isolation & reset on last writable close ---- */
static void test_per_instance_ff_gain_isolation(void) {
    char dirA[128], dirB[128];
    make_temp_dir(dirA, sizeof(dirA));
    make_temp_dir(dirB, sizeof(dirB));
    rumble_reset();
    gp_test_set_rumble_cb(mock_rumble_cb, NULL);

    assert(gp_start() == 1);
    assert(gp_add_device(1101, "Gain Iso Pad", 1, 0, 0) == 0);
    assert(gp_register_instance("instA", dirA) == 1);
    assert(gp_register_instance("instB", dirB) == 1);
    gp_set_focused_instance("instA");

    uint64_t cA = 0x11A00001ULL, cB = 0x11B00001ULL;
    int dA = connect_data_client(dirA, 0, 1, cA);
    int dB = connect_data_client(dirB, 0, 1, cB);
    int ctlA = connect_ctl_client(dirA);
    int ctlB = connect_ctl_client(dirB);

    /* Focused instA starts rumble at 40000 / 20000 */
    struct gp_ff_effect eff, out_eff;
    memset(&eff, 0, sizeof(eff));
    eff.type = GP_FF_RUMBLE;
    eff.id = -1;
    eff.replay_length = 2000;
    eff.u.rumble.strong_magnitude = 40000;
    eff.u.rumble.weak_magnitude = 20000;
    assert(do_ctl_rpc(ctlA, 0, cA, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                      &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == 0);
    struct gp_input_event playA = { 0, 0, GP_EV_FF, (uint16_t)out_eff.id, 1 };
    assert(send(dA, &playA, sizeof(playA), MSG_NOSIGNAL) == (ssize_t)sizeof(playA));
    assert(rumble_wait_count(1, 1000) == 1);
    assert(g_recs[0].strong_mag == 40000 && g_recs[0].weak_mag == 20000);

    /* Unfocused instB writes GP_FF_GAIN = 0: must NOT affect focused instA! */
    struct gp_input_event gain0 = { 0, 0, GP_EV_FF, GP_FF_GAIN, 0 };
    assert(send(dB, &gain0, sizeof(gain0), MSG_NOSIGNAL) == (ssize_t)sizeof(gain0));
    gp_test_sync();
    assert(g_rec_count == 1);

    /* Re-trigger in instA still uses instA's 0xFFFF gain */
    assert(send(dA, &playA, sizeof(playA), MSG_NOSIGNAL) == (ssize_t)sizeof(playA));
    assert(rumble_wait_count(2, 1000) == 2);
    assert(g_recs[1].strong_mag == 40000 && g_recs[1].weak_mag == 20000);

    /* instA lowers its own gain to 25% (~10000 / ~5000) */
    struct gp_input_event gain25 = { 0, 0, GP_EV_FF, GP_FF_GAIN, 0x4000 };
    assert(send(dA, &gain25, sizeof(gain25), MSG_NOSIGNAL) == (ssize_t)sizeof(gain25));
    assert(rumble_wait_count(3, 1000) == 3);
    assert(g_recs[2].strong_mag >= 9999 && g_recs[2].strong_mag <= 10001);
    assert(g_recs[2].weak_mag >= 4999 && g_recs[2].weak_mag <= 5001);

    /* Close last writable client in instA -> stops rumble and resets instA ff_gain to 0xFFFF */
    close(dA);
    assert(rumble_wait_count(4, 1000) == 4);
    assert(g_recs[3].strong_mag == 0 && g_recs[3].weak_mag == 0);

    uint64_t cA2 = 0x11A00002ULL;
    int dA2 = connect_data_client(dirA, 0, 1, cA2);
    eff.id = -1;
    assert(do_ctl_rpc(ctlA, 0, cA2, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                      &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == 0);
    struct gp_input_event playA2 = { 0, 0, GP_EV_FF, (uint16_t)out_eff.id, 1 };
    assert(send(dA2, &playA2, sizeof(playA2), MSG_NOSIGNAL) == (ssize_t)sizeof(playA2));
    assert(rumble_wait_count(5, 1000) == 5);
    assert(g_recs[4].strong_mag == 40000 && g_recs[4].weak_mag == 20000);

    /* Switch focus to instB -> instB's gain is still 0 (muted), then closing dB resets it */
    gp_set_focused_instance("instB");
    assert(rumble_wait_count(6, 1000) == 6);
    assert(g_recs[5].strong_mag == 0 && g_recs[5].weak_mag == 0);

    eff.id = -1;
    assert(do_ctl_rpc(ctlB, 0, cB, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                      &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == 0);
    struct gp_input_event playB = { 0, 0, GP_EV_FF, (uint16_t)out_eff.id, 1 };
    assert(send(dB, &playB, sizeof(playB), MSG_NOSIGNAL) == (ssize_t)sizeof(playB));
    gp_test_sync();
    assert(g_rec_count == 6);

    close(dB);
    gp_test_sync();
    uint64_t cB2 = 0x11B00002ULL;
    int dB2 = connect_data_client(dirB, 0, 1, cB2);
    eff.id = -1;
    assert(do_ctl_rpc(ctlB, 0, cB2, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                      &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == 0);
    struct gp_input_event playB2 = { 0, 0, GP_EV_FF, (uint16_t)out_eff.id, 1 };
    assert(send(dB2, &playB2, sizeof(playB2), MSG_NOSIGNAL) == (ssize_t)sizeof(playB2));
    assert(rumble_wait_count(7, 1000) == 7);
    assert(g_recs[6].strong_mag == 40000 && g_recs[6].weak_mag == 20000);

    close(dA2); close(dB2); close(ctlA); close(ctlB);
    gp_stop();
    cleanup_dir_tree(dirA);
    cleanup_dir_tree(dirB);
    printf("[PASS] test_per_instance_ff_gain_isolation\n");
}

/* ---- Test 12: EVIOCREVOKE & dc!=NULL / dc->writable enforcement ---- */
static void test_eviocrevoke_and_require_dc(void) {
    char dir[128];
    make_temp_dir(dir, sizeof(dir));
    rumble_reset();
    gp_test_set_rumble_cb(mock_rumble_cb, NULL);

    assert(gp_start() == 1);
    assert(gp_register_instance("inst1", dir) == 1);
    gp_set_focused_instance("inst1");
    assert(gp_add_device(1201, "Revoke Pad", 1, 0, 0) == 0);

    uint64_t cW = 0x12000001ULL;
    uint64_t cR = 0x12000002ULL;
    int dW = connect_data_client(dir, 0, 1, cW);
    int dR = connect_data_client(dir, 0, 0, cR);
    int ctl = connect_ctl_client(dir);

    struct gp_ff_effect eff, out_eff;
    memset(&eff, 0, sizeof(eff));
    eff.type = GP_FF_RUMBLE;
    eff.id = -1;
    eff.replay_length = 2000;
    eff.u.rumble.strong_magnitude = 30000;

    /* State-mutating ioctls with cookie==0 must fail with -ENODEV */
    int32_t clk_mono = CLOCK_MONOTONIC;
    assert(do_ctl_rpc(ctl, 0, 0, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                      &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == -ENODEV);
    assert(do_ctl_rpc(ctl, 0, 0, GP_EVIOCRMFF, GP_REQ_F_WRITABLE, 0,
                      NULL, 0, NULL, 0).ret == -ENODEV);
    assert(do_ctl_rpc(ctl, 0, 0, GP_EVIOCSCLOCKID, 0, 0,
                      &clk_mono, 4, NULL, 0).ret == -ENODEV);
    assert(do_ctl_rpc(ctl, 0, 0, GP_EVIOCGRAB, 0, 1, NULL, 0, NULL, 0).ret == -ENODEV);
    assert(do_ctl_rpc(ctl, 0, 0, GP_EVIOCREVOKE, 0, 0, NULL, 0, NULL, 0).ret == -ENODEV);

    /* Read-only client forging GP_REQ_F_WRITABLE must still get -EACCES */
    assert(do_ctl_rpc(ctl, 0, cR, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                      &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == -EACCES);
    assert(do_ctl_rpc(ctl, 0, cR, GP_EVIOCRMFF, GP_REQ_F_WRITABLE, 0,
                      NULL, 0, NULL, 0).ret == -EACCES);

    /* Upload effect, grab, and play on cW */
    assert(do_ctl_rpc(ctl, 0, cW, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                      &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == 0);
    assert(out_eff.id == 0);
    assert(do_ctl_rpc(ctl, 0, cW, GP_EVIOCGRAB, 0, 1, NULL, 0, NULL, 0).ret == 0);
    struct gp_input_event play = { 0, 0, GP_EV_FF, 0, 1 };
    assert(send(dW, &play, sizeof(play), MSG_NOSIGNAL) == (ssize_t)sizeof(play));
    assert(rumble_wait_count(1, 1000) == 1 && g_recs[0].strong_mag == 30000);

    /* EVIOCREVOKE succeeds, stops rumble, closes data socket */
    assert(do_ctl_rpc(ctl, 0, cW, GP_EVIOCREVOKE, 0, 0, NULL, 0, NULL, 0).ret == 0);
    assert(rumble_wait_count(2, 1000) == 2 && g_recs[1].strong_mag == 0);
    struct gp_input_event tmp_ev;
    assert(recv_ev_timeout(dW, &tmp_ev, 500) == -1);

    /* Every subsequent ioctl using revoked cookie cW must fail with -ENODEV */
    int32_t ver = 0;
    char namebuf[64];
    uint32_t cmd_gname = GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GNAME, sizeof(namebuf));
    assert(do_ctl_rpc(ctl, 0, cW, GP_EVIOCGVERSION, 0, 0, NULL, 0, &ver, 4).ret == -ENODEV);
    assert(do_ctl_rpc(ctl, 0, cW, cmd_gname, 0, 0, NULL, 0, namebuf, sizeof(namebuf)).ret == -ENODEV);
    assert(do_ctl_rpc(ctl, 0, cW, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                      &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == -ENODEV);
    assert(do_ctl_rpc(ctl, 0, cW, GP_EVIOCRMFF, GP_REQ_F_WRITABLE, 0,
                      NULL, 0, NULL, 0).ret == -ENODEV);
    assert(do_ctl_rpc(ctl, 0, cW, GP_EVIOCSCLOCKID, 0, 0,
                      &clk_mono, 4, NULL, 0).ret == -ENODEV);
    assert(do_ctl_rpc(ctl, 0, cW, GP_EVIOCGRAB, 0, 1, NULL, 0, NULL, 0).ret == -ENODEV);

    /* Verify zero gp_ff_slot leak: a fresh client can still allocate all GP_MAX_EFFECTS slots */
    uint64_t cW2 = 0x12000003ULL;
    int dW2 = connect_data_client(dir, 0, 1, cW2);
    for (int i = 0; i < GP_MAX_EFFECTS; i++) {
        eff.id = -1;
        struct gp_ctl_resp r = do_ctl_rpc(ctl, 0, cW2, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                                          &eff, sizeof(eff), &out_eff, sizeof(out_eff));
        assert(r.ret == 0 && out_eff.id == i);
    }

    close(dW); close(dR); close(dW2); close(ctl);
    gp_stop();
    cleanup_dir_tree(dir);
    printf("[PASS] test_eviocrevoke_and_require_dc\n");
}

/* ---- Test 13: Fail-closed abstract address parsing ---- */
static void test_fail_closed_abstract_addr_parse(void) {
    char dir[128];
    make_temp_dir(dir, sizeof(dir));
    rumble_reset();
    gp_test_set_rumble_cb(mock_rumble_cb, NULL);

    assert(gp_start() == 1);
    assert(gp_register_instance("inst1", dir) == 1);
    gp_set_focused_instance("inst1");
    assert(gp_add_device(1301, "FailClosed Pad", 1, 0, 0) == 0);

    uint64_t cW = 0x13000001ULL;
    int dW = connect_data_client(dir, 0, 1, cW);
    int dUnbound = connect_data_client_raw_addr(dir, 0, NULL);
    int dBadHex  = connect_data_client_raw_addr(dir, 0, "oxvd:e0w:ZZZZ");
    int dBadMode = connect_data_client_raw_addr(dir, 0, "oxvd:e0x:1234");
    int dForeign = connect_data_client_raw_addr(dir, 0, "other:e0w:1234");
    int ctl = connect_ctl_client(dir);

    struct gp_ff_effect eff, out_eff;
    memset(&eff, 0, sizeof(eff));
    eff.type = GP_FF_RUMBLE;
    eff.id = -1;
    eff.replay_length = 2000;
    eff.u.rumble.strong_magnitude = 42000;
    assert(do_ctl_rpc(ctl, 0, cW, GP_EVIOCSFF, GP_REQ_F_WRITABLE, 0,
                      &eff, sizeof(eff), &out_eff, sizeof(out_eff)).ret == 0);
    struct gp_input_event play = { 0, 0, GP_EV_FF, 0, 1 };
    assert(send(dW, &play, sizeof(play), MSG_NOSIGNAL) == (ssize_t)sizeof(play));
    assert(rumble_wait_count(1, 1000) == 1 && g_recs[0].strong_mag == 42000);

    /* Unbound and malformed peers must all fail closed (writable=0): GP_FF_GAIN=0 is ignored */
    struct gp_input_event gain0 = { 0, 0, GP_EV_FF, GP_FF_GAIN, 0 };
    int bad_fds[4] = { dUnbound, dBadHex, dBadMode, dForeign };
    for (int i = 0; i < 4; i++) {
        assert(send(bad_fds[i], &gain0, sizeof(gain0), MSG_NOSIGNAL) == (ssize_t)sizeof(gain0));
    }
    gp_test_sync();
    assert(g_rec_count == 1);

    /* Re-play still reports full 42000 magnitude */
    assert(send(dW, &play, sizeof(play), MSG_NOSIGNAL) == (ssize_t)sizeof(play));
    assert(rumble_wait_count(2, 1000) == 2 && g_recs[1].strong_mag == 42000);

    for (int i = 0; i < 4; i++) close(bad_fds[i]);
    close(dW); close(ctl);
    gp_stop();
    cleanup_dir_tree(dir);
    printf("[PASS] test_fail_closed_abstract_addr_parse\n");
}

struct flood_ctx {
    int fd;
    volatile int stop;
};

static void *flood_sender_thread(void *arg) {
    struct flood_ctx *fc = (struct flood_ctx *)arg;
    struct gp_input_event ev = { 0, 0, GP_EV_FF, GP_FF_GAIN, 0xFFFF };
    while (!__atomic_load_n(&fc->stop, __ATOMIC_ACQUIRE)) {
        ssize_t r = send(fc->fd, &ev, sizeof(ev), MSG_NOSIGNAL | MSG_DONTWAIT);
        if (r < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
            break;
        }
        if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            sched_yield();
        }
    }
    return NULL;
}

/* ---- Test 14: Bounded flood drain (Pass 3 fairness & ctl linearize disconnect) ---- */
static void test_bounded_flood_drain(void) {
    char dir[128];
    make_temp_dir(dir, sizeof(dir));
    assert(gp_start() == 1);
    assert(gp_register_instance("inst1", dir) == 1);
    gp_set_focused_instance("inst1");
    assert(gp_add_device(1401, "Flood Guard Pad", 1, 0, 0) == 0);

    uint64_t cGood  = 0x14000001ULL;
    uint64_t cFlood = 0x14000002ULL;
    int dGood  = connect_data_client(dir, 0, 1, cGood);
    int dFlood = connect_data_client(dir, 0, 1, cFlood);
    int ctl    = connect_ctl_client(dir);

    /* Ensure both data clients are accepted before flooding */
    int32_t ver = 0;
    assert(do_ctl_rpc(ctl, 0, cGood, GP_EVIOCGVERSION, 0, 0, NULL, 0, &ver, 4).ret == 0);
    assert(do_ctl_rpc(ctl, 0, cFlood, GP_EVIOCGVERSION, 0, 0, NULL, 0, &ver, 4).ret == 0);

    /* Part A: Continuous EV_FF flood on dFlood must NOT starve cmd ring or healthy clients */
    int sndbuf = 1024 * 1024;
    (void)setsockopt(dFlood, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
    struct flood_ctx fc = { .fd = dFlood, .stop = 0 };
    pthread_t th;
    assert(pthread_create(&th, NULL, flood_sender_thread, &fc) == 0);

    /* Give flooder a moment to saturate the socket, then verify worker stays responsive */
    struct timespec ts = { 0, 10 * 1000 * 1000 }; /* 10ms */
    nanosleep(&ts, NULL);
    uint64_t t0 = test_now_ms();
    gp_send_button(0, GP_BTN_SOUTH, 1);
    gp_send_sync(0);
    gp_test_sync();
    uint64_t elapsed = test_now_ms() - t0;
    assert(elapsed < 1000);

    struct gp_input_event ev;
    assert(recv_ev_timeout(dGood, &ev, 1000) == 1 && ev.type == GP_EV_KEY && ev.code == GP_BTN_SOUTH);
    assert(recv_ev_timeout(dGood, &ev, 1000) == 1 && ev.type == GP_EV_SYN);

    __atomic_store_n(&fc.stop, 1, __ATOMIC_RELEASE);
    pthread_join(th, NULL);
    gp_test_sync();

    /* Part B: Deterministic ctl linearize cap (256 packets allowed; >256 disconnects abuser).
     * Pause worker while queuing a fresh client's burst + ctl RPC so scheduling/wmem_max
     * cannot race ahead of Pass 4's drain_client_data_rx(dc, GP_MAX_LINEARIZE_RX, 1). */
    struct gp_input_event ff_gain = { 0, 0, GP_EV_FF, GP_FF_GAIN, 0xFFFF };
    uint64_t cBoundary = 0x14000003ULL;
    gp_test_pause();
    int dBoundary = connect_data_client(dir, 0, 1, cBoundary);
    (void)setsockopt(dBoundary, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
    for (int i = 0; i < 256; i++) {
        assert(send(dBoundary, &ff_gain, sizeof(ff_gain), MSG_NOSIGNAL | MSG_DONTWAIT) == (ssize_t)sizeof(ff_gain));
    }
    send_ctl_req(ctl, 0, cBoundary, GP_EVIOCGVERSION, 0, 0, NULL, 0, 4);
    gp_test_resume();
    assert(recv_ctl_resp(ctl, &ver, 4).ret == 0);
    close(dBoundary);
    gp_test_sync();

    uint64_t cAbuser = 0x14000004ULL;
    gp_test_pause();
    int dAbuser = connect_data_client(dir, 0, 1, cAbuser);
    (void)setsockopt(dAbuser, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
    for (int i = 0; i < 280; i++) {
        assert(send(dAbuser, &ff_gain, sizeof(ff_gain), MSG_NOSIGNAL | MSG_DONTWAIT) == (ssize_t)sizeof(ff_gain));
    }
    send_ctl_req(ctl, 0, cAbuser, GP_EVIOCGVERSION, 0, 0, NULL, 0, 4);
    gp_test_resume();
    assert(recv_ctl_resp(ctl, &ver, 4).ret == -ENODEV);
    /* Server closed dAbuser peer socket */
    assert(recv_ev_timeout(dAbuser, &ev, 500) == -1);
    close(dAbuser);

    /* Healthy client still works cleanly */
    assert(do_ctl_rpc(ctl, 0, cGood, GP_EVIOCGVERSION, 0, 0, NULL, 0, &ver, 4).ret == 0);

    close(dFlood);
    close(dGood);
    close(ctl);
    gp_stop();
    cleanup_dir_tree(dir);
    printf("[PASS] test_bounded_flood_drain\n");
}

int main(void) {
    test_sysfs_udev_and_inotify_lifecycle();
    test_all_evioc_ioctls();
    test_seqpacket_events_and_send_frame();
    test_ff_effects_rdonly_and_gain();
    test_linearized_write_ev_ff_before_eviocrmff();
    test_pollhup_auto_stop_and_ungrab();
    test_multi_instance_isolation_and_focus_neutralize();
    test_neutralize_and_stop_all_rumble();
    test_watchdog_and_replay_expiry();
    test_syn_dropped_recovery();
    test_per_instance_ff_gain_isolation();
    test_eviocrevoke_and_require_dc();
    test_fail_closed_abstract_addr_parse();
    test_bounded_flood_drain();
    printf("gpbridge_test: ALL 14 TEST SUITES PASSED\n");
    return 0;
}
