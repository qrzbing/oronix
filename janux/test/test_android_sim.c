#define _GNU_SOURCE
#include "harness.h"

#include <arpa/inet.h>
#include <dirent.h>
#include <ifaddrs.h>
#include <linux/falloc.h>
#include <linux/filter.h>
#include <linux/futex.h>
#include <linux/netlink.h>
#include <linux/rtnetlink.h>
#include <linux/seccomp.h>
#include <net/if.h>
#include <netinet/in.h>
#include <poll.h>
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
#ifndef NETLINK_SOCK_DIAG
#define NETLINK_SOCK_DIAG 4
#endif
#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 1U
#endif
#ifndef MFD_ALLOW_SEALING
#define MFD_ALLOW_SEALING 2U
#endif
#ifndef F_ADD_SEALS
#define F_ADD_SEALS 1033
#endif
#ifndef F_GET_SEALS
#define F_GET_SEALS 1034
#endif
#ifndef F_SEAL_SEAL
#define F_SEAL_SEAL 0x0001
#endif
#ifndef F_SEAL_SHRINK
#define F_SEAL_SHRINK 0x0002
#endif
#ifndef F_SEAL_GROW
#define F_SEAL_GROW 0x0004
#endif
#ifndef F_SEAL_WRITE
#define F_SEAL_WRITE 0x0008
#endif
#ifndef F_SEAL_FUTURE_WRITE
#define F_SEAL_FUTURE_WRITE 0x0010
#endif
#ifndef FALLOC_FL_KEEP_SIZE
#define FALLOC_FL_KEEP_SIZE 0x01
#endif
#ifndef FALLOC_FL_PUNCH_HOLE
#define FALLOC_FL_PUNCH_HOLE 0x02
#endif
#ifndef O_PATH
#define O_PATH 010000000
#endif
#ifndef SYS_copy_file_range
#if defined(__aarch64__)
#define SYS_copy_file_range 285
#else
#define SYS_copy_file_range 326
#endif
#endif
#define SIM_SYS_pidfd_send_signal       424
#define SIM_SYS_pidfd_open              434
#define SIM_SYS_close_range             436
#define SIM_SYS_pidfd_getfd             438
#define SIM_SYS_process_madvise         440
#define SIM_SYS_epoll_pwait2            441
#define SIM_SYS_landlock_create_ruleset 444
#define SIM_SYS_landlock_add_rule       445
#define SIM_SYS_landlock_restrict_self  446
#define SIM_SYS_memfd_secret            447
#define SIM_SYS_futex_waitv             449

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

static void fill_pattern(unsigned char *buf, size_t len, unsigned int seed) {
    for (size_t i = 0; i < len; i++) {
        buf[i] = (unsigned char)(((i * 37U + (i >> 8) * 17U + seed) ^ (i >> 16)) & 0xFFU);
    }
}

static void write_all_fd(int fd, const unsigned char *buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, buf + off, len - off);
        TEST_ASSERT(n > 0);
        off += (size_t)n;
    }
}

static void verify_file_exact(const char *path, const unsigned char *expected, size_t len) {
    int fd = open(path, O_RDONLY);
    TEST_ASSERT(fd >= 0);
    unsigned char chunk[8192];
    size_t off = 0;
    while (off < len) {
        size_t want = len - off;
        if (want > sizeof(chunk)) want = sizeof(chunk);
        ssize_t n = read(fd, chunk, want);
        TEST_ASSERT(n > 0);
        TEST_ASSERT(memcmp(chunk, expected + off, (size_t)n) == 0);
        off += (size_t)n;
    }
    unsigned char extra = 0;
    TEST_ASSERT(read(fd, &extra, 1) == 0);
    close(fd);
}

static void verify_linkat_copy_case(const char *src, const char *dst, size_t len,
                                    unsigned int seed, mode_t mode, int use_link_sc) {
    (void)unlink(src);
    (void)unlink(dst);

    unsigned char *buf = len > 0 ? (unsigned char *)malloc(len) : NULL;
    if (len > 0) {
        TEST_ASSERT(buf != NULL);
        fill_pattern(buf, len, seed);
    }

    int fd = open(src, O_CREAT | O_WRONLY | O_TRUNC, mode);
    TEST_ASSERT(fd >= 0);
    if (len > 0) write_all_fd(fd, buf, len);
    close(fd);

    if (use_link_sc) {
        TEST_ASSERT(link(src, dst) == 0);
    } else {
        TEST_ASSERT(linkat(AT_FDCWD, src, AT_FDCWD, dst, 0) == 0);
    }

    struct stat st_src, st_dst;
    TEST_ASSERT(stat(src, &st_src) == 0);
    TEST_ASSERT(stat(dst, &st_dst) == 0);
    /* Different inodes prove the Android copy fallback ran rather than a kernel hard link */
    TEST_ASSERT(st_dst.st_ino != st_src.st_ino);
    TEST_ASSERT(st_dst.st_size == (off_t)len);
    TEST_ASSERT((st_dst.st_mode & 0777) == ((st_src.st_mode & 0777) | 0600));
    verify_file_exact(dst, buf, len);

    free(buf);
    (void)unlink(src);
    (void)unlink(dst);
}

static int run_linkat_fallback(int expect_cfr_errno) {
    /* Exercised under wrap_android_eacces --deny-linkat* where host linkat() returns -EACCES. */
    if (expect_cfr_errno != 0) {
        /* Positive control: prove parent seccomp blocks copy_file_range with the expected errno. */
        (void)unlink("/tmp/cfr_probe_in");
        (void)unlink("/tmp/cfr_probe_out");
        int pfd_in = open("/tmp/cfr_probe_in", O_CREAT | O_RDWR | O_TRUNC, 0644);
        int pfd_out = open("/tmp/cfr_probe_out", O_CREAT | O_RDWR | O_TRUNC, 0644);
        TEST_ASSERT(pfd_in >= 0 && pfd_out >= 0);
        TEST_ASSERT(write(pfd_in, "probe", 5) == 5);
        TEST_ASSERT(lseek(pfd_in, 0, SEEK_SET) == 0);
        TEST_ASSERT_ERRNO(syscall(SYS_copy_file_range, pfd_in, NULL, pfd_out, NULL, 5, 0),
                          expect_cfr_errno);
        close(pfd_in);
        close(pfd_out);
        (void)unlink("/tmp/cfr_probe_in");
        (void)unlink("/tmp/cfr_probe_out");
    }

    enum { PAYLOAD_LEN = 10000 };
    unsigned char payload[PAYLOAD_LEN];
    fill_pattern(payload, PAYLOAD_LEN, 13U);

    (void)unlink("/tmp/link_src.bin");
    (void)unlink("/tmp/link_dst1.bin");
    (void)unlink("/tmp/link_dst2.bin");
    (void)unlink("/tmp/link_sym_src");
    (void)unlink("/tmp/link_sym_dst");
    (void)unlink("/tmp/link_sym_follow_dst");
    (void)rmdir("/tmp/link_dir");

    int fd = open("/tmp/link_src.bin", O_CREAT | O_WRONLY | O_TRUNC, 0644);
    TEST_ASSERT(fd >= 0);
    write_all_fd(fd, payload, PAYLOAD_LEN);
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
    verify_file_exact("/tmp/link_dst1.bin", payload, PAYLOAD_LEN);
    verify_file_exact("/tmp/link_dst2.bin", payload, PAYLOAD_LEN);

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

    /* 1b. Empty (0 B), small (<4 KiB with exec bit), and multi-MB (>2 MiB) files */
    verify_linkat_copy_case("/tmp/link_empty.bin", "/tmp/link_empty_dst1.bin", 0, 0U, 0644, 1);
    verify_linkat_copy_case("/tmp/link_empty.bin", "/tmp/link_empty_dst2.bin", 0, 0U, 0644, 0);
    verify_linkat_copy_case("/tmp/link_small.bin", "/tmp/link_small_dst.bin", 137, 71U, 0755, 0);
    verify_linkat_copy_case("/tmp/link_big.bin", "/tmp/link_big_dst.bin",
                            (2U * 1024U * 1024U) + 4099U, 199U, 0644, 0);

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

    /* 7. linkat(AT_EMPTY_PATH) under SELinux EACCES fallback: reg fd (preserving offset), O_PATH, symlink, dir/badfd */
    (void)unlink("/tmp/link_empty_path_dst1");
    (void)unlink("/tmp/link_empty_path_dst2");
    (void)unlink("/tmp/link_empty_path_sym");
    {
        int sfd = open("/tmp/link_dst1.bin", O_RDONLY);
        TEST_ASSERT(sfd >= 0);
        TEST_ASSERT(lseek(sfd, 123, SEEK_SET) == 123);
        TEST_ASSERT(linkat(sfd, "", AT_FDCWD, "/tmp/link_empty_path_dst1", AT_EMPTY_PATH) == 0);
        TEST_ASSERT(lseek(sfd, 0, SEEK_CUR) == 123);
        verify_file_exact("/tmp/link_empty_path_dst1", payload, PAYLOAD_LEN);
        TEST_ASSERT_ERRNO(linkat(sfd, "", AT_FDCWD, "/tmp/link_empty_path_dst1", AT_EMPTY_PATH), EEXIST);
        close(sfd);

        int pfd = open("/tmp/link_dst1.bin", O_PATH);
        TEST_ASSERT(pfd >= 0);
        TEST_ASSERT(linkat(pfd, "", AT_FDCWD, "/tmp/link_empty_path_dst2", AT_EMPTY_PATH) == 0);
        verify_file_exact("/tmp/link_empty_path_dst2", payload, PAYLOAD_LEN);
        close(pfd);

        int symfd = open("/tmp/link_sym_src", O_PATH | O_NOFOLLOW);
        TEST_ASSERT(symfd >= 0);
        TEST_ASSERT(linkat(symfd, "", AT_FDCWD, "/tmp/link_empty_path_sym", AT_EMPTY_PATH) == 0);
        TEST_ASSERT(lstat("/tmp/link_empty_path_sym", &lst) == 0 && S_ISLNK(lst.st_mode));
        memset(target, 0, sizeof(target));
        tl = readlink("/tmp/link_empty_path_sym", target, sizeof(target) - 1);
        TEST_ASSERT(tl > 0 && strcmp(target, "/etc/os-release") == 0);
        close(symfd);

        int dirfd = open("/tmp/link_dir", O_RDONLY | O_DIRECTORY);
        TEST_ASSERT(dirfd >= 0);
        TEST_ASSERT_ERRNO(linkat(dirfd, "", AT_FDCWD, "/tmp/link_empty_dir_dst", AT_EMPTY_PATH), EPERM);
        close(dirfd);
        TEST_ASSERT_ERRNO(linkat(-1, "", AT_FDCWD, "/tmp/link_empty_bad_dst", AT_EMPTY_PATH), EBADF);

        TEST_ASSERT(unlink("/tmp/link_empty_path_dst1") == 0);
        TEST_ASSERT(unlink("/tmp/link_empty_path_dst2") == 0);
        TEST_ASSERT(unlink("/tmp/link_empty_path_sym") == 0);
    }

    printf("LINKAT_FALLBACK_OK\n");
    return 0;
}

