#define _GNU_SOURCE
#include "../harness.h"

#include <linux/filter.h>
#include <linux/netlink.h>
#include <linux/seccomp.h>
#include <net/if.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stddef.h>
#include <sys/epoll.h>
#include <sys/inotify.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <sys/wait.h>
#include "jx_vinput_proto.h"

static int g_alt_fd = -1;
static volatile sig_atomic_t g_alt_ok = 0;

static void altstack_usr1_fn(int sig) {
    (void)sig;
    struct stat st;
    int ver = 0;
    if (stat("/dev/input/event0", &st) == 0 && S_ISCHR(st.st_mode) &&
        fstat(g_alt_fd, &st) == 0 && S_ISCHR(st.st_mode) &&
        ioctl(g_alt_fd, GP_EVIOCGVERSION, &ver) == 0 && ver == (int)GP_EV_VERSION) {
        g_alt_ok = 1;
    }
}

static void *mt_ioctl_worker(void *arg) {
    int fd = *(int *)arg;
    for (int i = 0; i < 50; i++) {
        struct stat st;
        TEST_ASSERT(fstat(fd, &st) == 0 && S_ISCHR(st.st_mode) &&
                    major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
        int ver = 0;
        TEST_ASSERT(ioctl(fd, GP_EVIOCGVERSION, &ver) == 0 && ver == (int)GP_EV_VERSION);
        struct gp_input_id id;
        memset(&id, 0, sizeof(id));
        TEST_ASSERT(ioctl(fd, GP_EVIOCGID, &id) == 0 && id.vendor == GP_VIRTUAL_VENDOR);
        char name[64] = {0};
        long n = ioctl(fd, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GNAME, sizeof(name)), name);
        TEST_ASSERT(n > 0 && strcmp(name, "Oronix Virtual Gamepad") == 0);
    }
    return NULL;
}

