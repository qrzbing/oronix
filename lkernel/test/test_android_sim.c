#define _GNU_SOURCE
#include "harness.h"

#include <dirent.h>
#include <ifaddrs.h>
#include <linux/netlink.h>
#include <linux/rtnetlink.h>
#include <net/if.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/utsname.h>

#define SIM_TCGETS2  0x802c542aU
#define SIM_TCSETS2  0x402c542bU
#define SIM_TCSETSW2 0x402c542cU
#define SIM_TCSETSF2 0x402c542dU
#define SIM_EVIOCGVERSION 0x80044501U

struct sim_termios2 {
    uint32_t c_iflag, c_oflag, c_cflag, c_lflag;
    uint8_t  c_line;
    uint8_t  c_cc[19];
    uint32_t c_ispeed, c_ospeed;
};
_Static_assert(sizeof(struct sim_termios2) == 44, "sim_termios2 size mismatch");

static int run_baseline(void) {
    struct if_nameindex *ni = if_nameindex();
    TEST_ASSERT(ni != NULL);
    if_freenameindex(ni);
    struct ifaddrs *ifa = NULL;
    TEST_ASSERT(getifaddrs(&ifa) == 0);
    if (ifa) freeifaddrs(ifa);
    printf("ANDROID_BASELINE_OK\n");
    return 0;
}

static int run_proc_fallback(void) {
    struct utsname u;
    TEST_ASSERT(uname(&u) == 0);
    int fd = open("/proc/version", O_RDONLY);
    TEST_ASSERT(fd >= 0);
    char vbuf[256] = {0};
    ssize_t n = read(fd, vbuf, sizeof(vbuf) - 1);
    close(fd);
    TEST_ASSERT(n > 0 && strstr(vbuf, " version ") != NULL && strstr(vbuf, u.release) != NULL);
    TEST_ASSERT_ERRNO(open("/proc/version", O_WRONLY), EACCES);
    TEST_ASSERT(access("/proc/version", R_OK) == 0);
    TEST_ASSERT_ERRNO(access("/proc/version", W_OK), EACCES);

    struct stat st;
    TEST_ASSERT(stat("/proc/bus/pci", &st) == 0 && S_ISDIR(st.st_mode) &&
                (st.st_mode & 0777) == 0555 && st.st_ino != 0);
    TEST_ASSERT(lstat("/proc/bus/pci", &st) == 0 && S_ISDIR(st.st_mode));
    struct statx stx;
    TEST_ASSERT(statx(AT_FDCWD, "/proc/bus/pci", 0, STATX_BASIC_STATS, &stx) == 0 &&
                S_ISDIR(stx.stx_mode) && (stx.stx_mode & 0777) == 0555 && stx.stx_ino != 0);
    TEST_ASSERT(access("/proc/bus/pci", F_OK) == 0);
    TEST_ASSERT(access("/proc/bus/pci", R_OK) == 0);
    TEST_ASSERT(access("/proc/bus/pci", R_OK | X_OK) == 0);
    TEST_ASSERT_ERRNO(access("/proc/bus/pci", W_OK), EACCES);
    DIR *pdir = opendir("/proc/bus/pci");
    TEST_ASSERT(pdir != NULL);
    closedir(pdir);

    TEST_ASSERT(stat("/proc/bus/pci/devices", &st) == 0 && S_ISREG(st.st_mode) &&
                (st.st_mode & 0777) == 0444 && st.st_ino != 0);
    TEST_ASSERT(lstat("/proc/bus/pci/devices", &st) == 0 && S_ISREG(st.st_mode));
    TEST_ASSERT(statx(AT_FDCWD, "/proc/bus/pci/devices", 0, STATX_BASIC_STATS, &stx) == 0 &&
                S_ISREG(stx.stx_mode) && (stx.stx_mode & 0777) == 0444 && stx.stx_ino != 0);
    TEST_ASSERT(access("/proc/bus/pci/devices", F_OK) == 0);
    TEST_ASSERT(access("/proc/bus/pci/devices", R_OK) == 0);
    TEST_ASSERT_ERRNO(access("/proc/bus/pci/devices", W_OK), EACCES);
    fd = open("/proc/bus/pci/devices", O_RDONLY);
    TEST_ASSERT(fd >= 0 && read(fd, vbuf, 1) == 0);
    close(fd);
    TEST_ASSERT_ERRNO(stat("/proc/bus/nope", &st), EACCES);

    /* Verify /sys/bus/pci and /sys/bus/pci/devices EACCES fallback for libpci sysfs_detect/sysfs_scan */
    if (getenv("TEST_SYS_PCI") != NULL) {
        TEST_ASSERT(stat("/sys/bus/pci", &st) == 0 && S_ISDIR(st.st_mode));
        TEST_ASSERT(access("/sys/bus/pci", R_OK) == 0);
        TEST_ASSERT(access("/sys/bus/pci", R_OK | X_OK) == 0);
        TEST_ASSERT_ERRNO(access("/sys/bus/pci", W_OK), EACCES);
        TEST_ASSERT(stat("/sys/bus/pci/devices", &st) == 0 && S_ISDIR(st.st_mode));
        TEST_ASSERT(access("/sys/bus/pci/devices", R_OK) == 0);
        pdir = opendir("/sys/bus/pci/devices");
        TEST_ASSERT(pdir != NULL);
        closedir(pdir);
    }

    printf("PROC_FALLBACK_OK\n");
    return 0;
}