static int run_linkat_cfr_eio(void) {
    /* Exercised under wrap_android_eacces --deny-linkat-cfr-eio where linkat -> -EACCES and
     * copy_file_range -> -EIO. Proves host_linkat_or_copy invokes copy_file_range, aborts on
     * genuine I/O errors without falling back to read/write, unlinks partial dst, and still
     * handles 0-byte regular files cleanly. */
    (void)unlink("/tmp/link_eio_src.bin");
    (void)unlink("/tmp/link_eio_dst.bin");
    int fd = open("/tmp/link_eio_src.bin", O_CREAT | O_WRONLY | O_TRUNC, 0644);
    TEST_ASSERT(fd >= 0);
    unsigned char buf[8192];
    fill_pattern(buf, sizeof(buf), 53U);
    write_all_fd(fd, buf, sizeof(buf));
    close(fd);

    TEST_ASSERT_ERRNO(linkat(AT_FDCWD, "/tmp/link_eio_src.bin", AT_FDCWD, "/tmp/link_eio_dst.bin", 0), EIO);
    struct stat st;
    TEST_ASSERT_ERRNO(lstat("/tmp/link_eio_dst.bin", &st), ENOENT);
    (void)unlink("/tmp/link_eio_src.bin");

    /* Zero-byte regular file skips copy_file_range and succeeds cleanly */
    verify_linkat_copy_case("/tmp/link_eio_zero.bin", "/tmp/link_eio_zero_dst.bin", 0, 0U, 0644, 0);

    printf("LINKAT_CFR_EIO_OK\n");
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

static ssize_t read_entire_file(const char *path, char *buf, size_t cap) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    size_t total = 0;
    while (total + 1 < cap) {
        ssize_t n = read(fd, buf + total, cap - 1 - total);
        if (n < 0) {
            if (errno == EINTR) continue;
            close(fd);
            return -1;
        }
        if (n == 0) break;
        total += (size_t)n;
    }
    buf[total] = '\0';
    close(fd);
    return (ssize_t)total;
}

static int proc_tcp_find_row(const char *content, const char *local_hex, const char *rem_hex,
                             unsigned want_state, unsigned want_uid, unsigned long long want_ino) {
    const char *p = content;
    /* Skip header line */
    const char *nl = strchr(p, '\n');
    if (!nl) return 0;
    p = nl + 1;
    while (*p) {
        const char *end = strchr(p, '\n');
        size_t len = end ? (size_t)(end - p) : strlen(p);
        char line[512];
        if (len >= sizeof(line)) len = sizeof(line) - 1;
        memcpy(line, p, len);
        line[len] = '\0';

        unsigned sl = 0, st = 0, uid = 0;
        unsigned long long ino = 0;
        char laddr[64] = {0}, raddr[64] = {0};
        if (sscanf(line, " %u: %63s %63s %x %*s %*s %*s %u %*u %llu",
                   &sl, laddr, raddr, &st, &uid, &ino) == 6) {
            if (ino == want_ino &&
                strcmp(laddr, local_hex) == 0 &&
                strcmp(raddr, rem_hex) == 0 &&
                st == want_state &&
                uid == want_uid) {
                return 1;
            }
        }
        if (!end) break;
        p = end + 1;
    }
    return 0;
}

static int proc_tcp_has_ino(const char *content, unsigned long long want_ino) {
    const char *p = strchr(content, '\n');
    if (!p) return 0;
    p++;
    while (*p) {
        const char *end = strchr(p, '\n');
        size_t len = end ? (size_t)(end - p) : strlen(p);
        char line[512];
        if (len >= sizeof(line)) len = sizeof(line) - 1;
        memcpy(line, p, len);
        line[len] = '\0';
        unsigned sl = 0, st = 0, uid = 0;
        unsigned long long ino = 0;
        char laddr[64] = {0}, raddr[64] = {0};
        if (sscanf(line, " %u: %63s %63s %x %*s %*s %*s %u %*u %llu",
                   &sl, laddr, raddr, &st, &uid, &ino) == 6 && ino == want_ino) {
            return 1;
        }
        if (!end) break;
        p = end + 1;
    }
    return 0;
}

static unsigned long long fd_ino(int fd) {
    struct stat st;
    TEST_ASSERT(fstat(fd, &st) == 0 && S_ISSOCK(st.st_mode) && st.st_ino != 0);
    return (unsigned long long)st.st_ino;
}

static int run_proc_net_post_exec(void) {
    char buf[32768];
    TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
    TEST_ASSERT(strstr(buf, "local_address") != NULL);

    int s = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    TEST_ASSERT(s >= 0);
    struct sockaddr_in sa;
    memset(&sa, 0, sizeof(sa));
    sa.sin_family = AF_INET;
    sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    TEST_ASSERT(bind(s, (struct sockaddr *)&sa, sizeof(sa)) == 0);
    TEST_ASSERT(listen(s, 4) == 0);
    socklen_t slen = sizeof(sa);
    TEST_ASSERT(getsockname(s, (struct sockaddr *)&sa, &slen) == 0);
    uint16_t port = ntohs(sa.sin_port);
    unsigned long long ino = fd_ino(s);
    char lhex[32];
    snprintf(lhex, sizeof(lhex), "0100007F:%04X", (unsigned)port);
    TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
    TEST_ASSERT(proc_tcp_find_row(buf, lhex, "00000000:0000", 0x0A, (unsigned)getuid(), ino) == 1);
    close(s);
    TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
    TEST_ASSERT(proc_tcp_has_ino(buf, ino) == 0);
    return 0;
}

