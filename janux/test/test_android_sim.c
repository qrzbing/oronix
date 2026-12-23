#define _GNU_SOURCE
#include "harness.h"

#include <dirent.h>
#include <ifaddrs.h>
#include <linux/filter.h>
#include <linux/futex.h>
#include <linux/netlink.h>
#include <linux/rtnetlink.h>
#include <linux/seccomp.h>
#include <net/if.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stddef.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <ucontext.h>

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

    /* Native Linux zero-trap verification: janux BPF must not trap set/get_robust_list.
     * Fill a 32 KiB sigaltstack with 0xAA; any SIGSYS writes a signal frame onto it. */
    unsigned char *astk = mmap(NULL, 32768, PROT_READ | PROT_WRITE,
                               MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    TEST_ASSERT(astk != MAP_FAILED);
    stack_t nss = { .ss_sp = astk, .ss_flags = 0, .ss_size = 32768 };
    TEST_ASSERT(sigaltstack(&nss, NULL) == 0);

    memset(astk, 0xAA, 32768);
    struct robust_list_head *rh = NULL;
    size_t rlen = 0;
    TEST_ASSERT(syscall(SYS_get_robust_list, 0, &rh, &rlen) == 0);
    TEST_ASSERT(rh != NULL && rlen == sizeof(struct robust_list_head));
    TEST_ASSERT(syscall(SYS_set_robust_list, rh, rlen) == 0);

    size_t touched = 0;
    for (size_t i = 0; i < 32768; i++) {
        if (astk[i] != 0xAA) touched++;
    }
    TEST_ASSERT(touched == 0);

    /* Positive control: genuinely trapped syscall must write a SIGSYS frame onto astk */
    TEST_ASSERT(syscall(SYS_faccessat, AT_FDCWD, "/etc/os-release", F_OK) == 0);
    for (size_t i = 0; i < 32768; i++) {
        if (astk[i] != 0xAA) touched++;
    }
    TEST_ASSERT(touched > 0);

    stack_t dss = { .ss_sp = NULL, .ss_flags = SS_DISABLE, .ss_size = 0 };
    TEST_ASSERT(sigaltstack(&dss, NULL) == 0);
    TEST_ASSERT(munmap(astk, 32768) == 0);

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

    /* 2. Positive control: NULL arg bypasses janux fallback, proving seccomp denies TCGETS2 with EACCES */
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

    /* Anonymous bind (nl_pid=0, nl_groups=0) succeeds via janux g_nl_bind_denied workaround */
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

/* --- Robust list Zygote SECCOMP_RET_TRAP fallback tests --- */

struct robust_iso_worker {
    pthread_barrier_t *b_check;
    pthread_barrier_t *b_done;
    pid_t tid;
    struct robust_list_head *init_head;
    size_t init_len;
    struct robust_list_head custom_head;
};

static void *robust_iso_thread(void *arg) {
    struct robust_iso_worker *w = (struct robust_iso_worker *)arg;
    w->tid = (pid_t)syscall(SYS_gettid);
    w->init_head = NULL;
    w->init_len = 0;
    TEST_ASSERT(syscall(SYS_get_robust_list, 0, &w->init_head, &w->init_len) == 0);
    TEST_ASSERT(w->init_head != NULL && w->init_len == sizeof(struct robust_list_head));
    TEST_ASSERT(w->init_head->futex_offset == -32);

    /* Overwrite with custom head, read back, then restore glibc head */
    memset(&w->custom_head, 0, sizeof(w->custom_head));
    w->custom_head.list.next = &w->custom_head.list;
    w->custom_head.futex_offset = -32;
    TEST_ASSERT(syscall(SYS_set_robust_list, &w->custom_head, sizeof(w->custom_head)) == 0);
    struct robust_list_head *h = NULL;
    size_t l = 0;
    TEST_ASSERT(syscall(SYS_get_robust_list, 0, &h, &l) == 0 && h == &w->custom_head && l == 24);
    TEST_ASSERT(syscall(SYS_set_robust_list, w->init_head, sizeof(struct robust_list_head)) == 0);
    h = NULL;
    l = 0;
    TEST_ASSERT(syscall(SYS_get_robust_list, 0, &h, &l) == 0 && h == w->init_head && l == 24);

    pthread_barrier_wait(w->b_check);
    pthread_barrier_wait(w->b_done);
    return NULL;
}

static void *robust_churn_thread(void *arg) {
    (void)arg;
    struct robust_list_head *h = NULL;
    size_t l = 0;
    TEST_ASSERT(syscall(SYS_get_robust_list, 0, &h, &l) == 0);
    TEST_ASSERT(h != NULL && l == sizeof(struct robust_list_head));
    return (void *)1;
}

struct robust_hammer_ctx {
    volatile int ready;
    volatile int stop;
    volatile pid_t first_tid;
};

static void *robust_hammer_thread(void *arg) {
    struct robust_hammer_ctx *ctx = (struct robust_hammer_ctx *)arg;
    pid_t tid = (pid_t)syscall(SYS_gettid);
    pid_t expected = 0;
    __atomic_compare_exchange_n(&ctx->first_tid, &expected, tid, 0, __ATOMIC_RELEASE, __ATOMIC_RELAXED);

    struct robust_list_head local_h;
    local_h.list.next = &local_h.list;
    local_h.futex_offset = -32;
    local_h.list_op_pending = NULL;

    __atomic_fetch_add(&ctx->ready, 1, __ATOMIC_RELEASE);
    while (!__atomic_load_n(&ctx->stop, __ATOMIC_ACQUIRE)) {
        struct robust_list_head *h = NULL;
        size_t l = 0;
        (void)syscall(SYS_set_robust_list, &local_h, sizeof(local_h));
        (void)syscall(SYS_get_robust_list, 0, &h, &l);
        (void)syscall(SYS_set_robust_list, NULL, sizeof(local_h));
        (void)syscall(SYS_set_robust_list, &local_h, sizeof(local_h));
    }
    return NULL;
}

static void wait_tid_reaped(pid_t pid, pid_t tid) {
    for (int i = 0; i < 500; i++) {
        errno = 0;
        if (syscall(SYS_tgkill, pid, tid, 0) == -1 && errno == ESRCH) return;
        struct timespec ts = { 0, 1000000L };
        nanosleep(&ts, NULL);
    }
}

static __attribute__((noinline)) void test_vfork_robust(void) {
    pid_t vp = vfork();
    if (vp == 0) {
        struct robust_list_head *vh = (struct robust_list_head *)0x1;
        size_t vl = 0;
        long rc = syscall(SYS_get_robust_list, 0, &vh, &vl);
        if (rc != 0 || vh != NULL || vl != sizeof(struct robust_list_head)) _exit(21);
        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(vp > 0 && waitpid(vp, &st, 0) == vp && WIFEXITED(st) && WEXITSTATUS(st) == 0);
}

static void *g_robust_guard_page;
static size_t g_robust_guard_size;
static volatile sig_atomic_t g_robust_guard_faults;
static volatile long g_robust_sig_rc;
static struct robust_list_head *volatile g_robust_sig_head;
static volatile size_t g_robust_sig_len;

static void robust_guard_segv_fn(int sig, siginfo_t *info, void *uctx) {
    (void)sig;
    (void)uctx;
    uintptr_t addr = (uintptr_t)(info ? info->si_addr : NULL);
    uintptr_t base = (uintptr_t)g_robust_guard_page;
    size_t sz = g_robust_guard_size;
    if (base && sz && addr >= base && addr < base + sz) {
        /* Re-entrantly invoke get_robust_list before unprotecting page:
         * deterministically deadlocks if g_robust_lock was still held on fault. */
        struct robust_list_head *sh = NULL;
        size_t sl = 0;
        g_robust_sig_rc = syscall(SYS_get_robust_list, 0, &sh, &sl);
        g_robust_sig_head = sh;
        g_robust_sig_len = sl;
        if (mprotect(g_robust_guard_page, sz, PROT_READ | PROT_WRITE) == 0) {
            g_robust_guard_faults++;
            return;
        }
    }
    _exit(98);
}

static volatile sig_atomic_t g_robust_sigsys_cnt;
static volatile int g_robust_si_code;
static volatile int g_robust_si_errno;
static volatile int g_robust_si_syscall;

static void robust_guest_sigsys_fn(int sig, siginfo_t *info, void *uctx) {
    (void)sig;
    if (!info || !uctx) _exit(97);
    g_robust_sigsys_cnt++;
    g_robust_si_code = info->si_code;
    g_robust_si_errno = info->si_errno;
    g_robust_si_syscall = info->si_syscall;
    ucontext_t *uc = (ucontext_t *)uctx;
#if defined(__x86_64__)
    uc->uc_mcontext.gregs[REG_RAX] = -EACCES;
#elif defined(__aarch64__)
    uc->uc_mcontext.regs[0] = (uint64_t)(long)-EACCES;
#else
#error "Unsupported architecture"
#endif
}

static int run_robust_post_exec(const char *old_tid_str) {
    struct robust_list_head *h = NULL;
    size_t l = 0;
    TEST_ASSERT(syscall(SYS_get_robust_list, 0, &h, &l) == 0);
    TEST_ASSERT(h != NULL && l == sizeof(struct robust_list_head) && l == 24);
    TEST_ASSERT(h->futex_offset == -32);

    pid_t old_tid = (pid_t)atoi(old_tid_str);
    TEST_ASSERT(old_tid > 0);
    wait_tid_reaped(getpid(), old_tid);
    TEST_ASSERT_ERRNO(syscall(SYS_get_robust_list, old_tid, &h, &l), ESRCH);
    return 0;
}

static int run_robust_list_fallback(void) {
    /* Exercised under wrap_android_eacces --trap-robust-list (SECCOMP_RET_TRAP data=0). */

    /* 1. Steam exact startup check (before any manual set_robust_list) */
    struct robust_list_head *orig_head = NULL;
    size_t len = 0;
    TEST_ASSERT(syscall(SYS_get_robust_list, 0, &orig_head, &len) == 0);
    TEST_ASSERT(orig_head != NULL && len == sizeof(struct robust_list_head) && len == 24);
    TEST_ASSERT(orig_head->futex_offset == -32);
    TEST_ASSERT(orig_head->list.next == &orig_head->list);

    pid_t self_pid = getpid();
    pid_t self_tid = (pid_t)syscall(SYS_gettid);
    struct robust_list_head *h = NULL;
    size_t l = 0;
    TEST_ASSERT(syscall(SYS_get_robust_list, self_tid, &h, &l) == 0);
    TEST_ASSERT(h == orig_head && l == 24);

    /* 2. Kernel ABI & error semantics */
    static const size_t bad_lens[] = { 0, 23, 25, (size_t)-1 };
    for (size_t i = 0; i < sizeof(bad_lens) / sizeof(bad_lens[0]); i++) {
        TEST_ASSERT_ERRNO(syscall(SYS_set_robust_list, orig_head, bad_lens[i]), EINVAL);
    }

    TEST_ASSERT(syscall(SYS_set_robust_list, NULL, sizeof(struct robust_list_head)) == 0);
    h = (struct robust_list_head *)0x1;
    l = 0;
    TEST_ASSERT(syscall(SYS_get_robust_list, 0, &h, &l) == 0 && h == NULL && l == 24);
    /* Deleting an already-absent entry is a benign no-op */
    TEST_ASSERT(syscall(SYS_set_robust_list, NULL, sizeof(struct robust_list_head)) == 0);
    TEST_ASSERT(syscall(SYS_set_robust_list, orig_head, sizeof(struct robust_list_head)) == 0);
    h = NULL;
    l = 0;
    TEST_ASSERT(syscall(SYS_get_robust_list, 0, &h, &l) == 0 && h == orig_head && l == 24);

    /* PID validation MUST run before NULL output pointer check */
    TEST_ASSERT_ERRNO(syscall(SYS_get_robust_list, -1, NULL, NULL), ESRCH);
    TEST_ASSERT_ERRNO(syscall(SYS_get_robust_list, 99999999, NULL, NULL), ESRCH);

    TEST_ASSERT_ERRNO(syscall(SYS_get_robust_list, 0, NULL, &l), EFAULT);
    TEST_ASSERT_ERRNO(syscall(SYS_get_robust_list, 0, &h, NULL), EFAULT);
    TEST_ASSERT_ERRNO(syscall(SYS_get_robust_list, 0, NULL, NULL), EFAULT);

    /* Live separate child process PID -> -EPERM (even with NULL pointers) */
    int pfd[2];
    TEST_ASSERT(pipe(pfd) == 0);
    pid_t other = fork();
    if (other == 0) {
        close(pfd[1]);
        char ch = 0;
        if (read(pfd[0], &ch, 1) < 0) _exit(1);
        close(pfd[0]);
        _exit(0);
    }
    TEST_ASSERT(other > 0);
    close(pfd[0]);
    TEST_ASSERT_ERRNO(syscall(SYS_get_robust_list, other, &h, &l), EPERM);
    TEST_ASSERT_ERRNO(syscall(SYS_get_robust_list, other, NULL, NULL), EPERM);
    close(pfd[1]);
    int st = 0;
    TEST_ASSERT(waitpid(other, &st, 0) == other && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* 3. Multi-threaded isolation & dead-TID expiry */
    {
        enum { NWORK = 16 };
        pthread_barrier_t b_check, b_done;
        TEST_ASSERT(pthread_barrier_init(&b_check, NULL, NWORK + 1) == 0);
        TEST_ASSERT(pthread_barrier_init(&b_done, NULL, NWORK + 1) == 0);
        pthread_t th[NWORK];
        struct robust_iso_worker ws[NWORK];
        for (int i = 0; i < NWORK; i++) {
            memset(&ws[i], 0, sizeof(ws[i]));
            ws[i].b_check = &b_check;
            ws[i].b_done = &b_done;
            TEST_ASSERT(pthread_create(&th[i], NULL, robust_iso_thread, &ws[i]) == 0);
        }
        pthread_barrier_wait(&b_check);
        for (int i = 0; i < NWORK; i++) {
            TEST_ASSERT(ws[i].tid > 0 && ws[i].init_head != NULL && ws[i].init_head != orig_head);
            for (int j = 0; j < i; j++) {
                TEST_ASSERT(ws[i].init_head != ws[j].init_head);
                TEST_ASSERT(ws[i].tid != ws[j].tid);
            }
            h = NULL;
            l = 0;
            TEST_ASSERT(syscall(SYS_get_robust_list, ws[i].tid, &h, &l) == 0);
            TEST_ASSERT(h == ws[i].init_head && l == 24);
        }
        pthread_barrier_wait(&b_done);
        for (int i = 0; i < NWORK; i++) {
            TEST_ASSERT(pthread_join(th[i], NULL) == 0);
        }
        for (int i = 0; i < NWORK; i++) {
            wait_tid_reaped(self_pid, ws[i].tid);
            TEST_ASSERT_ERRNO(syscall(SYS_get_robust_list, ws[i].tid, &h, &l), ESRCH);
        }
        pthread_barrier_destroy(&b_check);
        pthread_barrier_destroy(&b_done);
    }

    /* 4. Dead-TID reclamation past capacity (4200 > ROBUST_TBL_CAP = 4096) */
    {
        enum { TOTAL_CHURN = 4200, BATCH = 16 };
        pthread_attr_t attr;
        TEST_ASSERT(pthread_attr_init(&attr) == 0);
        size_t stksz = 65536;
        long pmin = sysconf(_SC_THREAD_STACK_MIN);
        if (pmin > 0 && (size_t)pmin > stksz) stksz = (size_t)pmin;
        TEST_ASSERT(pthread_attr_setstacksize(&attr, stksz) == 0);

        for (int done = 0; done < TOTAL_CHURN; ) {
            int n = (TOTAL_CHURN - done < BATCH) ? (TOTAL_CHURN - done) : BATCH;
            pthread_t th[BATCH];
            for (int i = 0; i < n; i++) {
                TEST_ASSERT(pthread_create(&th[i], &attr, robust_churn_thread, NULL) == 0);
            }
            for (int i = 0; i < n; i++) {
                void *res = NULL;
                TEST_ASSERT(pthread_join(th[i], &res) == 0 && res == (void *)1);
            }
            done += n;
        }
        /* Main thread's entry must survive reaping intact */
        h = NULL;
        l = 0;
        TEST_ASSERT(syscall(SYS_get_robust_list, 0, &h, &l) == 0 && h == orig_head && l == 24);
        /* One more fresh post-churn thread must succeed */
        pthread_t post_th;
        void *post_res = NULL;
        TEST_ASSERT(pthread_create(&post_th, &attr, robust_churn_thread, NULL) == 0);
        TEST_ASSERT(pthread_join(post_th, &post_res) == 0 && post_res == (void *)1);
        pthread_attr_destroy(&attr);
    }

    /* 5. Fork / raw clone / concurrent lock-theft / vfork safety */
    {
        /* 5a. glibc fork() */
        pid_t fp = fork();
        if (fp == 0) {
            struct robust_list_head *fh = NULL;
            size_t fl = 0;
            if (syscall(SYS_get_robust_list, 0, &fh, &fl) != 0 || fh == NULL || fl != 24) _exit(11);
            errno = 0;
            if (syscall(SYS_get_robust_list, self_pid, &fh, &fl) != -1 || errno != EPERM) _exit(12);
            _exit(0);
        }
        TEST_ASSERT(fp > 0 && waitpid(fp, &st, 0) == fp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        /* 5b. Raw clone(SIGCHLD) -> lazy PID wipe yields head == NULL */
        pid_t cp = (pid_t)syscall(SYS_clone, SIGCHLD, 0, 0, 0, 0);
        if (cp == 0) {
            struct robust_list_head *ch = (struct robust_list_head *)0x1;
            size_t cl = 0;
            if (syscall(SYS_get_robust_list, 0, &ch, &cl) != 0 || ch != NULL || cl != 24) _exit(13);
            struct robust_list_head lh;
            lh.list.next = &lh.list;
            lh.futex_offset = -32;
            lh.list_op_pending = NULL;
            if (syscall(SYS_set_robust_list, &lh, sizeof(lh)) != 0) _exit(14);
            ch = NULL;
            cl = 0;
            if (syscall(SYS_get_robust_list, 0, &ch, &cl) != 0 || ch != &lh || cl != 24) _exit(15);
            _exit(0);
        }
        TEST_ASSERT(cp > 0 && waitpid(cp, &st, 0) == cp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        /* 5c. Concurrent lock-theft stress across 20 forks while 4 siblings hammer table */
        struct robust_hammer_ctx hctx = { 0, 0, 0 };
        pthread_t hth[4];
        for (int i = 0; i < 4; i++) {
            TEST_ASSERT(pthread_create(&hth[i], NULL, robust_hammer_thread, &hctx) == 0);
        }
        while (__atomic_load_n(&hctx.ready, __ATOMIC_ACQUIRE) < 4) sched_yield();
        for (int iter = 0; iter < 20; iter++) {
            int raw_clone = (iter & 1);
            pid_t sp = raw_clone ? (pid_t)syscall(SYS_clone, SIGCHLD, 0, 0, 0, 0) : fork();
            if (sp == 0) {
                struct robust_list_head *sh = (struct robust_list_head *)0x1;
                size_t sl = 0;
                if (syscall(SYS_get_robust_list, 0, &sh, &sl) != 0 || sl != 24) _exit(16);
                if (raw_clone && sh != NULL) _exit(17);
                if (!raw_clone && sh == NULL) _exit(18);
                struct robust_list_head lh;
                lh.list.next = &lh.list;
                lh.futex_offset = -32;
                lh.list_op_pending = NULL;
                if (syscall(SYS_set_robust_list, &lh, sizeof(lh)) != 0) _exit(19);
                _exit(0);
            }
            TEST_ASSERT(sp > 0 && waitpid(sp, &st, 0) == sp && WIFEXITED(st) && WEXITSTATUS(st) == 0);
        }
        __atomic_store_n(&hctx.stop, 1, __ATOMIC_RELEASE);
        for (int i = 0; i < 4; i++) TEST_ASSERT(pthread_join(hth[i], NULL) == 0);

        /* 5d. vfork() child reset + parent preservation */
        test_vfork_robust();
        h = NULL;
        l = 0;
        TEST_ASSERT(syscall(SYS_get_robust_list, 0, &h, &l) == 0 && h == orig_head && l == 24);
    }

    /* 6. Multithreaded execve() reset */
    for (int iter = 0; iter < 3; iter++) {
        pid_t ep = fork();
        if (ep == 0) {
            struct robust_hammer_ctx ectx = { 0, 0, 0 };
            pthread_t eth[4];
            for (int i = 0; i < 4; i++) {
                TEST_ASSERT(pthread_create(&eth[i], NULL, robust_hammer_thread, &ectx) == 0);
            }
            while (__atomic_load_n(&ectx.ready, __ATOMIC_ACQUIRE) < 4) sched_yield();
            pid_t sib_tid = __atomic_load_n(&ectx.first_tid, __ATOMIC_ACQUIRE);
            TEST_ASSERT(sib_tid > 0);
            char tid_buf[32];
            snprintf(tid_buf, sizeof(tid_buf), "%d", (int)sib_tid);
            char *ea[] = { "/bin/test_android_sim", "--robust-post-exec", tid_buf, NULL };
            execv("/bin/test_android_sim", ea);
            _exit(127);
        }
        TEST_ASSERT(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 0);
    }

    /* 7. PAGE_GUARD / SIGSEGV unlocked-write proof */
    {
        long pgl = sysconf(_SC_PAGESIZE);
        size_t pgsz = (pgl > 0) ? (size_t)pgl : 4096U;
        void *pg = mmap(NULL, pgsz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        TEST_ASSERT(pg != MAP_FAILED);
        g_robust_guard_page = pg;
        g_robust_guard_size = pgsz;
        g_robust_guard_faults = 0;
        g_robust_sig_rc = -1;
        g_robust_sig_head = NULL;
        g_robust_sig_len = 0;

        struct sigaction segv_sa, segv_old;
        memset(&segv_sa, 0, sizeof(segv_sa));
        segv_sa.sa_sigaction = robust_guard_segv_fn;
        segv_sa.sa_flags = SA_SIGINFO;
        TEST_ASSERT(sigaction(SIGSEGV, &segv_sa, &segv_old) == 0);
        TEST_ASSERT(mprotect(pg, pgsz, PROT_NONE) == 0);

        struct robust_list_head **head_out = (struct robust_list_head **)pg;
        size_t *len_out = (size_t *)((char *)pg + 64);
        TEST_ASSERT(syscall(SYS_get_robust_list, 0, head_out, len_out) == 0);
        TEST_ASSERT(g_robust_guard_faults == 1);
        TEST_ASSERT(*head_out == orig_head && *len_out == 24);
        TEST_ASSERT(g_robust_sig_rc == 0 && g_robust_sig_head == orig_head && g_robust_sig_len == 24);

        TEST_ASSERT(sigaction(SIGSEGV, &segv_old, NULL) == 0);
        g_robust_guard_page = NULL;
        g_robust_guard_size = 0;
        TEST_ASSERT(munmap(pg, pgsz) == 0);
    }

    /* 8. Nested guest seccomp BPF priority under --trap-robust-list */
    {
        /* 8a. Guest BPF SECCOMP_RET_ERRNO | EPERM on SYS_get_robust_list */
        pid_t bp = fork();
        if (bp == 0) {
            struct sock_filter flt[] = {
                BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_get_robust_list, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            };
            struct sock_fprog pr = { .len = (unsigned short)(sizeof(flt) / sizeof(flt[0])), .filter = flt };
            TEST_ASSERT(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr) == 0);
            struct robust_list_head *bh = NULL;
            size_t bl = 0;
            TEST_ASSERT_ERRNO(syscall(SYS_get_robust_list, 0, &bh, &bl), EPERM);
            TEST_ASSERT(syscall(SYS_set_robust_list, orig_head, sizeof(struct robust_list_head)) == 0);
            _exit(0);
        }
        TEST_ASSERT(bp > 0 && waitpid(bp, &st, 0) == bp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

        /* 8b. Guest SIGSYS handler + SECCOMP_RET_TRAP | 42 on SYS_get_robust_list */
        bp = fork();
        if (bp == 0) {
            struct sigaction gsa;
            memset(&gsa, 0, sizeof(gsa));
            gsa.sa_sigaction = robust_guest_sigsys_fn;
            gsa.sa_flags = SA_SIGINFO | SA_NODEFER;
            TEST_ASSERT(sigaction(SIGSYS, &gsa, NULL) == 0);
            struct sock_filter flt[] = {
                BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
                BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_get_robust_list, 0, 1),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP | 42),
                BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
            };
            struct sock_fprog pr = { .len = (unsigned short)(sizeof(flt) / sizeof(flt[0])), .filter = flt };
            TEST_ASSERT(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr) == 0);
            g_robust_sigsys_cnt = 0;
            struct robust_list_head *bh = NULL;
            size_t bl = 0;
            TEST_ASSERT_ERRNO(syscall(SYS_get_robust_list, 0, &bh, &bl), EACCES);
            TEST_ASSERT(g_robust_sigsys_cnt == 1);
            TEST_ASSERT(g_robust_si_code == 1 /* SYS_SECCOMP */);
            TEST_ASSERT(g_robust_si_errno == 42);
            TEST_ASSERT(g_robust_si_syscall == SYS_get_robust_list);
            _exit(0);
        }
        TEST_ASSERT(bp > 0 && waitpid(bp, &st, 0) == bp && WIFEXITED(st) && WEXITSTATUS(st) == 0);
    }

    printf("ROBUST_LIST_FALLBACK_OK\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--proc-fallback") == 0) return run_proc_fallback();
    if (argc >= 2 && strcmp(argv[1], "--linkat-fallback") == 0) return run_linkat_fallback();
    if (argc >= 2 && strcmp(argv[1], "--tcgets2-fallback") == 0) return run_tcgets2_fallback();
    if (argc >= 2 && strcmp(argv[1], "--netlink-fallback") == 0) return run_netlink_fallback();
    if (argc >= 2 && strcmp(argv[1], "--netlink-getlink32") == 0) return run_netlink_getlink32();
    if (argc >= 2 && strcmp(argv[1], "--robust-list-fallback") == 0) return run_robust_list_fallback();
    if (argc >= 3 && strcmp(argv[1], "--robust-post-exec") == 0) return run_robust_post_exec(argv[2]);
    return run_baseline();
}