static int run_linkat_fallback(void) {
    /* Exercised under wrap_android_eacces --deny-linkat where host linkat() returns -EACCES. */
    enum { PAYLOAD_LEN = 10000 };
    unsigned char payload[PAYLOAD_LEN], verify[PAYLOAD_LEN];
    for (size_t i = 0; i < PAYLOAD_LEN; i++) {
        payload[i] = (unsigned char)((i * 37U + 13U) & 0xFFU);
    }

    (void)unlink("/tmp/link_src.bin");
    (void)unlink("/tmp/link_dst1.bin");
    (void)unlink("/tmp/link_dst2.bin");
    (void)unlink("/tmp/link_sym_src");
    (void)unlink("/tmp/link_sym_dst");
    (void)unlink("/tmp/link_sym_follow_dst");
    (void)rmdir("/tmp/link_dir");

    int fd = open("/tmp/link_src.bin", O_CREAT | O_WRONLY | O_TRUNC, 0644);
    TEST_ASSERT(fd >= 0);
    TEST_ASSERT(write(fd, payload, PAYLOAD_LEN) == PAYLOAD_LEN);
    close(fd);

    /* 1. Regular file copy fallback via both link() and linkat() */
    TEST_ASSERT(link("/tmp/link_src.bin", "/tmp/link_dst1.bin") == 0);
    TEST_ASSERT(linkat(AT_FDCWD, "/tmp/link_src.bin", AT_FDCWD, "/tmp/link_dst2.bin", 0) == 0);

    struct stat st_src, st_dst1, st_dst2;
    TEST_ASSERT(stat("/tmp/link_src.bin", &st_src) == 0);
    TEST_ASSERT(stat("/tmp/link_dst1.bin", &st_dst1) == 0);
    TEST_ASSERT(stat("/tmp/link_dst2.bin", &st_dst2) == 0);
    /* Different inodes prove the Android copy fallback ran rather than a kernel hard link */
    TEST_ASSERT(st_dst1.st_ino != st_src.st_ino && st_dst2.st_ino != st_src.st_ino);
    TEST_ASSERT(st_dst1.st_size == PAYLOAD_LEN && st_dst2.st_size == PAYLOAD_LEN);

    fd = open("/tmp/link_dst1.bin", O_RDONLY);
    TEST_ASSERT(fd >= 0 && read(fd, verify, PAYLOAD_LEN) == PAYLOAD_LEN);
    close(fd);
    TEST_ASSERT(memcmp(verify, payload, PAYLOAD_LEN) == 0);

    /* Mutating source must not affect copied destination */
    fd = open("/tmp/link_src.bin", O_WRONLY);
    TEST_ASSERT(fd >= 0);
    unsigned char flip = (unsigned char)(payload[0] ^ 0xFFU);
    TEST_ASSERT(write(fd, &flip, 1) == 1);
    close(fd);
    fd = open("/tmp/link_dst1.bin", O_RDONLY);
    unsigned char first = 0;
    TEST_ASSERT(fd >= 0 && read(fd, &first, 1) == 1 && first == payload[0]);
    close(fd);

    /* 2. Existing destination must fail with -EEXIST */
    TEST_ASSERT_ERRNO(linkat(AT_FDCWD, "/tmp/link_src.bin", AT_FDCWD, "/tmp/link_dst1.bin", 0), EEXIST);

    /* 3. Directory source must fail with -EPERM (never copied) */
    TEST_ASSERT(mkdir("/tmp/link_dir", 0755) == 0);
    TEST_ASSERT_ERRNO(linkat(AT_FDCWD, "/tmp/link_dir", AT_FDCWD, "/tmp/link_dir_dst", 0), EPERM);

    /* 4. Symlink source without AT_SYMLINK_FOLLOW recreates symlink */
    TEST_ASSERT(symlink("/etc/os-release", "/tmp/link_sym_src") == 0);
    TEST_ASSERT(linkat(AT_FDCWD, "/tmp/link_sym_src", AT_FDCWD, "/tmp/link_sym_dst", 0) == 0);
    struct stat lst;
    TEST_ASSERT(lstat("/tmp/link_sym_dst", &lst) == 0 && S_ISLNK(lst.st_mode));
    char target[128] = {0};
    ssize_t tl = readlink("/tmp/link_sym_dst", target, sizeof(target) - 1);
    TEST_ASSERT(tl > 0 && strcmp(target, "/etc/os-release") == 0);

    /* 5. Symlink source WITH AT_SYMLINK_FOLLOW copies target regular file */
    TEST_ASSERT(linkat(AT_FDCWD, "/tmp/link_sym_src", AT_FDCWD, "/tmp/link_sym_follow_dst",
                       AT_SYMLINK_FOLLOW) == 0);
    TEST_ASSERT(lstat("/tmp/link_sym_follow_dst", &lst) == 0 && S_ISREG(lst.st_mode));
    char osbuf[128] = {0};
    fd = open("/tmp/link_sym_follow_dst", O_RDONLY);
    TEST_ASSERT(fd >= 0 && read(fd, osbuf, sizeof(osbuf) - 1) > 0);
    close(fd);
    TEST_ASSERT(strstr(osbuf, "Synthetic Oronix Test RootFS") != NULL);

    /* 6. Missing source returns -ENOENT */
    TEST_ASSERT_ERRNO(linkat(AT_FDCWD, "/tmp/no_such_link_src", AT_FDCWD, "/tmp/no_such_link_dst", 0),
                      ENOENT);

    printf("LINKAT_FALLBACK_OK\n");
    return 0;
}