static int run_proc_net_tcp_fallback(void) {
    /* Exercised under wrap_android_eacces --deny-proc-net-tcp in both fake-root & --no-fake-root modes. */
    unsigned uid = (unsigned)getuid();
    char buf[65536];

    /* 1. Positive controls: NETLINK_SOCK_DIAG, /proc/net/udp, and write access to /proc/net/tcp return EACCES */
    TEST_ASSERT_ERRNO(socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_SOCK_DIAG), EACCES);
    TEST_ASSERT_ERRNO(open("/proc/net/udp", O_RDONLY | O_CLOEXEC), EACCES);
    TEST_ASSERT_ERRNO(open("/proc/net/tcp", O_WRONLY | O_CLOEXEC), EACCES);
    TEST_ASSERT_ERRNO(open("/proc/net/tcp6", O_WRONLY | O_CLOEXEC), EACCES);

    /* 2. stat / lstat / statx / access fallbacks on /proc/net/tcp, /proc/net/tcp6, /proc/self/net/tcp, /proc/<pid>/net/tcp */
    char pid_tcp[64], pid_tcp6[64];
    snprintf(pid_tcp, sizeof(pid_tcp), "/proc/%d/net/tcp", (int)getpid());
    snprintf(pid_tcp6, sizeof(pid_tcp6), "/proc/%d/net/tcp6", (int)getpid());
    const char *tcp_paths[] = {
        "/proc/net/tcp", "/proc/net/tcp6", "/proc/self/net/tcp", "/proc/self/net/tcp6",
        pid_tcp, pid_tcp6
    };
    for (size_t i = 0; i < sizeof(tcp_paths) / sizeof(tcp_paths[0]); i++) {
        struct stat st;
        struct statx stx;
        TEST_ASSERT(stat(tcp_paths[i], &st) == 0 && S_ISREG(st.st_mode) &&
                    (st.st_mode & 0777) == 0444 && st.st_ino != 0);
        TEST_ASSERT(lstat(tcp_paths[i], &st) == 0 && S_ISREG(st.st_mode));
        TEST_ASSERT(statx(AT_FDCWD, tcp_paths[i], 0, STATX_BASIC_STATS, &stx) == 0 &&
                    S_ISREG(stx.stx_mode) && (stx.stx_mode & 0777) == 0444 && stx.stx_ino != 0);
        TEST_ASSERT(access(tcp_paths[i], F_OK) == 0);
        TEST_ASSERT(access(tcp_paths[i], R_OK) == 0);
        TEST_ASSERT_ERRNO(access(tcp_paths[i], W_OK), EACCES);
    }

    /* 3. IPv4 bind (07 TCP_CLOSE) -> listen (0A TCP_LISTEN) */
    int srv = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    TEST_ASSERT(srv >= 0);
    struct sockaddr_in srv_sa;
    memset(&srv_sa, 0, sizeof(srv_sa));
    srv_sa.sin_family = AF_INET;
    srv_sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    TEST_ASSERT(bind(srv, (struct sockaddr *)&srv_sa, sizeof(srv_sa)) == 0);
    socklen_t slen = sizeof(srv_sa);
    TEST_ASSERT(getsockname(srv, (struct sockaddr *)&srv_sa, &slen) == 0);
    uint16_t srv_port = ntohs(srv_sa.sin_port);
    TEST_ASSERT(srv_port > 0);
    unsigned long long srv_ino = fd_ino(srv);

    char srv_hex[32];
    snprintf(srv_hex, sizeof(srv_hex), "0100007F:%04X", (unsigned)srv_port);
    TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
    TEST_ASSERT(proc_tcp_find_row(buf, srv_hex, "00000000:0000", 0x07, uid, srv_ino) == 1);

    TEST_ASSERT(listen(srv, 16) == 0);
    TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
    TEST_ASSERT(proc_tcp_find_row(buf, srv_hex, "00000000:0000", 0x0A, uid, srv_ino) == 1);
    TEST_ASSERT(read_entire_file("/proc/self/net/tcp", buf, sizeof(buf)) > 0);
    TEST_ASSERT(proc_tcp_find_row(buf, srv_hex, "00000000:0000", 0x0A, uid, srv_ino) == 1);
    TEST_ASSERT(read_entire_file(pid_tcp, buf, sizeof(buf)) > 0);
    TEST_ASSERT(proc_tcp_find_row(buf, srv_hex, "00000000:0000", 0x0A, uid, srv_ino) == 1);

    /* 4. Blocking connect + accept4 (both state 01 TCP_ESTABLISHED) */
    int cli = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    TEST_ASSERT(cli >= 0);
    TEST_ASSERT(connect(cli, (struct sockaddr *)&srv_sa, sizeof(srv_sa)) == 0);
    int acc = accept4(srv, NULL, NULL, SOCK_CLOEXEC);
    TEST_ASSERT(acc >= 0);

    struct sockaddr_in cli_sa;
    socklen_t clen = sizeof(cli_sa);
    TEST_ASSERT(getsockname(cli, (struct sockaddr *)&cli_sa, &clen) == 0);
    uint16_t cli_port = ntohs(cli_sa.sin_port);
    unsigned long long cli_ino = fd_ino(cli);
    unsigned long long acc_ino = fd_ino(acc);
    char cli_hex[32];
    snprintf(cli_hex, sizeof(cli_hex), "0100007F:%04X", (unsigned)cli_port);

    TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
    TEST_ASSERT(proc_tcp_find_row(buf, cli_hex, srv_hex, 0x01, uid, cli_ino) == 1);
    TEST_ASSERT(proc_tcp_find_row(buf, srv_hex, cli_hex, 0x01, uid, acc_ino) == 1);

    /* 5. Non-blocking O_NONBLOCK connect (CEF/Chromium/Steam EINPROGRESS path!) + legacy accept() */
    int nb_cli = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    TEST_ASSERT(nb_cli >= 0);
    int cr = connect(nb_cli, (struct sockaddr *)&srv_sa, sizeof(srv_sa));
    TEST_ASSERT(cr == 0 || (cr == -1 && errno == EINPROGRESS));
    struct sockaddr_in nb_sa;
    socklen_t nblen = sizeof(nb_sa);
    TEST_ASSERT(getsockname(nb_cli, (struct sockaddr *)&nb_sa, &nblen) == 0);
    uint16_t nb_port = ntohs(nb_sa.sin_port);
    unsigned long long nb_ino = fd_ino(nb_cli);
    char nb_hex[32];
    snprintf(nb_hex, sizeof(nb_hex), "0100007F:%04X", (unsigned)nb_port);

    /* Immediately visible even before accept() completes (state 01 or 02) */
    TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
    TEST_ASSERT(proc_tcp_find_row(buf, nb_hex, srv_hex, 0x01, uid, nb_ino) == 1 ||
                proc_tcp_find_row(buf, nb_hex, srv_hex, 0x02, uid, nb_ino) == 1);

    int nb_acc = accept(srv, NULL, NULL);
    TEST_ASSERT(nb_acc >= 0);
    struct pollfd pfd = { .fd = nb_cli, .events = POLLOUT, .revents = 0 };
    TEST_ASSERT(poll(&pfd, 1, 2000) == 1);
    struct sockaddr_in peer_sa;
    socklen_t plen = sizeof(peer_sa);
    TEST_ASSERT(getpeername(nb_cli, (struct sockaddr *)&peer_sa, &plen) == 0);
    unsigned long long nb_acc_ino = fd_ino(nb_acc);

    TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
    TEST_ASSERT(proc_tcp_find_row(buf, nb_hex, srv_hex, 0x01, uid, nb_ino) == 1);
    TEST_ASSERT(proc_tcp_find_row(buf, srv_hex, nb_hex, 0x01, uid, nb_acc_ino) == 1);

    /* 6. UDP SOCK_DGRAM must NOT be recorded in /proc/net/tcp */
    int udp = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    TEST_ASSERT(udp >= 0);
    struct sockaddr_in usa;
    memset(&usa, 0, sizeof(usa));
    usa.sin_family = AF_INET;
    usa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    TEST_ASSERT(bind(udp, (struct sockaddr *)&usa, sizeof(usa)) == 0);
    TEST_ASSERT(connect(udp, (struct sockaddr *)&srv_sa, sizeof(srv_sa)) == 0);
    unsigned long long udp_ino = fd_ino(udp);
    TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
    TEST_ASSERT(proc_tcp_has_ino(buf, udp_ino) == 0);
    close(udp);

    /* 7. dup2() + close-original survival AND close() pruning */
    int dup_fd = dup2(cli, 55);
    TEST_ASSERT(dup_fd == 55);
    close(cli);
    TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
    TEST_ASSERT(proc_tcp_find_row(buf, cli_hex, srv_hex, 0x01, uid, cli_ino) == 1);

    close(dup_fd);
    close(acc);
    close(nb_cli);
    close(nb_acc);
    TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
    TEST_ASSERT(proc_tcp_has_ino(buf, cli_ino) == 0);
    TEST_ASSERT(proc_tcp_has_ino(buf, acc_ino) == 0);
    TEST_ASSERT(proc_tcp_has_ino(buf, nb_ino) == 0);
    TEST_ASSERT(proc_tcp_has_ino(buf, nb_acc_ino) == 0);
    /* Listening socket still live */
    TEST_ASSERT(proc_tcp_find_row(buf, srv_hex, "00000000:0000", 0x0A, uid, srv_ino) == 1);

    /* 8. Cross-process visibility (child connects -> third process reads /proc/net/tcp) + dead-PID pruning */
    int info_pipe[2], hold_pipe[2];
    TEST_ASSERT(pipe(info_pipe) == 0 && pipe(hold_pipe) == 0);
    pid_t c1 = fork();
    if (c1 == 0) {
        close(srv);
        close(info_pipe[0]);
        close(hold_pipe[1]);
        int cs = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (cs < 0) _exit(10);
        if (connect(cs, (struct sockaddr *)&srv_sa, sizeof(srv_sa)) != 0) _exit(11);
        struct sockaddr_in lsa;
        socklen_t lsz = sizeof(lsa);
        if (getsockname(cs, (struct sockaddr *)&lsa, &lsz) != 0) _exit(12);
        struct stat cst;
        if (fstat(cs, &cst) != 0) _exit(13);
        struct { uint16_t port; uint64_t ino; } msg = { ntohs(lsa.sin_port), (uint64_t)cst.st_ino };
        if (write(info_pipe[1], &msg, sizeof(msg)) != (ssize_t)sizeof(msg)) _exit(14);
        close(info_pipe[1]);
        char b = 0;
        if (read(hold_pipe[0], &b, 1) < 0) {}
        close(hold_pipe[0]);
        _exit(0);
    }
    TEST_ASSERT(c1 > 0);
    close(info_pipe[1]);
    close(hold_pipe[0]);
    int c1_acc = accept4(srv, NULL, NULL, SOCK_CLOEXEC);
    TEST_ASSERT(c1_acc >= 0);
    struct { uint16_t port; uint64_t ino; } c1_msg = { 0, 0 };
    TEST_ASSERT(read(info_pipe[0], &c1_msg, sizeof(c1_msg)) == (ssize_t)sizeof(c1_msg));
    close(info_pipe[0]);
    char c1_hex[32];
    snprintf(c1_hex, sizeof(c1_hex), "0100007F:%04X", (unsigned)c1_msg.port);

    /* Third process reads /proc/net/tcp and verifies c1's socket is visible */
    pid_t c2 = fork();
    if (c2 == 0) {
        char b2[65536];
        if (read_entire_file("/proc/net/tcp", b2, sizeof(b2)) <= 0) _exit(21);
        if (proc_tcp_find_row(b2, c1_hex, srv_hex, 0x01, uid, (unsigned long long)c1_msg.ino) != 1) _exit(22);
        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(c2 > 0 && waitpid(c2, &st, 0) == c2 && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* Terminate c1 and verify dead-PID pruning removes c1's socket */
    close(hold_pipe[1]);
    TEST_ASSERT(waitpid(c1, &st, 0) == c1 && WIFEXITED(st) && WEXITSTATUS(st) == 0);
    close(c1_acc);
    TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
    TEST_ASSERT(proc_tcp_has_ino(buf, (unsigned long long)c1_msg.ino) == 0);
    close(srv);

    /* 9. IPv6 /proc/net/tcp6 (::1 + dual-stack ::ffff:127.0.0.1 if host supports IPv6) */
    int srv6 = socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (srv6 >= 0) {
        struct sockaddr_in6 s6;
        memset(&s6, 0, sizeof(s6));
        s6.sin6_family = AF_INET6;
        s6.sin6_addr = in6addr_loopback;
        if (bind(srv6, (struct sockaddr *)&s6, sizeof(s6)) == 0 && listen(srv6, 8) == 0) {
            socklen_t s6len = sizeof(s6);
            TEST_ASSERT(getsockname(srv6, (struct sockaddr *)&s6, &s6len) == 0);
            uint16_t p6 = ntohs(s6.sin6_port);
            unsigned long long srv6_ino = fd_ino(srv6);
            char l6hex[48];
            snprintf(l6hex, sizeof(l6hex), "00000000000000000000000001000000:%04X", (unsigned)p6);
            TEST_ASSERT(read_entire_file("/proc/net/tcp6", buf, sizeof(buf)) > 0);
            TEST_ASSERT(proc_tcp_find_row(buf, l6hex, "00000000000000000000000000000000:0000",
                                          0x0A, uid, srv6_ino) == 1);
            /* Must NOT leak into IPv4 /proc/net/tcp */
            TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
            TEST_ASSERT(proc_tcp_has_ino(buf, srv6_ino) == 0);

            int cli6 = socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0);
            TEST_ASSERT(cli6 >= 0);
            TEST_ASSERT(connect(cli6, (struct sockaddr *)&s6, sizeof(s6)) == 0);
            int acc6 = accept4(srv6, NULL, NULL, SOCK_CLOEXEC);
            TEST_ASSERT(acc6 >= 0);
            struct sockaddr_in6 c6;
            socklen_t c6len = sizeof(c6);
            TEST_ASSERT(getsockname(cli6, (struct sockaddr *)&c6, &c6len) == 0);
            char c6hex[48];
            snprintf(c6hex, sizeof(c6hex), "00000000000000000000000001000000:%04X",
                     (unsigned)ntohs(c6.sin6_port));
            unsigned long long cli6_ino = fd_ino(cli6);
            unsigned long long acc6_ino = fd_ino(acc6);
            TEST_ASSERT(read_entire_file("/proc/net/tcp6", buf, sizeof(buf)) > 0);
            TEST_ASSERT(proc_tcp_find_row(buf, c6hex, l6hex, 0x01, uid, cli6_ino) == 1);
            TEST_ASSERT(proc_tcp_find_row(buf, l6hex, c6hex, 0x01, uid, acc6_ino) == 1);
            close(cli6);
            close(acc6);
        }
        close(srv6);

        /* Dual-stack [::] accepting IPv4 127.0.0.1 -> ::ffff:127.0.0.1 in /proc/net/tcp6 */
        int ds = socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (ds >= 0) {
            int off = 0;
            (void)setsockopt(ds, IPPROTO_IPV6, IPV6_V6ONLY, &off, sizeof(off));
            struct sockaddr_in6 dsa;
            memset(&dsa, 0, sizeof(dsa));
            dsa.sin6_family = AF_INET6;
            dsa.sin6_addr = in6addr_any;
            if (bind(ds, (struct sockaddr *)&dsa, sizeof(dsa)) == 0 && listen(ds, 4) == 0) {
                socklen_t dlen = sizeof(dsa);
                TEST_ASSERT(getsockname(ds, (struct sockaddr *)&dsa, &dlen) == 0);
                uint16_t dport = ntohs(dsa.sin6_port);
                struct sockaddr_in v4dst;
                memset(&v4dst, 0, sizeof(v4dst));
                v4dst.sin_family = AF_INET;
                v4dst.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
                v4dst.sin_port = htons(dport);
                int v4c = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
                if (v4c >= 0 && connect(v4c, (struct sockaddr *)&v4dst, sizeof(v4dst)) == 0) {
                    int ds_acc = accept4(ds, NULL, NULL, SOCK_CLOEXEC);
                    TEST_ASSERT(ds_acc >= 0);
                    struct sockaddr_in v4loc;
                    socklen_t v4len = sizeof(v4loc);
                    TEST_ASSERT(getsockname(v4c, (struct sockaddr *)&v4loc, &v4len) == 0);
                    char ds_lhex[48], ds_rhex[48];
                    snprintf(ds_lhex, sizeof(ds_lhex), "0000000000000000FFFF00000100007F:%04X", (unsigned)dport);
                    snprintf(ds_rhex, sizeof(ds_rhex), "0000000000000000FFFF00000100007F:%04X",
                             (unsigned)ntohs(v4loc.sin_port));
                    TEST_ASSERT(read_entire_file("/proc/net/tcp6", buf, sizeof(buf)) > 0);
                    TEST_ASSERT(proc_tcp_find_row(buf, ds_lhex, ds_rhex, 0x01, uid, fd_ino(ds_acc)) == 1);
                    close(ds_acc);
                }
                if (v4c >= 0) close(v4c);
            }
            close(ds);
        }
    }

    /* 10. Stale odd-seq slot + dead-PID lock left by a SIGKILL'd writer with NO subsequent writer:
     * reader opening /proc/net/tcp MUST steal/repair the odd-seq slot instead of skipping forever. */
    {
        int live_s = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
        TEST_ASSERT(live_s >= 0);
        struct sockaddr_in lsa;
        memset(&lsa, 0, sizeof(lsa));
        lsa.sin_family = AF_INET;
        lsa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        TEST_ASSERT(bind(live_s, (struct sockaddr *)&lsa, sizeof(lsa)) == 0);
        TEST_ASSERT(listen(live_s, 4) == 0);
        socklen_t lslen = sizeof(lsa);
        TEST_ASSERT(getsockname(live_s, (struct sockaddr *)&lsa, &lslen) == 0);
        unsigned long long live_ino = fd_ino(live_s);
        char live_hex[32];
        snprintf(live_hex, sizeof(live_hex), "0100007F:%04X", (unsigned)ntohs(lsa.sin_port));

        /* Obtain a guaranteed-dead PID */
        pid_t dead_p = fork();
        if (dead_p == 0) _exit(0);
        TEST_ASSERT(dead_p > 0 && waitpid(dead_p, &st, 0) == dead_p);

        int shm_fd = open("/dev/shm/.sysv/net_tcp", O_RDWR | O_CLOEXEC);
        TEST_ASSERT(shm_fd >= 0);
        struct stat sst;
        TEST_ASSERT(fstat(shm_fd, &sst) == 0 && sst.st_size >= 64 + 512 * 64);
        uint8_t *shm = mmap(NULL, (size_t)sst.st_size, PROT_READ | PROT_WRITE, MAP_SHARED, shm_fd, 0);
        close(shm_fd);
        TEST_ASSERT(shm != MAP_FAILED);

        /* Find an empty slot, simulate a SIGKILL'd writer holding shm->lock with odd seq and non-zero ino */
        int bad_idx = -1;
        for (int i = 0; i < 512; i++) {
            uint64_t sino = 0;
            memcpy(&sino, shm + 64 + (size_t)i * 64, 8);
            if (sino == 0) { bad_idx = i; break; }
        }
        TEST_ASSERT(bad_idx >= 0);
        uint64_t bogus_ino = 0x123456789ABCDEF0ULL;
        uint32_t odd_seq = 7U;
        uint64_t dead_lock = ((uint64_t)(uint32_t)dead_p << 32) | (uint32_t)dead_p;
        memcpy(shm + 64 + (size_t)bad_idx * 64, &bogus_ino, 8);
        memcpy(shm + 64 + (size_t)bad_idx * 64 + 8, &odd_seq, 4);
        memcpy(shm + 8, &dead_lock, 8);
        __sync_synchronize();

        /* Read /proc/net/tcp directly (NO writer runs first!) -> must repair lock + odd slot and emit live_s */
        TEST_ASSERT(read_entire_file("/proc/net/tcp", buf, sizeof(buf)) > 0);
        TEST_ASSERT(proc_tcp_find_row(buf, live_hex, "00000000:0000", 0x0A, uid, live_ino) == 1);
        TEST_ASSERT(proc_tcp_has_ino(buf, bogus_ino) == 0);

        uint64_t lock_after = 1, ino_after = 1;
        uint32_t seq_after = 1;
        memcpy(&lock_after, shm + 8, 8);
        memcpy(&ino_after, shm + 64 + (size_t)bad_idx * 64, 8);
        memcpy(&seq_after, shm + 64 + (size_t)bad_idx * 64 + 8, 4);
        TEST_ASSERT(lock_after == 0ULL);
        TEST_ASSERT(ino_after == 0ULL);
        TEST_ASSERT((seq_after & 1U) == 0U);

        TEST_ASSERT(munmap(shm, (size_t)sst.st_size) == 0);
        close(live_s);
    }

    /* 11. execve() hygiene: unmap/re-map net_tcp SHM cleanly across execve */
    pid_t ep = fork();
    if (ep == 0) {
        char *ea[] = { "/bin/test_android_sim", "--proc-net-post-exec", NULL };
        execv("/bin/test_android_sim", ea);
        _exit(127);
    }
    TEST_ASSERT(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    printf("PROC_NET_TCP_OK\n");
    return 0;
}

static void run_lsof_expect_match(const char *lsof_path, uint16_t cli_port, uint16_t srv_port,
                                  pid_t expect_pid, pid_t expect_ppid, unsigned want_uid) {
    int out_p[2];
    TEST_ASSERT(pipe(out_p) == 0);
    char target[64];
    snprintf(target, sizeof(target), "TCP@127.0.0.1:%u", (unsigned)cli_port);

    pid_t lp = fork();
    if (lp == 0) {
        close(out_p[0]);
        dup2(out_p[1], STDOUT_FILENO);
        close(out_p[1]);
        char *largv[] = { (char *)lsof_path, "-P", "-F", "upnR", "-i", target, NULL };
        execv(lsof_path, largv);
        _exit(127);
    }
    TEST_ASSERT(lp > 0);
    close(out_p[1]);

    char lout[16384];
    size_t ltot = 0;
    while (ltot + 1 < sizeof(lout)) {
        ssize_t n = read(out_p[0], lout + ltot, sizeof(lout) - 1 - ltot);
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (n == 0) break;
        ltot += (size_t)n;
    }
    lout[ltot] = '\0';
    close(out_p[0]);

    int lst = 0;
    TEST_ASSERT(waitpid(lp, &lst, 0) == lp);
    if (!WIFEXITED(lst) || WEXITSTATUS(lst) != 0) {
        fprintf(stderr, "lsof failed: status=%d out=[\n%s\n]\n", lst, lout);
        TEST_ASSERT(0);
    }

    char want_port_str[64], want_srv_str[64];
    snprintf(want_port_str, sizeof(want_port_str), "127.0.0.1:%u", (unsigned)cli_port);
    snprintf(want_srv_str, sizeof(want_srv_str), "127.0.0.1:%u", (unsigned)srv_port);

    int cur_pid = -1, cur_ppid = -1;
    unsigned cur_uid = ~0U;
    int matched = 0;
    for (char *p = lout; *p; ) {
        char *nl = strchr(p, '\n');
        if (nl) *nl = '\0';
        if (p[0] == 'p') {
            cur_pid = atoi(p + 1);
            cur_ppid = -1;
            cur_uid = ~0U;
        } else if (p[0] == 'R') {
            cur_ppid = atoi(p + 1);
        } else if (p[0] == 'u') {
            cur_uid = (unsigned)strtoul(p + 1, NULL, 10);
        } else if (p[0] == 'n') {
            if (cur_pid == (int)expect_pid &&
                cur_ppid == (int)expect_ppid &&
                cur_uid == want_uid &&
                strstr(p + 1, want_port_str) != NULL &&
                strstr(p + 1, want_srv_str) != NULL) {
                matched = 1;
            }
        }
        if (!nl) break;
        p = nl + 1;
    }
    if (!matched) {
        fprintf(stderr, "lsof output did not match pid=%d ppid=%d uid=%u port=%u->%u\n",
                (int)expect_pid, (int)expect_ppid, want_uid, (unsigned)cli_port, (unsigned)srv_port);
        TEST_ASSERT(0);
    }
}

static int run_proc_net_lsof(const char *lsof_path) {
    /* Steam GetIPCConnectionDetails end-to-end reproduction under --deny-proc-net-tcp:
     * 1. Direct child non-blocking connect (tested in BOTH 01 ESTABLISHED and forced 02 SYN_SENT states).
     * 2. Steam-like 3-level hierarchy: server (steam) -> mid_parent (steamwebhelper) -> grandchild
     *    (NetworkService, ppid == mid_parent != server_pid), where grandchild connects non-blocking
     *    WITHOUT calling getsockname/getpeername and server gets peer port from accept4(). */
    TEST_ASSERT_ERRNO(socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_SOCK_DIAG), EACCES);
    TEST_ASSERT_ERRNO(open("/proc/net/udp", O_RDONLY | O_CLOEXEC), EACCES);

    int srv = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    TEST_ASSERT(srv >= 0);
    struct sockaddr_in srv_sa;
    memset(&srv_sa, 0, sizeof(srv_sa));
    srv_sa.sin_family = AF_INET;
    srv_sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    TEST_ASSERT(bind(srv, (struct sockaddr *)&srv_sa, sizeof(srv_sa)) == 0);
    TEST_ASSERT(listen(srv, 8) == 0);
    socklen_t slen = sizeof(srv_sa);
    TEST_ASSERT(getsockname(srv, (struct sockaddr *)&srv_sa, &slen) == 0);
    uint16_t srv_port = ntohs(srv_sa.sin_port);

    int info_p[2], hold_p[2];
    TEST_ASSERT(pipe(info_p) == 0 && pipe(hold_p) == 0);
    pid_t parent_pid = getpid();
    unsigned want_uid = (unsigned)getuid();

    pid_t ch = fork();
    if (ch == 0) {
        close(srv);
        close(info_p[0]);
        close(hold_p[1]);
        int cs = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
        if (cs < 0) _exit(10);
        int cr = connect(cs, (struct sockaddr *)&srv_sa, sizeof(srv_sa));
        if (cr != 0 && errno != EINPROGRESS) _exit(11);
        struct pollfd pfd = { .fd = cs, .events = POLLOUT, .revents = 0 };
        if (poll(&pfd, 1, 2000) != 1) _exit(12);
        struct sockaddr_in csa;
        socklen_t cslen = sizeof(csa);
        if (getsockname(cs, (struct sockaddr *)&csa, &cslen) != 0) _exit(13);
        struct stat cst;
        if (fstat(cs, &cst) != 0) _exit(14);
        struct { uint16_t port; uint64_t ino; } msg = { ntohs(csa.sin_port), (uint64_t)cst.st_ino };
        if (write(info_p[1], &msg, sizeof(msg)) != (ssize_t)sizeof(msg)) _exit(15);
        close(info_p[1]);
        char b = 0;
        if (read(hold_p[0], &b, 1) < 0) {}
        close(hold_p[0]);
        close(cs);
        _exit(0);
    }
    TEST_ASSERT(ch > 0);
    close(info_p[1]);
    close(hold_p[0]);

    int acc = accept4(srv, NULL, NULL, SOCK_CLOEXEC);
    TEST_ASSERT(acc >= 0);
    struct { uint16_t port; uint64_t ino; } cmsg = { 0, 0 };
    TEST_ASSERT(read(info_p[0], &cmsg, sizeof(cmsg)) == (ssize_t)sizeof(cmsg));
    close(info_p[0]);
    TEST_ASSERT(cmsg.port > 0 && cmsg.ino != 0);

    /* 1a. Real lsof in 01 ESTABLISHED state */
    run_lsof_expect_match(lsof_path, cmsg.port, srv_port, ch, parent_pid, want_uid);

    /* 1b. Real lsof when client slot is explicitly in 02 (K_TCP_SYN_SENT) state in /proc/net/tcp */
    {
        int shm_fd = open("/dev/shm/.sysv/net_tcp", O_RDWR | O_CLOEXEC);
        TEST_ASSERT(shm_fd >= 0);
        struct stat sst;
        TEST_ASSERT(fstat(shm_fd, &sst) == 0 && sst.st_size >= 64 + 512 * 64);
        uint8_t *shm = mmap(NULL, (size_t)sst.st_size, PROT_READ | PROT_WRITE, MAP_SHARED, shm_fd, 0);
        close(shm_fd);
        TEST_ASSERT(shm != MAP_FAILED);
        int found = 0;
        for (int i = 0; i < 512; i++) {
            uint64_t sino = 0;
            memcpy(&sino, shm + 64 + (size_t)i * 64, 8);
            if (sino == cmsg.ino) {
                shm[64 + (size_t)i * 64 + 29] = 2; /* K_TCP_SYN_SENT (02) */
                found = 1;
                break;
            }
        }
        __sync_synchronize();
        TEST_ASSERT(found == 1);
        char tbuf[32768], chex[32], shex[32];
        snprintf(chex, sizeof(chex), "0100007F:%04X", (unsigned)cmsg.port);
        snprintf(shex, sizeof(shex), "0100007F:%04X", (unsigned)srv_port);
        TEST_ASSERT(read_entire_file("/proc/net/tcp", tbuf, sizeof(tbuf)) > 0);
        TEST_ASSERT(proc_tcp_find_row(tbuf, chex, shex, 0x02, want_uid, (unsigned long long)cmsg.ino) == 1);
        run_lsof_expect_match(lsof_path, cmsg.port, srv_port, ch, parent_pid, want_uid);
        TEST_ASSERT(munmap(shm, (size_t)sst.st_size) == 0);
    }

    close(hold_p[1]);
    int cst = 0;
    TEST_ASSERT(waitpid(ch, &cst, 0) == ch && WIFEXITED(cst) && WEXITSTATUS(cst) == 0);
    close(acc);

    /* 2. Steam-like 3-level hierarchy: server -> mid_parent -> grandchild (ppid != server_pid) */
    int gc_info[2], gc_hold[2];
    TEST_ASSERT(pipe(gc_info) == 0 && pipe(gc_hold) == 0);
    pid_t mid = fork();
    if (mid == 0) {
        close(srv);
        close(gc_info[0]);
        close(gc_hold[1]);
        pid_t gc = fork();
        if (gc == 0) {
            /* Grandchild (NetworkService): non-blocking connect, NO getsockname/getpeername */
            int gs = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
            if (gs < 0) _exit(20);
            int cr = connect(gs, (struct sockaddr *)&srv_sa, sizeof(srv_sa));
            if (cr != 0 && errno != EINPROGRESS) _exit(21);
            struct pollfd pfd = { .fd = gs, .events = POLLOUT, .revents = 0 };
            if (poll(&pfd, 1, 2000) != 1) _exit(22);
            struct { pid_t gc_pid; pid_t mid_pid; } ginfo = { getpid(), getppid() };
            if (write(gc_info[1], &ginfo, sizeof(ginfo)) != (ssize_t)sizeof(ginfo)) _exit(23);
            close(gc_info[1]);
            char b = 0;
            if (read(gc_hold[0], &b, 1) < 0) {}
            close(gc_hold[0]);
            close(gs);
            _exit(0);
        }
        close(gc_info[1]);
        close(gc_hold[0]);
        int gst = 0;
        if (gc <= 0 || waitpid(gc, &gst, 0) != gc || !WIFEXITED(gst) || WEXITSTATUS(gst) != 0) _exit(24);
        _exit(0);
    }
    TEST_ASSERT(mid > 0);
    close(gc_info[1]);
    close(gc_hold[0]);

    struct sockaddr_in peer_sa;
    socklen_t peer_len = sizeof(peer_sa);
    memset(&peer_sa, 0, sizeof(peer_sa));
    int gc_acc = accept4(srv, (struct sockaddr *)&peer_sa, &peer_len, SOCK_CLOEXEC);
    TEST_ASSERT(gc_acc >= 0 && peer_sa.sin_family == AF_INET);
    uint16_t gc_port = ntohs(peer_sa.sin_port);
    TEST_ASSERT(gc_port > 0);

    struct { pid_t gc_pid; pid_t mid_pid; } ginfo = { 0, 0 };
    TEST_ASSERT(read(gc_info[0], &ginfo, sizeof(ginfo)) == (ssize_t)sizeof(ginfo));
    close(gc_info[0]);
    TEST_ASSERT(ginfo.gc_pid > 0 && ginfo.mid_pid == mid && ginfo.mid_pid != parent_pid);

    run_lsof_expect_match(lsof_path, gc_port, srv_port, ginfo.gc_pid, ginfo.mid_pid, want_uid);

    close(gc_hold[1]);
    int mst = 0;
    TEST_ASSERT(waitpid(mid, &mst, 0) == mid && WIFEXITED(mst) && WEXITSTATUS(mst) == 0);
    close(gc_acc);
    close(srv);

    printf("PROC_NET_LSOF_OK\n");
    return 0;
}