static void *mt_exec_hammer(void *arg) {
    int fd = *(int *)arg;
    for (;;) {
        int ver = 0;
        (void)ioctl(fd, GP_EVIOCGVERSION, &ver);
    }
    return NULL;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--uevent-only") == 0) {
        /* Verify virtual idle NETLINK_KOBJECT_UEVENT fallback when kernel denies socket(AF_NETLINK, *, 15) */
        int ufd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC | SOCK_NONBLOCK, 15 /* NETLINK_KOBJECT_UEVENT */);
        TEST_ASSERT(ufd >= 0);
        int fdfl = fcntl(ufd, F_GETFD);
        TEST_ASSERT(fdfl >= 0 && (fdfl & FD_CLOEXEC) != 0);
        int fl = fcntl(ufd, F_GETFL);
        TEST_ASSERT(fl >= 0 && (fl & O_NONBLOCK) != 0);

        /* libudev udev_monitor_new_from_netlink() sequence: SO_PASSCRED, SO_ATTACH_FILTER, bind, getsockname */
        int one = 1;
        TEST_ASSERT(setsockopt(ufd, SOL_SOCKET, SO_PASSCRED, &one, sizeof(one)) == 0);
        struct sock_filter uflt[] = {
            BPF_STMT(BPF_RET | BPF_K, 0xFFFFFFFFU),
        };
        struct sock_fprog upr = { .len = 1, .filter = uflt };
        TEST_ASSERT(setsockopt(ufd, SOL_SOCKET, SO_ATTACH_FILTER, &upr, sizeof(upr)) == 0);

        struct sockaddr_nl snl;
        memset(&snl, 0, sizeof(snl));
        snl.nl_family = AF_NETLINK;
        snl.nl_pid = 0;
        snl.nl_groups = 2;
        TEST_ASSERT(bind(ufd, (struct sockaddr *)&snl, sizeof(snl)) == 0);

        struct sockaddr_nl gnl;
        memset(&gnl, 0xCC, sizeof(gnl));
        socklen_t gnl_len = sizeof(gnl);
        TEST_ASSERT(getsockname(ufd, (struct sockaddr *)&gnl, &gnl_len) == 0);
        TEST_ASSERT(gnl_len == sizeof(gnl));
        TEST_ASSERT(gnl.nl_family == AF_NETLINK && gnl.nl_pid == (uint32_t)getpid() && gnl.nl_groups == 2);

        /* poll() must sleep cleanly without busy-looping (no POLLIN, no POLLHUP, no POLLERR) */
        struct pollfd pfd = { .fd = ufd, .events = POLLIN, .revents = 0 };
        TEST_ASSERT(poll(&pfd, 1, 30) == 0 && pfd.revents == 0);

        /* Non-blocking recvmsg returns -EAGAIN */
        char rbuf[64];
        struct iovec riov = { rbuf, sizeof(rbuf) };
        struct msghdr rmsg;
        memset(&rmsg, 0, sizeof(rmsg));
        rmsg.msg_iov = &riov;
        rmsg.msg_iovlen = 1;
        errno = 0;
        TEST_ASSERT(recvmsg(ufd, &rmsg, MSG_DONTWAIT) == -1 && (errno == EAGAIN || errno == EWOULDBLOCK));

        /* Identity survives dup() and fork() statelessly */
        int dufd = dup(ufd);
        TEST_ASSERT(dufd >= 0);
        gnl_len = sizeof(gnl);
        memset(&gnl, 0, sizeof(gnl));
        TEST_ASSERT(getsockname(dufd, (struct sockaddr *)&gnl, &gnl_len) == 0);
        TEST_ASSERT(gnl.nl_family == AF_NETLINK && gnl.nl_pid == (uint32_t)getpid() && gnl.nl_groups == 2);
        close(dufd);

        pid_t up = fork();
        if (up == 0) {
            struct sockaddr_nl cnl;
            socklen_t clen = sizeof(cnl);
            memset(&cnl, 0, sizeof(cnl));
            TEST_ASSERT(getsockname(ufd, (struct sockaddr *)&cnl, &clen) == 0);
            TEST_ASSERT(cnl.nl_family == AF_NETLINK && cnl.nl_pid == (uint32_t)getpid() && cnl.nl_groups == 2);
            _exit(0);
        }
        int wst = 0;
        TEST_ASSERT(up > 0 && waitpid(up, &wst, 0) == up && WIFEXITED(wst) && WEXITSTATUS(wst) == 0);

        /* Normal NETLINK_ROUTE and AF_UNIX sockets remain unaffected */
        int rnl = socket(AF_NETLINK, SOCK_DGRAM | SOCK_CLOEXEC, NETLINK_ROUTE);
        TEST_ASSERT(rnl >= 0);
        close(rnl);
        int us = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
        TEST_ASSERT(us >= 0);
        close(us);

        close(ufd);
        printf("UEVENT_FALLBACK_OK\n");
        return 0;
    }

    if (argc >= 2 && strcmp(argv[1], "--uevent-denied-no-vinput") == 0) {
        TEST_ASSERT_ERRNO(socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, 15), EACCES);
        printf("UEVENT_DENIED_OK\n");
        return 0;
    }

    if (argc >= 4 && strcmp(argv[1], "--post-exec") == 0) {
        int keep_fd = atoi(argv[2]);
        int closed_fd = atoi(argv[3]);
        struct stat st;
        TEST_ASSERT(fstat(keep_fd, &st) == 0 && S_ISCHR(st.st_mode));
        TEST_ASSERT(major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
        int ver = 0;
        TEST_ASSERT(ioctl(keep_fd, GP_EVIOCGVERSION, &ver) == 0 && ver == (int)GP_EV_VERSION);
        TEST_ASSERT_ERRNO(fstat(closed_fd, &st), EBADF);
        return 0;
    }

    /* 1. stat/lstat/fstat/newfstatat(AT_EMPTY_PATH)/statx S_IFCHR (13, 64), symlink stays S_ISLNK, regular file & socket untouched */
    struct stat st;
    TEST_ASSERT(stat("/dev/input/event0", &st) == 0);
    TEST_ASSERT(S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 64 && st.st_size == 0);
    TEST_ASSERT(lstat("/dev/input/event0", &st) == 0);
    TEST_ASSERT(S_ISCHR(st.st_mode) && major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    struct statx stx;
    TEST_ASSERT(statx(AT_FDCWD, "/dev/input/event0", 0, STATX_BASIC_STATS, &stx) == 0);
    TEST_ASSERT(S_ISCHR(stx.stx_mode) && stx.stx_rdev_major == 13 && stx.stx_rdev_minor == 64);

    (void)unlink("/tmp/ev0_symlink");
    TEST_ASSERT(symlink("/dev/input/event0", "/tmp/ev0_symlink") == 0);
    TEST_ASSERT(lstat("/tmp/ev0_symlink", &st) == 0 && S_ISLNK(st.st_mode));
    TEST_ASSERT(stat("/tmp/ev0_symlink", &st) == 0 && S_ISCHR(st.st_mode) &&
                major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);

    TEST_ASSERT(stat("/dev/input/regular.txt", &st) == 0 && S_ISREG(st.st_mode));
    int reg_sock = socket(AF_UNIX, SOCK_SEQPACKET, 0);
    TEST_ASSERT(reg_sock >= 0);
    TEST_ASSERT(fstat(reg_sock, &st) == 0 && S_ISSOCK(st.st_mode));
    close(reg_sock);

    TEST_ASSERT_ERRNO(open("/dev/input/event9", O_RDONLY), ENOENT);

    int fd0 = open("/dev/input/event0", O_RDWR | O_NONBLOCK);
    TEST_ASSERT(fd0 >= 0);
    TEST_ASSERT(fstat(fd0, &st) == 0 && S_ISCHR(st.st_mode) &&
                major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    TEST_ASSERT(fstatat(fd0, "", &st, AT_EMPTY_PATH) == 0 && S_ISCHR(st.st_mode) &&
                major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    TEST_ASSERT(statx(fd0, "", AT_EMPTY_PATH, STATX_BASIC_STATS, &stx) == 0);
    TEST_ASSERT(S_ISCHR(stx.stx_mode) && stx.stx_rdev_major == 13 && stx.stx_rdev_minor == 64);

    /* Virtual FD must not leak socket identity via getsockname/getpeername/getsockopt or clobber buffers */
    struct sockaddr_un gsn;
    memset(&gsn, 0x5A, sizeof(gsn));
    socklen_t gsn_len = sizeof(gsn);
    TEST_ASSERT_ERRNO(getsockname(fd0, (struct sockaddr *)&gsn, &gsn_len), ENOTSOCK);
    TEST_ASSERT(gsn_len == sizeof(gsn));
    for (size_t i = 0; i < sizeof(gsn); i++) TEST_ASSERT(((unsigned char *)&gsn)[i] == 0x5A);
    TEST_ASSERT_ERRNO(getsockname(fd0, NULL, NULL), ENOTSOCK);

    struct sockaddr_un gpn;
    memset(&gpn, 0x6B, sizeof(gpn));
    socklen_t gpn_len = sizeof(gpn);
    TEST_ASSERT_ERRNO(getpeername(fd0, (struct sockaddr *)&gpn, &gpn_len), ENOTSOCK);
    TEST_ASSERT(gpn_len == sizeof(gpn));
    for (size_t i = 0; i < sizeof(gpn); i++) TEST_ASSERT(((unsigned char *)&gpn)[i] == 0x6B);

    int stype = 0x12345678;
    socklen_t stype_len = sizeof(stype);
    TEST_ASSERT_ERRNO(getsockopt(fd0, SOL_SOCKET, SO_TYPE, &stype, &stype_len), ENOTSOCK);
    TEST_ASSERT(stype == 0x12345678);
    struct ucred ucr;
    socklen_t ucr_len = sizeof(ucr);
    TEST_ASSERT_ERRNO(getsockopt(fd0, SOL_SOCKET, SO_PEERCRED, &ucr, &ucr_len), ENOTSOCK);

    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    strcpy(ifr.ifr_name, "lo");
    TEST_ASSERT_ERRNO(ioctl(fd0, SIOCGIFINDEX, &ifr), ENOTTY);

    /* O_CREAT | O_EXCL on existing virtual input device must return -EEXIST */
    TEST_ASSERT_ERRNO(open("/dev/input/event0", O_RDWR | O_CREAT | O_EXCL, 0600), EEXIST);

    /* O_PATH open on virtual input device must still stat as S_IFCHR (13, 64) */
    int opfd = open("/dev/input/event0", O_PATH | O_CLOEXEC);
    TEST_ASSERT(opfd >= 0);
    TEST_ASSERT(fstat(opfd, &st) == 0 && S_ISCHR(st.st_mode) &&
                major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    TEST_ASSERT(fstatat(opfd, "", &st, AT_EMPTY_PATH) == 0 && S_ISCHR(st.st_mode) &&
                major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    TEST_ASSERT(statx(opfd, "", AT_EMPTY_PATH, STATX_BASIC_STATS, &stx) == 0 &&
                S_ISCHR(stx.stx_mode) && stx.stx_rdev_major == 13 && stx.stx_rdev_minor == 64);
    close(opfd);

    /* /sys/dev/char bind must serve virtual 13:64 while falling back to host passthrough for non-gamepad 1:3 (/dev/null) */
    {
        char lnk[256];
        ssize_t ll = readlink("/sys/dev/char/13:64", lnk, sizeof(lnk) - 1);
        TEST_ASSERT(ll > 0);
        lnk[ll] = '\0';
        TEST_ASSERT(strcmp(lnk, "../../devices/virtual/input/input0/event0") == 0);

        ll = readlink("/sys/dev/char/1:3", lnk, sizeof(lnk) - 1);
        TEST_ASSERT(ll > 0);
        lnk[ll] = '\0';
        TEST_ASSERT(strstr(lnk, "null") != NULL);
        TEST_ASSERT(stat("/sys/dev/char/1:3/uevent", &st) == 0 && S_ISREG(st.st_mode));
    }

    /* 2. read() single 24B event & batch buffer + epoll_pwait wakeup + write(EV_FF) direct delivery */
    int epfd = epoll_create1(EPOLL_CLOEXEC);
    TEST_ASSERT(epfd >= 0);
    struct epoll_event eev = { .events = EPOLLIN, .data.fd = fd0 };
    TEST_ASSERT(epoll_ctl(epfd, EPOLL_CTL_ADD, fd0, &eev) == 0);
    struct epoll_event out_ev;
    TEST_ASSERT(epoll_pwait(epfd, &out_ev, 1, 1000, NULL) == 1 && out_ev.data.fd == fd0);

    struct gp_input_event ev1;
    TEST_ASSERT(read(fd0, &ev1, sizeof(ev1)) == (ssize_t)sizeof(ev1));
    TEST_ASSERT(ev1.type == GP_EV_KEY && ev1.code == GP_BTN_SOUTH && ev1.value == 1);

    struct gp_input_event batch[8];
    TEST_ASSERT(read(fd0, batch, sizeof(batch)) == (ssize_t)(3 * sizeof(struct gp_input_event)));
    TEST_ASSERT(batch[0].type == GP_EV_ABS && batch[0].code == GP_ABS_X && batch[0].value == 1234);
    TEST_ASSERT(batch[1].type == GP_EV_ABS && batch[1].code == GP_ABS_Y && batch[1].value == -5678);
    TEST_ASSERT(batch[2].type == GP_EV_SYN && batch[2].code == GP_SYN_REPORT && batch[2].value == 0);

    struct gp_input_event ff_play = { 0, 0, GP_EV_FF, 3, 1 };
    TEST_ASSERT(write(fd0, &ff_play, sizeof(ff_play)) == (ssize_t)sizeof(ff_play));
    TEST_ASSERT(epoll_pwait(epfd, &out_ev, 1, 1000, NULL) == 1);
    struct gp_input_event ack;
    TEST_ASSERT(read(fd0, &ack, sizeof(ack)) == (ssize_t)sizeof(ack));
    TEST_ASSERT(ack.type == GP_EV_KEY && ack.code == GP_BTN_START && ack.value == 1);
    close(epfd);

    /* 3. All evdev ioctls + EVIOCSFF writeback + value args + invalid pointer -EFAULT */
    int ver = 0;
    TEST_ASSERT(ioctl(fd0, GP_EVIOCGVERSION, &ver) == 0 && ver == (int)GP_EV_VERSION);
    struct gp_input_id id;
    memset(&id, 0, sizeof(id));
    TEST_ASSERT(ioctl(fd0, GP_EVIOCGID, &id) == 0);
    TEST_ASSERT(id.bustype == GP_BUS_VIRTUAL && id.vendor == GP_VIRTUAL_VENDOR &&
                id.product == GP_VIRTUAL_PRODUCT && id.version == GP_VIRTUAL_VERSION);

    char gname[64] = {0};
    long gnr = ioctl(fd0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GNAME, sizeof(gname)), gname);
    TEST_ASSERT(gnr == (long)(strlen("Oronix Virtual Gamepad") + 1));
    TEST_ASSERT(strcmp(gname, "Oronix Virtual Gamepad") == 0);

    uint8_t evbits[8] = {0};
    long gbr = ioctl(fd0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GBIT_MIN + 0, sizeof(evbits)), evbits);
    TEST_ASSERT(gbr == (long)sizeof(evbits));
    TEST_ASSERT((evbits[0] & (1U << GP_EV_KEY)) && (evbits[0] & (1U << GP_EV_ABS)));
    uint8_t keybits[96] = {0};
    TEST_ASSERT(ioctl(fd0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GBIT_MIN + GP_EV_KEY, sizeof(keybits)), keybits) ==
                (long)sizeof(keybits));
    TEST_ASSERT((keybits[GP_BTN_SOUTH / 8] & (1U << (GP_BTN_SOUTH & 7))) != 0);

    struct gp_input_absinfo ai;
    memset(&ai, 0, sizeof(ai));
    TEST_ASSERT(ioctl(fd0, GP_IOC(GP_IOC_READ, 'E', GP_EVIOC_NR_GABS_MIN + GP_ABS_X, sizeof(ai)), &ai) == 0);
    TEST_ASSERT(ai.minimum == -32768 && ai.maximum == 32767 && ai.flat == 128);

    int neff = 0;
    TEST_ASSERT(ioctl(fd0, GP_EVIOCGEFFECTS, &neff) == 0 && neff == GP_MAX_EFFECTS);

    struct gp_ff_effect eff;
    memset(&eff, 0, sizeof(eff));
    eff.type = GP_FF_RUMBLE;
    eff.id = -1;
    eff.replay_length = 200;
    eff.u.rumble.strong_magnitude = 0x8000;
    TEST_ASSERT(ioctl(fd0, GP_EVIOCSFF, &eff) == 0 && eff.id == 3);
    TEST_ASSERT(ioctl(fd0, GP_EVIOCRMFF, (void *)(uintptr_t)3) == 0);
    TEST_ASSERT(ioctl(fd0, GP_EVIOCGRAB, (void *)(uintptr_t)1) == 0);
    TEST_ASSERT(ioctl(fd0, GP_EVIOCGRAB, (void *)(uintptr_t)0) == 0);

    /* Read-only open rejects EVIOCSFF with EACCES */
    int fd0_ro = open("/dev/input/event0", O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(fd0_ro >= 0);
    TEST_ASSERT_ERRNO(ioctl(fd0_ro, GP_EVIOCSFF, &eff), EACCES);
    close(fd0_ro);

    /* Invalid pointer must return -EFAULT without SIGSEGV */
    TEST_ASSERT_ERRNO(ioctl(fd0, GP_EVIOCGVERSION, NULL), EFAULT);
    TEST_ASSERT_ERRNO(ioctl(fd0, GP_EVIOCGVERSION, (void *)0x1), EFAULT);
    TEST_ASSERT_ERRNO(ioctl(fd0, GP_EVIOCSFF, (void *)0x1), EFAULT);

    /* 4. dup / fork / execve (non-O_CLOEXEC) / SCM_RIGHTS + close & FD reuse hygiene */
    int d_fd = dup(fd0);
    TEST_ASSERT(d_fd >= 0);
    TEST_ASSERT(fstat(d_fd, &st) == 0 && S_ISCHR(st.st_mode) &&
                major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    ver = 0;
    TEST_ASSERT(ioctl(d_fd, GP_EVIOCGVERSION, &ver) == 0 && ver == (int)GP_EV_VERSION);
    close(d_fd);
    int reused = open("/etc/os-release", O_RDONLY);
    TEST_ASSERT(reused == d_fd);
    TEST_ASSERT(fstat(reused, &st) == 0 && S_ISREG(st.st_mode));
    close(reused);

    pid_t fp = fork();
    if (fp == 0) {
        TEST_ASSERT(fstat(fd0, &st) == 0 && S_ISCHR(st.st_mode));
        int cver = 0;
        TEST_ASSERT(ioctl(fd0, GP_EVIOCGVERSION, &cver) == 0 && cver == (int)GP_EV_VERSION);
        _exit(0);
    }
    int st_w = 0;
    TEST_ASSERT(fp > 0 && waitpid(fp, &st_w, 0) == fp && WIFEXITED(st_w) && WEXITSTATUS(st_w) == 0);

    /* execve inherits non-O_CLOEXEC fd0, closes O_CLOEXEC fd_ce */
    int fd_ce = open("/dev/input/event0", O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(fd_ce >= 0);
    fp = fork();
    if (fp == 0) {
        char s1[16], s2[16];
        snprintf(s1, sizeof(s1), "%d", fd0);
        snprintf(s2, sizeof(s2), "%d", fd_ce);
        char *ea[] = { "/bin/vinput_guest_test", "--post-exec", s1, s2, NULL };
        execv("/bin/vinput_guest_test", ea);
        _exit(127);
    }
    TEST_ASSERT(fp > 0 && waitpid(fp, &st_w, 0) == fp && WIFEXITED(st_w) && WEXITSTATUS(st_w) == 0);
    close(fd_ce);

    /* SCM_RIGHTS transfer preserves virtual FD identity */
    int spair[2];
    TEST_ASSERT(socketpair(AF_UNIX, SOCK_DGRAM, 0, spair) == 0);
    char dummy = 'A';
    struct iovec siov = { &dummy, 1 };
    union { char buf[CMSG_SPACE(sizeof(int))]; struct cmsghdr align; } cmsg_u;
    memset(&cmsg_u, 0, sizeof(cmsg_u));
    struct msghdr smsg;
    memset(&smsg, 0, sizeof(smsg));
    smsg.msg_iov = &siov;
    smsg.msg_iovlen = 1;
    smsg.msg_control = cmsg_u.buf;
    smsg.msg_controllen = sizeof(cmsg_u.buf);
    struct cmsghdr *cm = CMSG_FIRSTHDR(&smsg);
    TEST_ASSERT(cm != NULL);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cm), &fd0, sizeof(int));
    TEST_ASSERT(sendmsg(spair[0], &smsg, 0) == 1);

    char rdummy = 0;
    struct iovec riov = { &rdummy, 1 };
    memset(&cmsg_u, 0, sizeof(cmsg_u));
    struct msghdr rmsg;
    memset(&rmsg, 0, sizeof(rmsg));
    rmsg.msg_iov = &riov;
    rmsg.msg_iovlen = 1;
    rmsg.msg_control = cmsg_u.buf;
    rmsg.msg_controllen = sizeof(cmsg_u.buf);
    TEST_ASSERT(recvmsg(spair[1], &rmsg, 0) == 1 && rdummy == 'A');
    cm = CMSG_FIRSTHDR(&rmsg);
    TEST_ASSERT(cm && cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS);
    int rfd = -1;
    memcpy(&rfd, CMSG_DATA(cm), sizeof(int));
    TEST_ASSERT(rfd >= 0);
    TEST_ASSERT(fstat(rfd, &st) == 0 && S_ISCHR(st.st_mode) &&
                major(st.st_rdev) == 13 && minor(st.st_rdev) == 64);
    ver = 0;
    TEST_ASSERT(ioctl(rfd, GP_EVIOCGVERSION, &ver) == 0 && ver == (int)GP_EV_VERSION);
    close(rfd);
    close(spair[0]);
    close(spair[1]);

    /* 5. g_tcgets2_denied isolation: non-virtual FD 'E' ioctl returns ENOTTY (not EACCES) after TCGETS2 */
    int reg_fd = open("/etc/os-release", O_RDONLY);
    TEST_ASSERT(reg_fd >= 0);
    char t2buf[64];
    (void)ioctl(reg_fd, 0x802c542aU /* TCGETS2 */, t2buf);
    TEST_ASSERT_ERRNO(ioctl(reg_fd, GP_EVIOCGVERSION, &ver), ENOTTY);
    close(reg_fd);

    /* 6. Hotplug inotify IN_CREATE / IN_DELETE + post-disconnect ioctl -> ENODEV while fstat stays S_IFCHR */
    int ifd = inotify_init1(IN_CLOEXEC);
    TEST_ASSERT(ifd >= 0);
    TEST_ASSERT(inotify_add_watch(ifd, "/dev/input", IN_CREATE | IN_DELETE) >= 0);
    TEST_ASSERT(ioctl(fd0, GP_EVIOCGRAB, (void *)(uintptr_t)99) == 0);
    char ibuf[512];
    ssize_t in = read(ifd, ibuf, sizeof(ibuf));
    TEST_ASSERT(in >= (ssize_t)sizeof(struct inotify_event));
    struct inotify_event *ie = (struct inotify_event *)(void *)ibuf;
    TEST_ASSERT((ie->mask & IN_CREATE) && strcmp(ie->name, "event3") == 0);
    TEST_ASSERT(stat("/dev/input/event3", &st) == 0 && S_ISCHR(st.st_mode) &&
                major(st.st_rdev) == 13 && minor(st.st_rdev) == 67);

    TEST_ASSERT(ioctl(fd0, GP_EVIOCGRAB, (void *)(uintptr_t)98) == 0);
    in = read(ifd, ibuf, sizeof(ibuf));
    TEST_ASSERT(in >= (ssize_t)sizeof(struct inotify_event));
    ie = (struct inotify_event *)(void *)ibuf;
    TEST_ASSERT((ie->mask & IN_DELETE) && strcmp(ie->name, "event3") == 0);
    TEST_ASSERT_ERRNO(stat("/dev/input/event3", &st), ENOENT);
    close(ifd);

    int fd1 = open("/dev/input/event1", O_RDWR | O_NONBLOCK);
    TEST_ASSERT(fd1 >= 0);
    TEST_ASSERT(ioctl(fd1, GP_EVIOCGVERSION, &ver) == 0);
    TEST_ASSERT(ioctl(fd1, GP_EVIOCREVOKE, (void *)(uintptr_t)0) == 0);
    TEST_ASSERT_ERRNO(ioctl(fd1, GP_EVIOCGVERSION, &ver), ENODEV);
    TEST_ASSERT(fstat(fd1, &st) == 0 && S_ISCHR(st.st_mode) &&
                major(st.st_rdev) == 13 && minor(st.st_rdev) == 65);
    close(fd1);

    /* 7. 32 KiB sigaltstack + multi-thread concurrent ioctl + multithreaded execve + hung-server timeout (~500ms) */
    void *astk = mmap(NULL, 32768, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    TEST_ASSERT(astk != MAP_FAILED);
    stack_t nss = { .ss_sp = astk, .ss_flags = 0, .ss_size = 32768 };
    TEST_ASSERT(sigaltstack(&nss, NULL) == 0);
    g_alt_fd = fd0;
    g_alt_ok = 0;
    struct sigaction asa, aold;
    memset(&asa, 0, sizeof(asa));
    asa.sa_handler = altstack_usr1_fn;
    asa.sa_flags = SA_ONSTACK;
    TEST_ASSERT(sigaction(SIGUSR1, &asa, &aold) == 0);
    TEST_ASSERT(raise(SIGUSR1) == 0 && g_alt_ok == 1);
    TEST_ASSERT(sigaction(SIGUSR1, &aold, NULL) == 0);
    stack_t dss = { .ss_sp = NULL, .ss_flags = SS_DISABLE, .ss_size = 0 };
    TEST_ASSERT(sigaltstack(&dss, NULL) == 0);
    TEST_ASSERT(munmap(astk, 32768) == 0);

    pthread_t th[8];
    for (int i = 0; i < 8; i++) TEST_ASSERT(pthread_create(&th[i], NULL, mt_ioctl_worker, &fd0) == 0);
    for (int i = 0; i < 8; i++) TEST_ASSERT(pthread_join(th[i], NULL) == 0);

    /* Multithreaded execve while worker threads hammer vinput ioctl */
    int fd_ce2 = open("/dev/input/event0", O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(fd_ce2 >= 0);
    fp = fork();
    if (fp == 0) {
        pthread_t hth[4];
        for (int i = 0; i < 4; i++) TEST_ASSERT(pthread_create(&hth[i], NULL, mt_exec_hammer, &fd0) == 0);
        char s1[16], s2[16];
        snprintf(s1, sizeof(s1), "%d", fd0);
        snprintf(s2, sizeof(s2), "%d", fd_ce2);
        char *ea[] = { "/bin/vinput_guest_test", "--post-exec", s1, s2, NULL };
        execv("/bin/vinput_guest_test", ea);
        _exit(127);
    }
    TEST_ASSERT(fp > 0 && waitpid(fp, &st_w, 0) == fp && WIFEXITED(st_w) && WEXITSTATUS(st_w) == 0);
    close(fd_ce2);

    /* Hung-server timeout returns error within ~500ms */
    int fd2 = open("/dev/input/event2", O_RDONLY | O_NONBLOCK);
    TEST_ASSERT(fd2 >= 0);
    int64_t t0 = test_now_ms();
    errno = 0;
    int hr = ioctl(fd2, GP_EVIOCGVERSION, &ver);
    int64_t dt = test_now_ms() - t0;
    TEST_ASSERT(hr == -1 && (errno == ETIMEDOUT || errno == ENODEV));
    TEST_ASSERT(dt >= 400 && dt < 1500);
    close(fd2);

    /* 8. Nested guest seccomp filter blocking socket/connect/sendmsg/recvmsg still permits virtual openat/ioctl */
    fp = fork();
    if (fp == 0) {
        struct sock_filter flt[] = {
            BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_socket, 3, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_connect, 2, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_sendmsg, 1, 0),
            BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_recvmsg, 0, 1),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
            BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        };
        struct sock_fprog pr = { .len = (unsigned short)(sizeof(flt) / sizeof(flt[0])), .filter = flt };
        TEST_ASSERT(syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &pr) == 0);
        TEST_ASSERT_ERRNO(socket(AF_UNIX, SOCK_STREAM, 0), EPERM);
        int sfd = open("/dev/input/event0", O_RDWR | O_NONBLOCK);
        TEST_ASSERT(sfd >= 0);
        int sver = 0;
        TEST_ASSERT(ioctl(sfd, GP_EVIOCGVERSION, &sver) == 0 && sver == (int)GP_EV_VERSION);
        TEST_ASSERT(fstat(sfd, &st) == 0 && S_ISCHR(st.st_mode));
        close(sfd);
        _exit(0);
    }
    TEST_ASSERT(fp > 0 && waitpid(fp, &st_w, 0) == fp && WIFEXITED(st_w) && WEXITSTATUS(st_w) == 0);

    /* 9. Hidraw ('H' nr != 0) traps & dispatches properly while DMA_HEAP_IOCTL_ALLOC ('H' nr == 0) bypasses SIGSYS */
    {
        struct test_hidraw_devinfo {
            uint32_t bustype;
            int16_t  vendor;
            int16_t  product;
        };
        struct test_dma_heap_alloc {
            uint64_t len;
            uint32_t fd;
            uint32_t fd_flags;
            uint64_t heap_flags;
        };
        _Static_assert(sizeof(struct test_hidraw_devinfo) == 8, "hidraw_devinfo size");
        _Static_assert(sizeof(struct test_dma_heap_alloc) == 24, "dma_heap_allocation_data size");
        _Static_assert((uint32_t)_IOWR('H', 0x0, struct test_dma_heap_alloc) == 0xc0184800U,
                       "DMA_HEAP_IOCTL_ALLOC encoding mismatch");

        TEST_ASSERT(stat("/dev/hidraw0", &st) == 0 && S_ISCHR(st.st_mode) &&
                    major(st.st_rdev) == GP_HIDRAW_MAJOR && minor(st.st_rdev) == GP_HIDRAW_MINOR_BASE);
        int hfd = open("/dev/hidraw0", O_RDWR | O_NONBLOCK | O_CLOEXEC);
        TEST_ASSERT(hfd >= 0);
        TEST_ASSERT(fstat(hfd, &st) == 0 && S_ISCHR(st.st_mode) &&
                    major(st.st_rdev) == GP_HIDRAW_MAJOR && minor(st.st_rdev) == GP_HIDRAW_MINOR_BASE);

        /* Verify hidraw ioctls ('H' nr != 0) still trap and dispatch through vinput */
        int rdesc_sz = 0;
        TEST_ASSERT(ioctl(hfd, GP_HIDIOCGRDESCSIZE, &rdesc_sz) == 0 && rdesc_sz == 42);
        struct test_hidraw_devinfo hinfo;
        memset(&hinfo, 0, sizeof(hinfo));
        TEST_ASSERT(ioctl(hfd, GP_HIDIOCGRAWINFO, &hinfo) == 0);
        TEST_ASSERT(hinfo.bustype == GP_BUS_VIRTUAL &&
                    hinfo.vendor == (int16_t)GP_VIRTUAL_VENDOR &&
                    hinfo.product == (int16_t)GP_VIRTUAL_PRODUCT);
        char hname[64] = {0};
        long hnr = ioctl(hfd, GP_IOC(GP_IOC_READ, 'H', 0x04U, sizeof(hname)), hname);
        TEST_ASSERT(hnr == (long)(strlen("Oronix Virtual HID") + 1) &&
                    strcmp(hname, "Oronix Virtual HID") == 0);
        TEST_ASSERT(ioctl(hfd, GP_HIDIOCREVOKE, (void *)(uintptr_t)0) == 0);

        /* Verify via 32 KiB sigaltstack 0xAA canary that 'H' nr == 0 (including DMA_HEAP_IOCTL_ALLOC)
         * is NOT trapped by SIGSYS when vinput is active, while 'H' nr != 0 and 'E' ioctls DO trap. */
        int non_vinput_fd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(non_vinput_fd >= 0);
        unsigned char *canary_stk = mmap(NULL, 32768, PROT_READ | PROT_WRITE,
                                         MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        TEST_ASSERT(canary_stk != MAP_FAILED);
        stack_t cnss = { .ss_sp = canary_stk, .ss_flags = 0, .ss_size = 32768 };
        TEST_ASSERT(sigaltstack(&cnss, NULL) == 0);

        struct test_dma_heap_alloc dma_req;
        memset(&dma_req, 0, sizeof(dma_req));
        dma_req.len = 4096;

        /* Untrapped batch: DMA_HEAP_IOCTL_ALLOC (unsigned & sign-extended), generic 'H' nr=0,
         * DMA_HEAP_IOCTL_ALLOC on virtual hidraw fd, and TCGETS -> zero SIGSYS frames written. */
        memset(canary_stk, 0xAA, 32768);
        TEST_ASSERT_ERRNO(syscall(SYS_ioctl, non_vinput_fd, 0xc0184800UL, &dma_req), ENOTTY);
        TEST_ASSERT_ERRNO(syscall(SYS_ioctl, non_vinput_fd, (long)(int32_t)0xc0184800U, &dma_req), ENOTTY);
        TEST_ASSERT_ERRNO(syscall(SYS_ioctl, non_vinput_fd, 0x00004800UL, 0), ENOTTY);
        TEST_ASSERT_ERRNO(syscall(SYS_ioctl, non_vinput_fd, 0x80044800UL, &rdesc_sz), ENOTTY);
        TEST_ASSERT_ERRNO(syscall(SYS_ioctl, hfd, 0xc0184800UL, &dma_req), ENOTTY);
        TEST_ASSERT_ERRNO(syscall(SYS_ioctl, non_vinput_fd, 0x00005401UL /* TCGETS */, &dma_req), ENOTTY);
        size_t touched = 0;
        for (size_t i = 0; i < 32768; i++) {
            if (canary_stk[i] != 0xAA) touched++;
        }
        TEST_ASSERT(touched == 0);

        /* Positive controls: 'H' nr != 0 (virtual hidraw & non-vinput fd) and 'E' ioctls MUST trap. */
        memset(canary_stk, 0xAA, 32768);
        rdesc_sz = 0;
        TEST_ASSERT(syscall(SYS_ioctl, hfd, GP_HIDIOCGRDESCSIZE, &rdesc_sz) == 0 && rdesc_sz == 42);
        touched = 0;
        for (size_t i = 0; i < 32768; i++) {
            if (canary_stk[i] != 0xAA) touched++;
        }
        TEST_ASSERT(touched > 0);

        memset(canary_stk, 0xAA, 32768);
        TEST_ASSERT_ERRNO(syscall(SYS_ioctl, non_vinput_fd, GP_HIDIOCGRDESCSIZE, &rdesc_sz), ENOTTY);
        touched = 0;
        for (size_t i = 0; i < 32768; i++) {
            if (canary_stk[i] != 0xAA) touched++;
        }
        TEST_ASSERT(touched > 0);

        memset(canary_stk, 0xAA, 32768);
        TEST_ASSERT_ERRNO(syscall(SYS_ioctl, non_vinput_fd, 0x800448FFUL /* 'H' nr=0xFF */, &rdesc_sz), ENOTTY);
        touched = 0;
        for (size_t i = 0; i < 32768; i++) {
            if (canary_stk[i] != 0xAA) touched++;
        }
        TEST_ASSERT(touched > 0);

        memset(canary_stk, 0xAA, 32768);
        TEST_ASSERT_ERRNO(syscall(SYS_ioctl, non_vinput_fd, GP_EVIOCGVERSION, &ver), ENOTTY);
        touched = 0;
        for (size_t i = 0; i < 32768; i++) {
            if (canary_stk[i] != 0xAA) touched++;
        }
        TEST_ASSERT(touched > 0);

        memset(canary_stk, 0xAA, 32768);
        TEST_ASSERT_ERRNO(syscall(SYS_ioctl, non_vinput_fd, 0x00004500UL /* 'E' nr=0x00 */, 0), ENOTTY);
        touched = 0;
        for (size_t i = 0; i < 32768; i++) {
            if (canary_stk[i] != 0xAA) touched++;
        }
        TEST_ASSERT(touched > 0);

        stack_t cdss = { .ss_sp = NULL, .ss_flags = SS_DISABLE, .ss_size = 0 };
        TEST_ASSERT(sigaltstack(&cdss, NULL) == 0);
        TEST_ASSERT(munmap(canary_stk, 32768) == 0);
        close(non_vinput_fd);
        close(hfd);
    }

    close(fd0);
    printf("VINPUT_ALL_OK\n");
    return 0;
}