static int run_tcgets2_fallback(void) {
    /* Exercised under wrap_android_eacces --deny-tcgets2 where TCGETS2/TCSETS*2 return -EACCES. */
    struct sim_termios2 t2;

    /* 1. Real PTY TCGETS2 / TCSETS2 / TCSETSW2 / TCSETSF2 fallback (cold EACCES -> g_tcgets2_denied -> cached path) */
    int ptm = open("/dev/ptmx", O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (ptm >= 0) {
        int unlock = 0;
        unsigned int ptn = 0;
        if (ioctl(ptm, TIOCSPTLCK, &unlock) == 0 && ioctl(ptm, TIOCGPTN, &ptn) == 0) {
            char pts_path[64];
            snprintf(pts_path, sizeof(pts_path), "/dev/pts/%u", ptn);
            int pts = open(pts_path, O_RDWR | O_NOCTTY | O_CLOEXEC);
            if (pts >= 0) {
                memset(&t2, 0, sizeof(t2));
                TEST_ASSERT(syscall(SYS_ioctl, pts, (unsigned long)SIM_TCGETS2, &t2) == 0);
                TEST_ASSERT(t2.c_ispeed == 38400U && t2.c_ospeed == 38400U);

                /* Set BOTHER (0010000) and verify TCSETS2/TCSETSW2/TCSETSF2 map it to B38400 (0000017) */
                t2.c_cflag = (t2.c_cflag & ~0010017U) | 0010000U;
                TEST_ASSERT(syscall(SYS_ioctl, pts, (unsigned long)SIM_TCSETS2, &t2) == 0);
                TEST_ASSERT(syscall(SYS_ioctl, pts, (unsigned long)SIM_TCSETSW2, &t2) == 0);
                TEST_ASSERT(syscall(SYS_ioctl, pts, (unsigned long)SIM_TCSETSF2, &t2) == 0);

                /* Re-read via cached g_tcgets2_denied fast path */
                struct sim_termios2 t2_after;
                memset(&t2_after, 0, sizeof(t2_after));
                TEST_ASSERT(syscall(SYS_ioctl, pts, (unsigned long)SIM_TCGETS2, &t2_after) == 0);
                TEST_ASSERT(t2_after.c_ispeed == 38400U && t2_after.c_ospeed == 38400U);
                TEST_ASSERT((t2_after.c_cflag & 0010017U) == 0000017U);
                close(pts);
            }
        }
        close(ptm);
    }

    int reg_fd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(reg_fd >= 0);

    /* 2. Positive control: NULL arg bypasses lkernel fallback, proving seccomp denies TCGETS2 with EACCES */
    TEST_ASSERT_ERRNO(syscall(SYS_ioctl, reg_fd, (unsigned long)SIM_TCGETS2, 0), EACCES);

    /* 3. Non-TTY regular file: TCGETS2 falls back to TCGETS -> ENOTTY (not EACCES!) */
    memset(&t2, 0xA5, sizeof(t2));
    TEST_ASSERT_ERRNO(syscall(SYS_ioctl, reg_fd, (unsigned long)SIM_TCGETS2, &t2), ENOTTY);

    /* 4. Non-virtual FD isolation: 'E' ioctl still returns ENOTTY after g_tcgets2_denied is armed */
    int ver = 0;
    TEST_ASSERT_ERRNO(ioctl(reg_fd, SIM_EVIOCGVERSION, &ver), ENOTTY);
    close(reg_fd);

    printf("TCGETS2_FALLBACK_OK\n");
    return 0;
}

static void verify_synthetic_rtm_getlink(int use_32b_req) {
    int fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
    TEST_ASSERT(fd >= 0);

    /* Non-anonymous bind (nl_groups != 0) must still return EACCES from wrapper */
    struct sockaddr_nl bad_bind;
    memset(&bad_bind, 0, sizeof(bad_bind));
    bad_bind.nl_family = AF_NETLINK;
    bad_bind.nl_groups = 1;
    TEST_ASSERT_ERRNO(bind(fd, (struct sockaddr *)&bad_bind, sizeof(bad_bind)), EACCES);

    /* Anonymous bind (nl_pid=0, nl_groups=0) succeeds via lkernel g_nl_bind_denied workaround */
    struct sockaddr_nl sa;
    memset(&sa, 0, sizeof(sa));
    sa.nl_family = AF_NETLINK;
    TEST_ASSERT(bind(fd, (struct sockaddr *)&sa, sizeof(sa)) == 0);

    /* getsockname must synthesize nl_pid == getpid() when kernel bind was skipped */
    struct sockaddr_nl gsa;
    memset(&gsa, 0, sizeof(gsa));
    socklen_t gslen = sizeof(gsa);
    TEST_ASSERT(getsockname(fd, (struct sockaddr *)&gsa, &gslen) == 0);
    TEST_ASSERT(gsa.nl_family == AF_NETLINK && gsa.nl_pid == (uint32_t)getpid());

    struct sockaddr_nl dst;
    memset(&dst, 0, sizeof(dst));
    dst.nl_family = AF_NETLINK;

    const uint32_t seq = 0x12345U;
    if (use_32b_req) {
        struct {
            struct nlmsghdr nh;
            struct ifinfomsg ifi;
        } req;
        _Static_assert(sizeof(req) == 32, "32B RTM_GETLINK req size mismatch");
        memset(&req, 0, sizeof(req));
        req.nh.nlmsg_len = sizeof(req);
        req.nh.nlmsg_type = RTM_GETLINK;
        req.nh.nlmsg_flags = NLM_F_REQUEST | NLM_F_DUMP;
        req.nh.nlmsg_seq = seq;
        TEST_ASSERT(sendto(fd, &req, sizeof(req), 0, (struct sockaddr *)&dst, sizeof(dst)) ==
                    (ssize_t)sizeof(req));
    } else {
        struct {
            struct nlmsghdr nh;
            struct rtgenmsg rtg;
        } req;
        memset(&req, 0, sizeof(req));
        req.nh.nlmsg_len = sizeof(req);
        req.nh.nlmsg_type = RTM_GETLINK;
        req.nh.nlmsg_flags = NLM_F_REQUEST | NLM_F_DUMP;
        req.nh.nlmsg_seq = seq;
        req.rtg.rtgen_family = AF_UNSPEC;
        TEST_ASSERT(sendto(fd, &req, sizeof(req), 0, (struct sockaddr *)&dst, sizeof(dst)) ==
                    (ssize_t)sizeof(req));
    }

    /* Probe total length via MSG_PEEK | MSG_TRUNC, then consume full synthetic dump */
    unsigned char peek_byte = 0;
    struct iovec piov = { &peek_byte, 1 };
    struct msghdr pmh;
    memset(&pmh, 0, sizeof(pmh));
    pmh.msg_iov = &piov;
    pmh.msg_iovlen = 1;
    ssize_t peek_len = recvmsg(fd, &pmh, MSG_PEEK | MSG_TRUNC);
    TEST_ASSERT(peek_len > (ssize_t)sizeof(struct nlmsghdr));

    unsigned char buf[4096];
    struct sockaddr_nl from;
    memset(&from, 0xCC, sizeof(from));
    struct iovec iov = { buf, sizeof(buf) };
    struct msghdr mh;
    memset(&mh, 0, sizeof(mh));
    mh.msg_name = &from;
    mh.msg_namelen = sizeof(from);
    mh.msg_iov = &iov;
    mh.msg_iovlen = 1;
    ssize_t nr = recvmsg(fd, &mh, 0);
    TEST_ASSERT(nr == peek_len && from.nl_family == AF_NETLINK);

    int saw_lo = 0, saw_done = 0, saw_mac = 0;
    size_t off = 0;
    while (off + sizeof(struct nlmsghdr) <= (size_t)nr) {
        struct nlmsghdr h;
        memcpy(&h, buf + off, sizeof(h));
        TEST_ASSERT(h.nlmsg_len >= sizeof(h) && h.nlmsg_len <= (size_t)nr - off);
        TEST_ASSERT(h.nlmsg_seq == seq && h.nlmsg_pid == (uint32_t)getpid());
        if (h.nlmsg_type == RTM_NEWLINK) {
            TEST_ASSERT(h.nlmsg_len >= sizeof(h) + sizeof(struct ifinfomsg));
            struct ifinfomsg ifi;
            memcpy(&ifi, buf + off + sizeof(h), sizeof(ifi));
            size_t aoff = sizeof(h) + sizeof(ifi);
            while (aoff + sizeof(struct rtattr) <= h.nlmsg_len) {
                struct rtattr rta;
                memcpy(&rta, buf + off + aoff, sizeof(rta));
                TEST_ASSERT(rta.rta_len >= sizeof(rta) && aoff + rta.rta_len <= h.nlmsg_len);
                if (rta.rta_type == IFLA_IFNAME && ifi.ifi_index == 1) {
                    const char *nm = (const char *)(buf + off + aoff + sizeof(rta));
                    if (strcmp(nm, "lo") == 0) saw_lo = 1;
                }
                if (rta.rta_type == IFLA_ADDRESS) saw_mac = 1;
                size_t step = (rta.rta_len + 3U) & ~3U;
                if (step == 0 || aoff + step > h.nlmsg_len) break;
                aoff += step;
            }
        } else if (h.nlmsg_type == NLMSG_DONE) {
            saw_done = 1;
            break;
        }
        size_t step = (h.nlmsg_len + 3U) & ~3U;
        if (step == 0 || off + step > (size_t)nr) break;
        off += step;
    }
    TEST_ASSERT(saw_lo == 1 && saw_done == 1 && saw_mac == 0);
    close(fd);
}

static int run_netlink_fallback(void) {
    /* Exercised under wrap_android_eacces --deny-netlink-all */
    verify_synthetic_rtm_getlink(0);

    /* glibc if_nameindex() must succeed via synthetic RTM_GETLINK and include loopback "lo" */
    struct if_nameindex *ni = if_nameindex();
    TEST_ASSERT(ni != NULL);
    int found_lo = 0;
    for (size_t i = 0; ni[i].if_index != 0 || ni[i].if_name != NULL; i++) {
        if (ni[i].if_index == 1 && ni[i].if_name && strcmp(ni[i].if_name, "lo") == 0) {
            found_lo = 1;
        }
    }
    if_freenameindex(ni);
    TEST_ASSERT(found_lo == 1);

    printf("NETLINK_FALLBACK_OK\n");
    return 0;
}

static int run_netlink_getlink32(void) {
    /* Exercised under wrap_android_eacces --deny-netlink-getlink32 (allows internal 20B RTM_GETADDR) */
    verify_synthetic_rtm_getlink(1);

    /* getifaddrs() also succeeds when bind is denied and RTM_GETADDR is permitted */
    struct ifaddrs *ifa = NULL;
    TEST_ASSERT(getifaddrs(&ifa) == 0);
    if (ifa) freeifaddrs(ifa);

    printf("NETLINK_GETLINK32_OK\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--proc-fallback") == 0) return run_proc_fallback();
    if (argc >= 2 && strcmp(argv[1], "--linkat-fallback") == 0) return run_linkat_fallback();
    if (argc >= 2 && strcmp(argv[1], "--tcgets2-fallback") == 0) return run_tcgets2_fallback();
    if (argc >= 2 && strcmp(argv[1], "--netlink-fallback") == 0) return run_netlink_fallback();
    if (argc >= 2 && strcmp(argv[1], "--netlink-getlink32") == 0) return run_netlink_getlink32();
    return run_baseline();
}