struct memfd_tid_ctx {
    int mfd;
    pid_t main_pid;
    int ok;
};

static void *memfd_tid_thread(void *arg) {
    struct memfd_tid_ctx *ctx = (struct memfd_tid_ctx *)arg;
    pid_t tid = (pid_t)syscall(SYS_gettid);
    TEST_ASSERT(tid > 0 && tid != ctx->main_pid);
    char p[64];
    snprintf(p, sizeof(p), "/proc/%d/fd/%d", (int)tid, ctx->mfd);
    int ro = open(p, O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(ro >= 0 && ro != ctx->mfd);
    TEST_ASSERT((fcntl(ro, F_GETFD) & FD_CLOEXEC) != 0);
    close(ro);
    ctx->ok = 1;
    return NULL;
}

static int run_memfd_dup_ro(void) {
    /* Exercised under wrap_android_eacces --deny-proc-fd-memfd. */
    char p[64];

    /* 1. Full Firefox >= 155 lifecycle: HaveMemfd() -> CreateImpl() -> FreezeWithMutableMapping() -> IsSafeToMap() */
    {
        int test_fd = (int)syscall(SYS_memfd_create, "mozilla-ipc-test",
                                   MFD_CLOEXEC | MFD_ALLOW_SEALING);
        TEST_ASSERT(test_fd >= 0);
        snprintf(p, sizeof(p), "/proc/self/fd/%d", test_fd);
        int ro_test = open(p, O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(ro_test >= 0 && ro_test != test_fd);
        TEST_ASSERT((fcntl(ro_test, F_GETFD) & FD_CLOEXEC) != 0);
        close(ro_test);
        close(test_fd);

        int mfd = (int)syscall(SYS_memfd_create, "mozilla-ipc", MFD_CLOEXEC | MFD_ALLOW_SEALING);
        TEST_ASSERT(mfd >= 0);
        const size_t sz = 4096;
        TEST_ASSERT(ftruncate(mfd, (off_t)sz) == 0);
        TEST_ASSERT(fcntl(mfd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW) == 0);

        char *rw = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_SHARED, mfd, 0);
        TEST_ASSERT(rw != MAP_FAILED);
        memcpy(rw, "firefox-shm-v1", 15);

        /* FreezeWithMutableMapping(): DupReadOnly -> add seals -> close original handle */
        snprintf(p, sizeof(p), "/proc/self/fd/%d", mfd);
        int frozen_fd = open(p, O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(frozen_fd >= 0 && frozen_fd != mfd);
        TEST_ASSERT((fcntl(frozen_fd, F_GETFD) & FD_CLOEXEC) != 0);
        TEST_ASSERT(fcntl(mfd, F_ADD_SEALS,
                          F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_SEAL | F_SEAL_FUTURE_WRITE) == 0);
        close(mfd);

        /* Parent continues mutating through existing RW mapping */
        memcpy(rw, "firefox-shm-v2", 15);

        /* Receiver IsSafeToMap() + security invariants on frozen_fd */
        int seals = fcntl(frozen_fd, F_GET_SEALS);
        TEST_ASSERT(seals >= 0);
        TEST_ASSERT((seals & (F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL | F_SEAL_FUTURE_WRITE)) ==
                    (F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL | F_SEAL_FUTURE_WRITE));
        struct stat st;
        TEST_ASSERT(fstat(frozen_fd, &st) == 0 && (size_t)st.st_size == sz);

        errno = 0;
        void *bad_rw = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_SHARED, frozen_fd, 0);
        TEST_ASSERT(bad_rw == MAP_FAILED && errno == EPERM);

        const char *ro = mmap(NULL, sz, PROT_READ, MAP_SHARED, frozen_fd, 0);
        TEST_ASSERT(ro != MAP_FAILED && memcmp(ro, "firefox-shm-v2", 15) == 0);

        memcpy(rw, "firefox-shm-v3", 15);
        TEST_ASSERT(memcmp(ro, "firefox-shm-v3", 15) == 0);

        TEST_ASSERT_ERRNO(mprotect((void *)ro, sz, PROT_READ | PROT_WRITE), EACCES);

        char byte = 'X';
        TEST_ASSERT_ERRNO(write(frozen_fd, &byte, 1), EPERM);
        TEST_ASSERT_ERRNO(pwrite(frozen_fd, &byte, 1, 0), EPERM);
        TEST_ASSERT_ERRNO(ftruncate(frozen_fd, 128), EPERM);
        TEST_ASSERT_ERRNO(ftruncate(frozen_fd, 8192), EPERM);
        TEST_ASSERT_ERRNO(fallocate(frozen_fd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE, 0, (off_t)sz),
                          EPERM);

        TEST_ASSERT(munmap((void *)ro, sz) == 0);
        TEST_ASSERT(munmap(rw, sz) == 0);
        close(frozen_fd);

        /* 1b. Already-F_SEAL_WRITE|F_SEAL_SEAL "mozilla-ipc" succeeds via DupReadOnly and stays read-only */
        int swfd = (int)syscall(SYS_memfd_create, "mozilla-ipc", MFD_CLOEXEC | MFD_ALLOW_SEALING);
        TEST_ASSERT(swfd >= 0);
        TEST_ASSERT(ftruncate(swfd, (off_t)sz) == 0);
        TEST_ASSERT(pwrite(swfd, "sealed-write-ok", 16, 0) == 16);
        TEST_ASSERT(fcntl(swfd, F_ADD_SEALS,
                          F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE | F_SEAL_SEAL) == 0);
        snprintf(p, sizeof(p), "/proc/self/fd/%d", swfd);
        int sw_ro = open(p, O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(sw_ro >= 0 && sw_ro != swfd);
        TEST_ASSERT((fcntl(sw_ro, F_GETFD) & FD_CLOEXEC) != 0);
        int sw_seals = fcntl(sw_ro, F_GET_SEALS);
        TEST_ASSERT(sw_seals >= 0 &&
                    (sw_seals & (F_SEAL_WRITE | F_SEAL_SEAL)) == (F_SEAL_WRITE | F_SEAL_SEAL));
        errno = 0;
        TEST_ASSERT(mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_SHARED, sw_ro, 0) == MAP_FAILED &&
                    errno == EPERM);
        const char *sw_map = mmap(NULL, sz, PROT_READ, MAP_SHARED, sw_ro, 0);
        TEST_ASSERT(sw_map != MAP_FAILED && memcmp(sw_map, "sealed-write-ok", 16) == 0);
        TEST_ASSERT_ERRNO(mprotect((void *)sw_map, sz, PROT_READ | PROT_WRITE), EACCES);
        TEST_ASSERT_ERRNO(write(sw_ro, &byte, 1), EPERM);
        TEST_ASSERT(munmap((void *)sw_map, sz) == 0);
        close(sw_ro);
        close(swfd);
    }

    /* 2. O_RDONLY without O_CLOEXEC (FD_CLOEXEC must NOT be set) + benign O_NONBLOCK + rootfs symlink */
    {
        int mfd = (int)syscall(SYS_memfd_create, "mozilla-ipc", MFD_CLOEXEC | MFD_ALLOW_SEALING);
        TEST_ASSERT(mfd >= 0);
        snprintf(p, sizeof(p), "/proc/self/fd/%d", mfd);
        int ro_noclo = open(p, O_RDONLY);
        TEST_ASSERT(ro_noclo >= 0 && ro_noclo != mfd);
        TEST_ASSERT((fcntl(ro_noclo, F_GETFD) & FD_CLOEXEC) == 0);
        close(ro_noclo);

        int ro_nb = open(p, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
        TEST_ASSERT(ro_nb >= 0 && ro_nb != mfd);
        TEST_ASSERT((fcntl(ro_nb, F_GETFD) & FD_CLOEXEC) != 0);
        close(ro_nb);

        /* 2b. Rootfs symlink pointing to /proc/self/fd/<mfd> (Pass-1 O_NOFOLLOW -> Pass-2 follow) */
        TEST_ASSERT(ftruncate(mfd, 16) == 0);
        TEST_ASSERT(pwrite(mfd, "symlink-ok", 10, 0) == 10);
        (void)unlink("/tmp/jx_memfd_link");
        TEST_ASSERT(symlink(p, "/tmp/jx_memfd_link") == 0);
        int sym_ro = open("/tmp/jx_memfd_link", O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(sym_ro >= 0 && sym_ro != mfd);
        TEST_ASSERT((fcntl(sym_ro, F_GETFD) & FD_CLOEXEC) != 0);
        char sbuf[16] = {0};
        TEST_ASSERT(pread(sym_ro, sbuf, 10, 0) == 10 && memcmp(sbuf, "symlink-ok", 10) == 0);
        close(sym_ro);
        TEST_ASSERT(unlink("/tmp/jx_memfd_link") == 0);

        /* 3. /proc/<getpid()>/fd/<fd>, /proc/thread-self/fd/<fd>, and /proc/<gettid()>/fd/<fd> */
        snprintf(p, sizeof(p), "/proc/%d/fd/%d", (int)getpid(), mfd);
        int ro_pid = open(p, O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(ro_pid >= 0 && ro_pid != mfd);
        close(ro_pid);

        snprintf(p, sizeof(p), "/proc/thread-self/fd/%d", mfd);
        int ro_ts = open(p, O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(ro_ts >= 0 && ro_ts != mfd);
        close(ro_ts);

        struct memfd_tid_ctx tctx = { .mfd = mfd, .main_pid = getpid(), .ok = 0 };
        pthread_t th;
        TEST_ASSERT(pthread_create(&th, NULL, memfd_tid_thread, &tctx) == 0);
        TEST_ASSERT(pthread_join(th, NULL) == 0 && tctx.ok == 1);
        close(mfd);
    }

    /* 4. Negative tests: ALL must still return -EACCES */
    {
        /* 4a. Chromium-style shared-memory-region */
        int cfd = (int)syscall(SYS_memfd_create, "shared-memory-region",
                               MFD_CLOEXEC | MFD_ALLOW_SEALING);
        TEST_ASSERT(cfd >= 0);
        TEST_ASSERT(fcntl(cfd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL) == 0);
        snprintf(p, sizeof(p), "/proc/self/fd/%d", cfd);
        TEST_ASSERT_ERRNO(open(p, O_RDONLY | O_CLOEXEC), EACCES);
        close(cfd);

        /* 4b. Unsealed non-mozilla memfd */
        int wfd = (int)syscall(SYS_memfd_create, "wl-shm", MFD_CLOEXEC | MFD_ALLOW_SEALING);
        TEST_ASSERT(wfd >= 0);
        snprintf(p, sizeof(p), "/proc/self/fd/%d", wfd);
        TEST_ASSERT_ERRNO(open(p, O_RDONLY | O_CLOEXEC), EACCES);
        close(wfd);

        /* 4c. Prefix spoof ("mozilla-ipc2") */
        int sfd = (int)syscall(SYS_memfd_create, "mozilla-ipc2", MFD_CLOEXEC | MFD_ALLOW_SEALING);
        TEST_ASSERT(sfd >= 0);
        snprintf(p, sizeof(p), "/proc/self/fd/%d", sfd);
        TEST_ASSERT_ERRNO(open(p, O_RDONLY | O_CLOEXEC), EACCES);
        close(sfd);

        /* 4d. Sealed non-write ("mozilla-ipc" without MFD_ALLOW_SEALING => F_SEAL_SEAL only) */
        int nfd = (int)syscall(SYS_memfd_create, "mozilla-ipc", MFD_CLOEXEC);
        TEST_ASSERT(nfd >= 0);
        snprintf(p, sizeof(p), "/proc/self/fd/%d", nfd);
        TEST_ASSERT_ERRNO(open(p, O_RDONLY | O_CLOEXEC), EACCES);
        close(nfd);

        /* 4e. Disallowed open flags on valid "mozilla-ipc" */
        int vfd = (int)syscall(SYS_memfd_create, "mozilla-ipc", MFD_CLOEXEC | MFD_ALLOW_SEALING);
        TEST_ASSERT(vfd >= 0);
        snprintf(p, sizeof(p), "/proc/self/fd/%d", vfd);
        TEST_ASSERT_ERRNO(open(p, O_RDWR | O_CLOEXEC), EACCES);
        TEST_ASSERT_ERRNO(open(p, O_WRONLY | O_CLOEXEC), EACCES);
        TEST_ASSERT_ERRNO(open(p, O_RDONLY | O_NOFOLLOW | O_CLOEXEC), EACCES);
        TEST_ASSERT_ERRNO(open(p, O_RDONLY | O_DIRECTORY | O_CLOEXEC), EACCES);
        TEST_ASSERT_ERRNO(open(p, O_RDONLY | O_PATH | O_CLOEXEC), EACCES);
        TEST_ASSERT_ERRNO(open(p, O_RDONLY | O_CREAT | O_CLOEXEC, 0600), EACCES);
        TEST_ASSERT_ERRNO(open(p, O_RDONLY | O_TRUNC | O_CLOEXEC), EACCES);
        TEST_ASSERT_ERRNO(open(p, O_RDONLY | O_APPEND | O_CLOEXEC), EACCES);
#ifdef O_DIRECT
        TEST_ASSERT_ERRNO(open(p, O_RDONLY | O_DIRECT | O_CLOEXEC), EACCES);
#endif
        close(vfd);

        /* 4f. Another process's /proc/<child_pid>/fd/<N> must fail -EACCES, never dup parent's fd N */
        int info_p[2], hold_p[2];
        TEST_ASSERT(pipe(info_p) == 0 && pipe(hold_p) == 0);
        pid_t ch = fork();
        if (ch == 0) {
            close(info_p[0]);
            close(hold_p[1]);
            int cmfd = (int)syscall(SYS_memfd_create, "mozilla-ipc",
                                    MFD_CLOEXEC | MFD_ALLOW_SEALING);
            if (cmfd < 0) _exit(10);
            int target_fd = 42;
            if (dup2(cmfd, target_fd) != target_fd) _exit(11);
            close(cmfd);
            if (write(info_p[1], &target_fd, sizeof(target_fd)) != (ssize_t)sizeof(target_fd)) _exit(12);
            close(info_p[1]);
            char b = 0;
            if (read(hold_p[0], &b, 1) < 0) {}
            close(hold_p[0]);
            close(target_fd);
            _exit(0);
        }
        TEST_ASSERT(ch > 0);
        close(info_p[1]);
        close(hold_p[0]);
        int child_fd = -1;
        TEST_ASSERT(read(info_p[0], &child_fd, sizeof(child_fd)) == (ssize_t)sizeof(child_fd));
        close(info_p[0]);
        TEST_ASSERT(child_fd == 42);

        /* Also open a valid "mozilla-ipc" memfd at the exact same fd number in the parent
         * to prove /proc/<child_pid>/fd/42 does NOT erroneously dup parent's fd 42. */
        int pmfd = (int)syscall(SYS_memfd_create, "mozilla-ipc", MFD_CLOEXEC | MFD_ALLOW_SEALING);
        TEST_ASSERT(pmfd >= 0);
        TEST_ASSERT(dup2(pmfd, child_fd) == child_fd);
        close(pmfd);

        snprintf(p, sizeof(p), "/proc/%d/fd/%d", (int)ch, child_fd);
        TEST_ASSERT_ERRNO(open(p, O_RDONLY | O_CLOEXEC), EACCES);

        close(child_fd);
        close(hold_p[1]);
        int st = 0;
        TEST_ASSERT(waitpid(ch, &st, 0) == ch && WIFEXITED(st) && WEXITSTATUS(st) == 0);
    }

    /* 5. leaf_is_pass regression checks */
    {
        int reg_fd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(reg_fd >= 0);
        snprintf(p, sizeof(p), "/proc/self/fd/%d", reg_fd);
        int dup_reg = open(p, O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(dup_reg >= 0);
        char buf[128] = {0};
        TEST_ASSERT(read(dup_reg, buf, sizeof(buf) - 1) > 0 &&
                    strstr(buf, "Synthetic Oronix Test RootFS") != NULL);
        close(dup_reg);
        close(reg_fd);

        int exe_fd = open("/proc/self/exe", O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(exe_fd >= 0);
        unsigned char magic[4] = {0};
        TEST_ASSERT(read(exe_fd, magic, 4) == 4 &&
                    magic[0] == 0x7f && magic[1] == 'E' && magic[2] == 'L' && magic[3] == 'F');
        close(exe_fd);

        int mnt_fd = open("/proc/mounts", O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(mnt_fd >= 0);
        TEST_ASSERT(read(mnt_fd, buf, sizeof(buf) - 1) > 0);
        close(mnt_fd);

        int null_fd = open("/dev/null", O_RDWR | O_CLOEXEC);
        TEST_ASSERT(null_fd >= 0);
        TEST_ASSERT(write(null_fd, "abc", 3) == 3);
        TEST_ASSERT(read(null_fd, buf, 4) == 0);
        close(null_fd);

        (void)unlink("/dev/shm/jx_leaf_pass_test");
        int shm_fd = open("/dev/shm/jx_leaf_pass_test", O_CREAT | O_RDWR | O_TRUNC | O_CLOEXEC, 0600);
        TEST_ASSERT(shm_fd >= 0);
        TEST_ASSERT(write(shm_fd, "shm-ok", 6) == 6);
        close(shm_fd);
        shm_fd = open("/dev/shm/jx_leaf_pass_test", O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(shm_fd >= 0);
        memset(buf, 0, sizeof(buf));
        TEST_ASSERT(read(shm_fd, buf, 6) == 6 && memcmp(buf, "shm-ok", 6) == 0);
        close(shm_fd);
        TEST_ASSERT(unlink("/dev/shm/jx_leaf_pass_test") == 0);
    }

    /* 6. g_memfd_fw_support preserved across guest fork() + execve() */
    {
        pid_t ep = fork();
        if (ep == 0) {
            char *ea[] = { "/bin/test_android_sim", "--memfd-dup-ro-post-exec", NULL };
            execv("/bin/test_android_sim", ea);
            _exit(127);
        }
        int st = 0;
        TEST_ASSERT(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 0);
    }

    printf("MEMFD_DUP_RO_OK\n");
    return 0;
}

static int run_memfd_dup_ro_post_exec(void) {
    int mfd = (int)syscall(SYS_memfd_create, "mozilla-ipc", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    TEST_ASSERT(mfd >= 0);
    char p[64];
    snprintf(p, sizeof(p), "/proc/self/fd/%d", mfd);
    int ro = open(p, O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(ro >= 0 && ro != mfd);
    TEST_ASSERT((fcntl(ro, F_GETFD) & FD_CLOEXEC) != 0);
    close(ro);
    close(mfd);
    return 0;
}

static int run_memfd_nosys_post_exec(void) {
    TEST_ASSERT_ERRNO(syscall(SYS_memfd_create, "mozilla-ipc-test",
                              MFD_CLOEXEC | MFD_ALLOW_SEALING), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SYS_memfd_create, "mozilla-ipc",
                              MFD_CLOEXEC | MFD_ALLOW_SEALING), ENOSYS);
    int wl_fd = (int)syscall(SYS_memfd_create, "wl-shm", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    TEST_ASSERT(wl_fd >= 0);
    close(wl_fd);
    return 0;
}

static int run_memfd_nosys_fallback(void) {
    /* Exercised under wrap_android_eacces --deny-proc-fd-memfd --deny-seal-future-write
     * (Conditional-2B ancient 4.14 fallback). */
    TEST_ASSERT_ERRNO(syscall(SYS_memfd_create, "mozilla-ipc-test",
                              MFD_CLOEXEC | MFD_ALLOW_SEALING), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SYS_memfd_create, "mozilla-ipc",
                              MFD_CLOEXEC | MFD_ALLOW_SEALING), ENOSYS);

    int wl_fd = (int)syscall(SYS_memfd_create, "wl-shm", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    TEST_ASSERT(wl_fd >= 0);
    close(wl_fd);

    int spoof_fd = (int)syscall(SYS_memfd_create, "mozilla-ipc2", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    TEST_ASSERT(spoof_fd >= 0);
    close(spoof_fd);

    TEST_ASSERT_ERRNO(syscall(SYS_memfd_create, (const char *)NULL, MFD_CLOEXEC), EFAULT);

    /* g_memfd_need_nosys preserved across guest fork() + execve() */
    pid_t ep = fork();
    if (ep == 0) {
        char *ea[] = { "/bin/test_android_sim", "--memfd-nosys-post-exec", NULL };
        execv("/bin/test_android_sim", ea);
        _exit(127);
    }
    int st = 0;
    TEST_ASSERT(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    printf("MEMFD_NOSYS_FALLBACK_OK\n");
    return 0;
}

static void assert_android10_trapped_syscalls_enosys(void) {
    struct statx stx;
    memset(&stx, 0, sizeof(stx));
    TEST_ASSERT_ERRNO(syscall(SYS_statx, AT_FDCWD, "/etc/os-release", 0, STATX_BASIC_STATS, &stx), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SYS_statx, AT_FDCWD, "/nonexistent-a10-path", 0, STATX_BASIC_STATS, &stx), ENOSYS);

    int fd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(fd >= 0);
    TEST_ASSERT_ERRNO(syscall(SYS_statx, fd, "", AT_EMPTY_PATH, STATX_BASIC_STATS, &stx), ENOSYS);

    /* stat/lstat/fstat/fstatat and glibc statx() fallback must still work cleanly */
    struct stat st, fst, ast;
    TEST_ASSERT(stat("/etc/os-release", &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0);
    TEST_ASSERT(lstat("/etc/os-release", &fst) == 0 && fst.st_ino == st.st_ino);
    TEST_ASSERT(fstat(fd, &fst) == 0 && fst.st_ino == st.st_ino);
    TEST_ASSERT(fstatat(AT_FDCWD, "/etc/os-release", &ast, 0) == 0 && ast.st_ino == st.st_ino);
    memset(&stx, 0, sizeof(stx));
    TEST_ASSERT(statx(AT_FDCWD, "/etc/os-release", 0, STATX_BASIC_STATS, &stx) == 0 &&
                S_ISREG(stx.stx_mode) && stx.stx_size == (uint64_t)st.st_size);
    close(fd);

    /* Modern optional syscalls trapped by Android 10 parent seccomp must return silent ENOSYS */
    TEST_ASSERT_ERRNO(syscall(SIM_SYS_pidfd_open, getpid(), 0), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SIM_SYS_close_range, 1000U, 1001U, 0U), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SIM_SYS_pidfd_send_signal, -1, 0, NULL, 0U), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SIM_SYS_pidfd_getfd, -1, 0, 0U), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SIM_SYS_process_madvise, -1, NULL, 0UL, 0, 0U), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SIM_SYS_epoll_pwait2, -1, NULL, 1, NULL, NULL, 8UL), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SIM_SYS_landlock_create_ruleset, NULL, 0UL, 0U), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SIM_SYS_landlock_add_rule, -1, 0, NULL, 0U), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SIM_SYS_landlock_restrict_self, -1, 0U), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SIM_SYS_memfd_secret, 0U), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SIM_SYS_futex_waitv, NULL, 0U, 0U, NULL, 0), ENOSYS);
}

static int run_android10_seccomp_post_exec(void) {
    assert_android10_trapped_syscalls_enosys();
    return 0;
}

static int run_android10_seccomp_trap(void) {
    assert_android10_trapped_syscalls_enosys();

    /* Inherited cleanly across fork() and fork() + execv() */
    pid_t fp = fork();
    if (fp == 0) {
        assert_android10_trapped_syscalls_enosys();
        _exit(0);
    }
    int st = 0;
    TEST_ASSERT(fp > 0 && waitpid(fp, &st, 0) == fp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    pid_t ep = fork();
    if (ep == 0) {
        char *ea[] = { "/bin/test_android_sim", "--android10-seccomp-post-exec", NULL };
        execv("/bin/test_android_sim", ea);
        _exit(127);
    }
    TEST_ASSERT(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    /* Nested guest BPF blocking statx with EPERM must still be honored via check_guest_bpf_trap */
    pid_t gp = fork();
    if (gp == 0) {
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_statx, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        struct sock_fprog pr = { .len = (unsigned short)(sizeof(flt) / sizeof(flt[0])), .filter = flt };
        TEST_ASSERT(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr) == 0);
        struct statx stx;
        memset(&stx, 0, sizeof(stx));
        TEST_ASSERT_ERRNO(syscall(SYS_statx, AT_FDCWD, "/etc/os-release", 0, STATX_BASIC_STATS, &stx), EPERM);
        _exit(0);
    }
    TEST_ASSERT(gp > 0 && waitpid(gp, &st, 0) == gp && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    printf("ANDROID10_SECCOMP_TRAP_OK\n");
    return 0;
}

static void assert_statx_zero_trap_enosys(void) {
    int fd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(fd >= 0);
    unsigned char *astk = mmap(NULL, 32768, PROT_READ | PROT_WRITE,
                               MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    TEST_ASSERT(astk != MAP_FAILED);
    stack_t nss = { .ss_sp = astk, .ss_flags = 0, .ss_size = 32768 };
    TEST_ASSERT(sigaltstack(&nss, NULL) == 0);

    /* When host/kernel returns -ENOSYS for statx, janux BPF must answer SYS_statx directly
     * in kernel with SECCOMP_RET_ERRNO|ENOSYS (0 bytes touched on sigaltstack). */
    memset(astk, 0xAA, 32768);
    struct statx stx;
    memset(&stx, 0, sizeof(stx));
    TEST_ASSERT_ERRNO(syscall(SYS_statx, AT_FDCWD, "/etc/os-release", 0, STATX_BASIC_STATS, &stx), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SYS_statx, AT_FDCWD, "/nonexistent-a10-path", 0, STATX_BASIC_STATS, &stx), ENOSYS);
    TEST_ASSERT_ERRNO(syscall(SYS_statx, fd, "", AT_EMPTY_PATH, STATX_BASIC_STATS, &stx), ENOSYS);

    size_t touched = 0;
    for (size_t i = 0; i < 32768; i++) {
        if (astk[i] != 0xAA) touched++;
    }
    TEST_ASSERT(touched == 0);

    /* Positive control: stat/newfstatat MUST trap via SIGSYS (touches astk) and succeed */
    struct stat st;
    TEST_ASSERT(stat("/etc/os-release", &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0);
    for (size_t i = 0; i < 32768; i++) {
        if (astk[i] != 0xAA) touched++;
    }
    TEST_ASSERT(touched > 0);

    stack_t dss = { .ss_sp = NULL, .ss_flags = SS_DISABLE, .ss_size = 0 };
    TEST_ASSERT(sigaltstack(&dss, NULL) == 0);
    TEST_ASSERT(munmap(astk, 32768) == 0);
    close(fd);
}

static int run_statx_enosys_post_exec(void) {
    assert_statx_zero_trap_enosys();
    return 0;
}

static int run_statx_enosys_bpf(void) {
    assert_statx_zero_trap_enosys();

    pid_t ep = fork();
    if (ep == 0) {
        char *ea[] = { "/bin/test_android_sim", "--statx-enosys-post-exec", NULL };
        execv("/bin/test_android_sim", ea);
        _exit(127);
    }
    int st = 0;
    TEST_ASSERT(ep > 0 && waitpid(ep, &st, 0) == ep && WIFEXITED(st) && WEXITSTATUS(st) == 0);

    printf("STATX_ENOSYS_BPF_OK\n");
    return 0;
}

static int run_trap_unknown_nr(void) {
    TEST_ASSERT_ERRNO(syscall(999L), ENOSYS);
    printf("TRAP_UNKNOWN_NR_OK\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--proc-fallback") == 0) return run_proc_fallback();
    if (argc >= 2 && strcmp(argv[1], "--linkat-fallback") == 0) return run_linkat_fallback(0);
    if (argc >= 2 && strcmp(argv[1], "--linkat-fallback-cfr-enosys") == 0) return run_linkat_fallback(ENOSYS);
    if (argc >= 2 && strcmp(argv[1], "--linkat-fallback-cfr-exdev") == 0) return run_linkat_fallback(EXDEV);
    if (argc >= 2 && strcmp(argv[1], "--linkat-cfr-eio") == 0) return run_linkat_cfr_eio();
    if (argc >= 2 && strcmp(argv[1], "--tcgets2-fallback") == 0) return run_tcgets2_fallback();
    if (argc >= 2 && strcmp(argv[1], "--netlink-fallback") == 0) return run_netlink_fallback();
    if (argc >= 2 && strcmp(argv[1], "--netlink-getlink32") == 0) return run_netlink_getlink32();
    if (argc >= 2 && strcmp(argv[1], "--robust-list-fallback") == 0) return run_robust_list_fallback();
    if (argc >= 3 && strcmp(argv[1], "--robust-post-exec") == 0) return run_robust_post_exec(argv[2]);
    if (argc >= 2 && strcmp(argv[1], "--proc-net-tcp") == 0) return run_proc_net_tcp_fallback();
    if (argc >= 2 && strcmp(argv[1], "--proc-net-post-exec") == 0) return run_proc_net_post_exec();
    if (argc >= 3 && strcmp(argv[1], "--proc-net-lsof") == 0) return run_proc_net_lsof(argv[2]);
    if (argc >= 2 && strcmp(argv[1], "--memfd-dup-ro") == 0) return run_memfd_dup_ro();
    if (argc >= 2 && strcmp(argv[1], "--memfd-dup-ro-post-exec") == 0) return run_memfd_dup_ro_post_exec();
    if (argc >= 2 && strcmp(argv[1], "--memfd-nosys-fallback") == 0) return run_memfd_nosys_fallback();
    if (argc >= 2 && strcmp(argv[1], "--memfd-nosys-post-exec") == 0) return run_memfd_nosys_post_exec();
    if (argc >= 2 && strcmp(argv[1], "--android10-seccomp-trap") == 0) return run_android10_seccomp_trap();
    if (argc >= 2 && strcmp(argv[1], "--android10-seccomp-post-exec") == 0) return run_android10_seccomp_post_exec();
    if (argc >= 2 && strcmp(argv[1], "--statx-enosys-bpf") == 0) return run_statx_enosys_bpf();
    if (argc >= 2 && strcmp(argv[1], "--statx-enosys-post-exec") == 0) return run_statx_enosys_post_exec();
    if (argc >= 2 && strcmp(argv[1], "--trap-unknown-nr") == 0) return run_trap_unknown_nr();
    return run_baseline();
}
