#define _GNU_SOURCE
#include "harness.h"

#include <dirent.h>
#include <linux/filter.h>
#include <linux/netlink.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stddef.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <sys/wait.h>
#include "jx_vusb_proto.h"

/* ---------------- Host Mock Server (--mock-server <vusb_dir>) ---------------- */

static void touch_file(const char *path, const char *content) {
    int fd = open(path, O_CREAT | O_WRONLY | O_TRUNC | O_CLOEXEC, 0660);
    if (fd >= 0) {
        if (content) {
            ssize_t wr = write(fd, content, strlen(content));
            (void)wr;
        }
        close(fd);
    }
}

static int make_ctl_listener(const char *dir) {
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;

    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;

    char full[4096];
    int n = snprintf(full, sizeof(full), "%s/ctl", dir);
    if (n <= 0 || (size_t)n >= sizeof(full)) {
        close(fd);
        return -1;
    }
    unlink(full);

    int dfd = -1;
    socklen_t slen = 0;
    if ((size_t)n < sizeof(un.sun_path)) {
        memcpy(un.sun_path, full, (size_t)n + 1);
        slen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + (size_t)n + 1);
    } else {
        dfd = open(dir, O_PATH | O_DIRECTORY | O_CLOEXEC);
        if (dfd < 0) {
            close(fd);
            return -1;
        }
        int pn = snprintf(un.sun_path, sizeof(un.sun_path), "/proc/self/fd/%d/ctl", dfd);
        if (pn <= 0 || (size_t)pn >= sizeof(un.sun_path)) {
            close(dfd);
            close(fd);
            return -1;
        }
        slen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + (size_t)pn + 1);
    }

    int br = bind(fd, (struct sockaddr *)&un, slen);
    if (dfd >= 0) close(dfd);
    if (br != 0 || listen(fd, 64) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void send_resp_fds(int cfd, const void *buf, size_t len, const int *fds, int nfds) {
    struct iovec iov = { .iov_base = (void *)buf, .iov_len = len };
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;

    uint8_t cbuf[CMSG_SPACE(64 * sizeof(int))] __attribute__((aligned(8)));
    if (nfds > 0) {
        memset(cbuf, 0, sizeof(cbuf));
        msg.msg_control = cbuf;
        msg.msg_controllen = CMSG_SPACE((size_t)nfds * sizeof(int));
        struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
        cm->cmsg_level = SOL_SOCKET;
        cm->cmsg_type = SCM_RIGHTS;
        cm->cmsg_len = CMSG_LEN((size_t)nfds * sizeof(int));
        memcpy(CMSG_DATA(cm), fds, (size_t)nfds * sizeof(int));
    }
    ssize_t w = sendmsg(cfd, &msg, MSG_NOSIGNAL);
    (void)w;
}

static int run_mock_server(const char *dir) {
    signal(SIGPIPE, SIG_IGN);

    char pbuf[4096];
    snprintf(pbuf, sizeof(pbuf), "%s/dev", dir);
    mkdir(pbuf, 0755);
    snprintf(pbuf, sizeof(pbuf), "%s/dev/001", dir);
    mkdir(pbuf, 0755);
    snprintf(pbuf, sizeof(pbuf), "%s/dev/003", dir);
    mkdir(pbuf, 0755);

    const char *empty_nodes[] = {
        "001/002", "003/005",
        "001/010", "001/011", "001/012", "001/013", "001/014", "001/015",
        "001/016", "001/017", "001/018", "001/019", "001/020", "001/021",
        "001/022", "001/023", "001/024",
        "001/030", "001/031", "001/032",
    };
    for (size_t i = 0; i < sizeof(empty_nodes) / sizeof(empty_nodes[0]); i++) {
        snprintf(pbuf, sizeof(pbuf), "%s/dev/%s", dir, empty_nodes[i]);
        touch_file(pbuf, NULL);
    }
    snprintf(pbuf, sizeof(pbuf), "%s/dev/001/025", dir);
    touch_file(pbuf, "NONEMPTY\n");
    snprintf(pbuf, sizeof(pbuf), "%s/dev/001/026", dir);
    mkdir(pbuf, 0755);
    snprintf(pbuf, sizeof(pbuf), "%s/dev/001/regular.txt", dir);
    touch_file(pbuf, "PLAIN\n");

    int l_ctl = make_ctl_listener(dir);
    if (l_ctl < 0) return 3;

    snprintf(pbuf, sizeof(pbuf), "%s/ready", dir);
    touch_file(pbuf, "1");

    int peers[64];
    int npeers = 0;
    int uevent_subs[16];
    int nuevent_subs = 0;

    static const char k_add_uevent[] =
        "add@/devices/virtual/usb/1-2\0"
        "ACTION=add\0"
        "DEVPATH=/devices/virtual/usb/1-2\0"
        "SUBSYSTEM=usb\0"
        "DEVTYPE=usb_device\0"
        "MAJOR=189\0"
        "MINOR=1\0"
        "DEVNAME=bus/usb/001/002\0"
        "BUSNUM=001\0"
        "DEVNUM=002\0"
        "PRODUCT=18d1/4ee0/100\0"
        "TYPE=0/0/0\0"
        "SEQNUM=101";
    static const char k_remove_uevent[] =
        "remove@/devices/virtual/usb/1-2\0"
        "ACTION=remove\0"
        "DEVPATH=/devices/virtual/usb/1-2\0"
        "SUBSYSTEM=usb\0"
        "DEVTYPE=usb_device\0"
        "MAJOR=189\0"
        "MINOR=1\0"
        "DEVNAME=bus/usb/001/002\0"
        "BUSNUM=001\0"
        "DEVNUM=002\0"
        "PRODUCT=18d1/4ee0/100\0"
        "TYPE=0/0/0\0"
        "SEQNUM=102";

    for (;;) {
        struct pollfd pfds[1 + 64];
        pfds[0].fd = l_ctl;
        pfds[0].events = POLLIN;
        pfds[0].revents = 0;
        int polled_npeers = npeers;
        for (int i = 0; i < polled_npeers; i++) {
            pfds[1 + i].fd = peers[i];
            pfds[1 + i].events = POLLIN;
            pfds[1 + i].revents = 0;
        }
        int pr = poll(pfds, (nfds_t)(1 + polled_npeers), 100);
        if (pr <= 0) continue;

        if (pfds[0].revents & POLLIN) {
            for (;;) {
                int c = accept4(l_ctl, NULL, NULL, SOCK_CLOEXEC);
                if (c < 0) break;
                struct vusb_ctl_req req;
                memset(&req, 0, sizeof(req));
                ssize_t nr = recv(c, &req, sizeof(req), 0);
                if (nr != (ssize_t)sizeof(req) ||
                    req.magic != VUSB_CTL_MAGIC ||
                    req.version != VUSB_PROTO_VER) {
                    close(c);
                    continue;
                }

                struct vusb_ctl_resp resp;
                memset(&resp, 0, sizeof(resp));
                resp.magic = VUSB_CTL_MAGIC;
                resp.version = VUSB_PROTO_VER;

                if (req.op == VUSB_OP_SUBSCRIBE_UEVENT) {
                    char rej_path[4096];
                    snprintf(rej_path, sizeof(rej_path), "%s/reject_uevent", dir);
                    struct stat rst;
                    if (stat(rej_path, &rst) == 0 || nuevent_subs >= 16) {
                        resp.err = -EMFILE;
                        send_resp_fds(c, &resp, sizeof(resp), NULL, 0);
                        close(c);
                    } else {
                        resp.err = 0;
                        send_resp_fds(c, &resp, sizeof(resp), NULL, 0);
                        uevent_subs[nuevent_subs++] = c;
                    }
                    continue;
                }

                if (req.op != VUSB_OP_OPEN) {
                    resp.err = -EOPNOTSUPP;
                    send_resp_fds(c, &resp, sizeof(resp), NULL, 0);
                    close(c);
                    continue;
                }

                if (req.bus == 1 && req.dev == 30) {
                    int dst = 0;
                    for (int i = 0; i < nuevent_subs; i++) {
                        ssize_t sw = send(uevent_subs[i], k_add_uevent, sizeof(k_add_uevent),
                                          MSG_DONTWAIT | MSG_NOSIGNAL);
                        if (sw < 0 && errno != EAGAIN && errno != EWOULDBLOCK) {
                            close(uevent_subs[i]);
                        } else {
                            uevent_subs[dst++] = uevent_subs[i];
                        }
                    }
                    nuevent_subs = dst;
                    resp.err = -ENOENT;
                    send_resp_fds(c, &resp, sizeof(resp), NULL, 0);
                    close(c);
                    continue;
                } else if (req.bus == 1 && req.dev == 31) {
                    int dst = 0;
                    for (int i = 0; i < nuevent_subs; i++) {
                        ssize_t sw = send(uevent_subs[i], k_remove_uevent, sizeof(k_remove_uevent),
                                          MSG_DONTWAIT | MSG_NOSIGNAL);
                        if (sw < 0 && errno != EAGAIN && errno != EWOULDBLOCK) {
                            close(uevent_subs[i]);
                        } else {
                            uevent_subs[dst++] = uevent_subs[i];
                        }
                    }
                    nuevent_subs = dst;
                    resp.err = -ENOENT;
                    send_resp_fds(c, &resp, sizeof(resp), NULL, 0);
                    close(c);
                    continue;
                } else if (req.bus == 1 && req.dev == 32) {
                    for (int i = 0; i < nuevent_subs; i++) {
                        close(uevent_subs[i]);
                    }
                    nuevent_subs = 0;
                    resp.err = -ENOENT;
                    send_resp_fds(c, &resp, sizeof(resp), NULL, 0);
                    close(c);
                    continue;
                }

                if (req.bus == 1 && req.dev == 2) {
                    int sv[2];
                    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0) {
                        char greet[64];
                        int gl = snprintf(greet, sizeof(greet), "USB_PING:%x\n", req.flags);
                        ssize_t w = send(sv[0], greet, (size_t)gl, MSG_NOSIGNAL);
                        (void)w;
                        resp.flags = VUSB_RESP_F_HAS_FD;
                        resp.err = 0;
                        send_resp_fds(c, &resp, sizeof(resp), &sv[1], 1);
                        close(sv[1]);
                        if (npeers < 64) {
                            peers[npeers++] = sv[0];
                        } else {
                            close(sv[0]);
                        }
                    }
                } else if (req.bus == 3 && req.dev == 5) {
                    int sv[2];
                    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0) {
                        ssize_t w = send(sv[0], "USB_HIGH\n", 9, MSG_NOSIGNAL);
                        (void)w;
                        resp.flags = VUSB_RESP_F_HAS_FD;
                        resp.err = 0;
                        send_resp_fds(c, &resp, sizeof(resp), &sv[1], 1);
                        close(sv[1]);
                        if (npeers < 64) peers[npeers++] = sv[0];
                        else close(sv[0]);
                    }
                } else if (req.bus == 1 && req.dev == 10) {
                    resp.err = -EACCES;
                    send_resp_fds(c, &resp, sizeof(resp), NULL, 0);
                } else if (req.bus == 1 && req.dev == 11) {
                    resp.err = -ENODEV;
                    send_resp_fds(c, &resp, sizeof(resp), NULL, 0);
                } else if (req.bus == 1 && req.dev == 12) {
                    resp.err = -EIO;
                    send_resp_fds(c, &resp, sizeof(resp), NULL, 0);
                } else if (req.bus == 1 && req.dev == 13) {
                    int p[2];
                    if (pipe2(p, O_CLOEXEC) == 0) {
                        resp.err = -EACCES;
                        send_resp_fds(c, &resp, sizeof(resp), &p[0], 1);
                        close(p[0]);
                        close(p[1]);
                    }
                } else if (req.bus == 1 && req.dev == 14) {
                    resp.err = 42; /* positive invalid errno */
                    send_resp_fds(c, &resp, sizeof(resp), NULL, 0);
                } else if (req.bus == 1 && req.dev == 15) {
                    int p[2];
                    if (pipe2(p, O_CLOEXEC) == 0) {
                        resp.magic = 0xDEADBEEFU;
                        resp.flags = VUSB_RESP_F_HAS_FD;
                        send_resp_fds(c, &resp, sizeof(resp), &p[0], 1);
                        close(p[0]);
                        close(p[1]);
                    }
                } else if (req.bus == 1 && req.dev == 16) {
                    int p[2];
                    if (pipe2(p, O_CLOEXEC) == 0) {
                        resp.version = 99U;
                        resp.flags = VUSB_RESP_F_HAS_FD;
                        send_resp_fds(c, &resp, sizeof(resp), &p[0], 1);
                        close(p[0]);
                        close(p[1]);
                    }
                } else if (req.bus == 1 && req.dev == 17) {
                    resp.flags = VUSB_RESP_F_HAS_FD; /* missing SCM_RIGHTS FD */
                    send_resp_fds(c, &resp, sizeof(resp), NULL, 0);
                } else if (req.bus == 1 && req.dev == 18) {
                    int p[2];
                    if (pipe2(p, O_CLOEXEC) == 0) {
                        resp.flags = 0; /* missing HAS_FD flag */
                        send_resp_fds(c, &resp, sizeof(resp), &p[0], 1);
                        close(p[0]);
                        close(p[1]);
                    }
                } else if (req.bus == 1 && req.dev == 19) {
                    int p[2];
                    if (pipe2(p, O_CLOEXEC) == 0) {
                        resp.flags = VUSB_RESP_F_HAS_FD;
                        send_resp_fds(c, &resp, sizeof(resp), p, 2); /* 2 FDs */
                        close(p[0]);
                        close(p[1]);
                    }
                } else if (req.bus == 1 && req.dev == 20) {
                    int p[2];
                    if (pipe2(p, O_CLOEXEC) == 0) {
                        uint8_t big[32];
                        memset(big, 0, sizeof(big));
                        resp.flags = VUSB_RESP_F_HAS_FD;
                        memcpy(big, &resp, sizeof(resp));
                        send_resp_fds(c, big, sizeof(big), &p[0], 1); /* MSG_TRUNC */
                        close(p[0]);
                        close(p[1]);
                    }
                } else if (req.bus == 1 && req.dev == 21) {
                    int p[2];
                    if (pipe2(p, O_CLOEXEC) == 0) {
                        uint32_t tiny = VUSB_CTL_MAGIC;
                        send_resp_fds(c, &tiny, sizeof(tiny), &p[0], 1); /* short response */
                        close(p[0]);
                        close(p[1]);
                    }
                } else if (req.bus == 1 && req.dev == 22) {
                    /* Immediate EOF without reply */
                } else if (req.bus == 1 && req.dev == 23) {
                    resp.err = -99999; /* out-of-range negative errno */
                    send_resp_fds(c, &resp, sizeof(resp), NULL, 0);
                } else if (req.bus == 1 && req.dev == 24) {
                    /* 40-FD SCM_RIGHTS flood triggering MSG_CTRUNC */
                    int p[2];
                    if (pipe2(p, O_CLOEXEC) == 0) {
                        int fds40[40];
                        for (int k = 0; k < 40; k++) fds40[k] = p[0];
                        resp.flags = VUSB_RESP_F_HAS_FD;
                        send_resp_fds(c, &resp, sizeof(resp), fds40, 40);
                        close(p[0]);
                        close(p[1]);
                    }
                } else {
                    resp.err = -ENODEV;
                    send_resp_fds(c, &resp, sizeof(resp), NULL, 0);
                }
                close(c);
            }
        }

        int dirty = 0;
        for (int i = 0; i < polled_npeers; i++) {
            if (pfds[1 + i].revents & (POLLIN | POLLHUP | POLLERR)) {
                char buf[128];
                ssize_t nr = recv(peers[i], buf, sizeof(buf), MSG_DONTWAIT);
                if (nr < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) {
                    continue;
                }
                if (nr <= 0) {
                    close(peers[i]);
                    peers[i] = -1;
                    dirty = 1;
                } else {
                    char out[160];
                    memcpy(out, "ECHO:", 5);
                    memcpy(out + 5, buf, (size_t)nr);
                    ssize_t w = send(peers[i], out, (size_t)nr + 5, MSG_NOSIGNAL);
                    (void)w;
                }
            }
        }
        if (dirty) {
            int dst = 0;
            for (int i = 0; i < npeers; i++) {
                if (peers[i] >= 0) peers[dst++] = peers[i];
            }
            npeers = dst;
        }
    }
    return 0;
}

/* ---------------- Guest Tests ---------------- */

static int count_open_fds(void) {
    DIR *d = opendir("/proc/self/fd");
    TEST_ASSERT(d != NULL);
    int n = 0;
    struct dirent *ent;
    while ((ent = readdir(d)) != NULL) {
        if (ent->d_name[0] >= '0' && ent->d_name[0] <= '9') n++;
    }
    closedir(d);
    return n;
}

static void read_exact(int fd, char *buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = read(fd, buf + off, len - off);
        TEST_ASSERT(n > 0);
        off += (size_t)n;
    }
}

static int run_uevent_test(void) {
    int ufd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC | SOCK_NONBLOCK, 15 /* NETLINK_KOBJECT_UEVENT */);
    TEST_ASSERT(ufd >= 0);
    int fdfl = fcntl(ufd, F_GETFD);
    TEST_ASSERT(fdfl >= 0 && (fdfl & FD_CLOEXEC) != 0);
    int fl = fcntl(ufd, F_GETFL);
    TEST_ASSERT(fl >= 0 && (fl & O_NONBLOCK) != 0);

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

    struct pollfd pfd = { .fd = ufd, .events = POLLIN, .revents = 0 };
    TEST_ASSERT(poll(&pfd, 1, 30) == 0 && pfd.revents == 0);

    int dufd = dup(ufd);
    TEST_ASSERT(dufd >= 0);
    gnl_len = sizeof(gnl);
    memset(&gnl, 0, sizeof(gnl));
    TEST_ASSERT(getsockname(dufd, (struct sockaddr *)&gnl, &gnl_len) == 0);
    TEST_ASSERT(gnl.nl_family == AF_NETLINK && gnl.nl_pid == (uint32_t)getpid() && gnl.nl_groups == 2);
    close(dufd);

    pid_t p = fork();
    if (p == 0) {
        struct sockaddr_nl cnl;
        socklen_t clen = sizeof(cnl);
        memset(&cnl, 0, sizeof(cnl));
        TEST_ASSERT(getsockname(ufd, (struct sockaddr *)&cnl, &clen) == 0);
        TEST_ASSERT(cnl.nl_family == AF_NETLINK && cnl.nl_pid == (uint32_t)getpid() && cnl.nl_groups == 2);
        _exit(0);
    }
    int wst = 0;
    TEST_ASSERT(p > 0 && waitpid(p, &wst, 0) == p && WIFEXITED(wst) && WEXITSTATUS(wst) == 0);

    close(ufd);
    printf("VUSB_UEVENT_OK\n");
    return 0;
}

static void assert_recv_uevent(int ufd, const char *expected_buf, size_t expected_len) {
    struct pollfd pfd = { .fd = ufd, .events = POLLIN, .revents = 0 };
    TEST_ASSERT(poll(&pfd, 1, 1000) == 1 && (pfd.revents & POLLIN) != 0);

    char payload[VUSB_MAX_UEVENT_LEN];
    memset(payload, 0x55, sizeof(payload));
    struct iovec iov = { .iov_base = payload, .iov_len = sizeof(payload) };
    struct sockaddr_nl from;
    memset(&from, 0xAA, sizeof(from));
    union {
        char buf[CMSG_SPACE(sizeof(struct ucred))];
        struct cmsghdr align;
    } cbuf;
    memset(&cbuf, 0xBB, sizeof(cbuf));

    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_name = &from;
    msg.msg_namelen = sizeof(from);
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf.buf;
    msg.msg_controllen = sizeof(cbuf.buf);

    ssize_t n = recvmsg(ufd, &msg, 0);
    TEST_ASSERT(n == (ssize_t)expected_len);
    TEST_ASSERT(memcmp(payload, expected_buf, expected_len) == 0);
    TEST_ASSERT(msg.msg_namelen == sizeof(struct sockaddr_nl));
    TEST_ASSERT(from.nl_family == AF_NETLINK && from.nl_pid == 0 && from.nl_groups == 1);

    int saw_cred = 0;
    for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm != NULL; cm = CMSG_NXTHDR(&msg, cm)) {
        if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_CREDENTIALS) {
            struct ucred cr;
            memcpy(&cr, CMSG_DATA(cm), sizeof(cr));
            TEST_ASSERT(cr.pid == 0 && cr.uid == 0 && cr.gid == 0);
            saw_cred = 1;
        }
    }
    TEST_ASSERT(saw_cred == 1);
}

static int run_uevent_live_test(void) {
    static const char k_expected_add[] =
        "add@/devices/virtual/usb/1-2\0"
        "ACTION=add\0"
        "DEVPATH=/devices/virtual/usb/1-2\0"
        "SUBSYSTEM=usb\0"
        "DEVTYPE=usb_device\0"
        "MAJOR=189\0"
        "MINOR=1\0"
        "DEVNAME=bus/usb/001/002\0"
        "BUSNUM=001\0"
        "DEVNUM=002\0"
        "PRODUCT=18d1/4ee0/100\0"
        "TYPE=0/0/0\0"
        "SEQNUM=101";
    static const char k_expected_remove[] =
        "remove@/devices/virtual/usb/1-2\0"
        "ACTION=remove\0"
        "DEVPATH=/devices/virtual/usb/1-2\0"
        "SUBSYSTEM=usb\0"
        "DEVTYPE=usb_device\0"
        "MAJOR=189\0"
        "MINOR=1\0"
        "DEVNAME=bus/usb/001/002\0"
        "BUSNUM=001\0"
        "DEVNUM=002\0"
        "PRODUCT=18d1/4ee0/100\0"
        "TYPE=0/0/0\0"
        "SEQNUM=102";

    int fds_before = count_open_fds();

    int ufd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC | SOCK_NONBLOCK, 15 /* NETLINK_KOBJECT_UEVENT */);
    TEST_ASSERT(ufd >= 0);
    int fdfl = fcntl(ufd, F_GETFD);
    TEST_ASSERT(fdfl >= 0 && (fdfl & FD_CLOEXEC) != 0);
    int fl = fcntl(ufd, F_GETFL);
    TEST_ASSERT(fl >= 0 && (fl & O_NONBLOCK) != 0);

    /* systemd/libudev sets SO_PASSCRED and attaches a BPF filter checking 0xfeedcafe at offset 8
     * (passing non-libudev kernel uevent packets through). Verify both succeed on SOCK_SEQPACKET. */
    int one = 1;
    TEST_ASSERT(setsockopt(ufd, SOL_SOCKET, SO_PASSCRED, &one, sizeof(one)) == 0);
    struct sock_filter udev_flt[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, 8),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0xfeedcafeU, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, 0xFFFFFFFFU),
        BPF_STMT(BPF_RET | BPF_K, 0),
    };
    struct sock_fprog udev_prog = {
        .len = (unsigned short)(sizeof(udev_flt) / sizeof(udev_flt[0])),
        .filter = udev_flt,
    };
    TEST_ASSERT(setsockopt(ufd, SOL_SOCKET, SO_ATTACH_FILTER, &udev_prog, sizeof(udev_prog)) == 0);

    struct sockaddr_nl snl;
    memset(&snl, 0, sizeof(snl));
    snl.nl_family = AF_NETLINK;
    snl.nl_pid = 0;
    snl.nl_groups = 1;
    TEST_ASSERT(bind(ufd, (struct sockaddr *)&snl, sizeof(snl)) == 0);

    /* Quiet before server broadcasts any event */
    struct pollfd pfd = { .fd = ufd, .events = POLLIN, .revents = 0 };
    TEST_ASSERT(poll(&pfd, 1, 20) == 0 && pfd.revents == 0);

    /* Trigger live add uevent and verify payload, msg_name, and SCM_CREDENTIALS */
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/030", O_RDONLY | O_CLOEXEC), ENOENT);
    assert_recv_uevent(ufd, k_expected_add, sizeof(k_expected_add));

    /* Trigger live remove uevent and read through dup'd fd to prove stateless FD identity */
    int dufd = dup(ufd);
    TEST_ASSERT(dufd >= 0);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/031", O_RDONLY | O_CLOEXEC), ENOENT);
    assert_recv_uevent(dufd, k_expected_remove, sizeof(k_expected_remove));
    close(dufd);

    /* Trigger server-side subscriber close (kill-switch): recvmsg converts EOF to idle EAGAIN,
     * and subsequent poll() sleeps cleanly without POLLHUP busy-spin. */
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/032", O_RDONLY | O_CLOEXEC), ENOENT);
    char tmp[64];
    struct iovec tiov = { .iov_base = tmp, .iov_len = sizeof(tmp) };
    struct msghdr tmsg;
    memset(&tmsg, 0, sizeof(tmsg));
    tmsg.msg_iov = &tiov;
    tmsg.msg_iovlen = 1;
    errno = 0;
    TEST_ASSERT(recvmsg(ufd, &tmsg, MSG_DONTWAIT) == -1 && (errno == EAGAIN || errno == EWOULDBLOCK));
    pfd.revents = 0;
    TEST_ASSERT(poll(&pfd, 1, 30) == 0 && pfd.revents == 0);

    close(ufd);
    TEST_ASSERT(count_open_fds() == fds_before);
    printf("VUSB_UEVENT_LIVE_OK\n");
    return 0;
}

static int run_uevent_fallback_test(void) {
    int fds_before = count_open_fds();
    int ufd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC | SOCK_NONBLOCK, 15 /* NETLINK_KOBJECT_UEVENT */);
    TEST_ASSERT(ufd >= 0);
    TEST_ASSERT((fcntl(ufd, F_GETFD) & FD_CLOEXEC) != 0);
    TEST_ASSERT((fcntl(ufd, F_GETFL) & O_NONBLOCK) != 0);

    int one = 1;
    TEST_ASSERT(setsockopt(ufd, SOL_SOCKET, SO_PASSCRED, &one, sizeof(one)) == 0);
    struct sockaddr_nl snl;
    memset(&snl, 0, sizeof(snl));
    snl.nl_family = AF_NETLINK;
    snl.nl_groups = 2;
    TEST_ASSERT(bind(ufd, (struct sockaddr *)&snl, sizeof(snl)) == 0);

    struct pollfd pfd = { .fd = ufd, .events = POLLIN, .revents = 0 };
    TEST_ASSERT(poll(&pfd, 1, 30) == 0 && pfd.revents == 0);

    char tmp[64];
    struct iovec tiov = { .iov_base = tmp, .iov_len = sizeof(tmp) };
    struct msghdr tmsg;
    memset(&tmsg, 0, sizeof(tmsg));
    tmsg.msg_iov = &tiov;
    tmsg.msg_iovlen = 1;
    errno = 0;
    TEST_ASSERT(recvmsg(ufd, &tmsg, MSG_DONTWAIT) == -1 && (errno == EAGAIN || errno == EWOULDBLOCK));

    close(ufd);
    TEST_ASSERT(count_open_fds() == fds_before);
    printf("VUSB_UEVENT_FALLBACK_OK\n");
    return 0;
}

static int run_post_exec_test(int keep_fd, int closed_fd) {
    struct stat st;
    TEST_ASSERT_ERRNO(fstat(closed_fd, &st), EBADF);
    TEST_ASSERT(write(keep_fd, "POST", 4) == 4);
    char buf[16] = {0};
    read_exact(keep_fd, buf, 9);
    TEST_ASSERT(memcmp(buf, "ECHO:POST", 9) == 0);
    return 0;
}

static int run_long_path_test(void) {
    int fd = open("/dev/bus/usb/001/002", O_RDWR | O_CLOEXEC);
    TEST_ASSERT(fd >= 0);
    char gbuf[64] = {0};
    ssize_t gn = read(fd, gbuf, sizeof(gbuf) - 1);
    TEST_ASSERT(gn > 0 && strncmp(gbuf, "USB_PING:", 9) == 0);
    TEST_ASSERT(write(fd, "LONG", 4) == 4);
    char ebuf[16] = {0};
    read_exact(fd, ebuf, 9);
    TEST_ASSERT(memcmp(ebuf, "ECHO:LONG", 9) == 0);
    close(fd);
    printf("VUSB_LONG_OK\n");
    return 0;
}

static int run_inert_no_ctl_test(void) {
    /* Bound to /dev/bus/usb without /dev suffix and without <parent>/ctl -> vusb must be disabled */
    struct stat st;
    TEST_ASSERT(stat("/dev/bus/usb/001/002", &st) == 0);
    TEST_ASSERT(S_ISREG(st.st_mode) && st.st_size == 0);
    int fd = open("/dev/bus/usb/001/002", O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(fd >= 0);
    TEST_ASSERT(fstat(fd, &st) == 0 && S_ISREG(st.st_mode));
    char b;
    TEST_ASSERT(read(fd, &b, 1) == 0);
    close(fd);
    TEST_ASSERT_ERRNO(socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, 15), EACCES);
    printf("VUSB_INERT_OK\n");
    return 0;
}

static int run_inert_no_bind_test(void) {
    TEST_ASSERT_ERRNO(socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, 15), EACCES);
    printf("VUSB_INERT_NOBIND_OK\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 3 && strcmp(argv[1], "--mock-server") == 0) {
        return run_mock_server(argv[2]);
    }
    if (argc >= 2 && strcmp(argv[1], "--uevent-only") == 0) {
        return run_uevent_test();
    }
    if (argc >= 2 && strcmp(argv[1], "--uevent-live") == 0) {
        return run_uevent_live_test();
    }
    if (argc >= 2 && strcmp(argv[1], "--uevent-fallback") == 0) {
        return run_uevent_fallback_test();
    }
    if (argc >= 4 && strcmp(argv[1], "--post-exec") == 0) {
        return run_post_exec_test(atoi(argv[2]), atoi(argv[3]));
    }
    if (argc >= 2 && strcmp(argv[1], "--long-path") == 0) {
        return run_long_path_test();
    }
    if (argc >= 2 && strcmp(argv[1], "--inert-no-ctl") == 0) {
        return run_inert_no_ctl_test();
    }
    if (argc >= 2 && strcmp(argv[1], "--inert-no-bind") == 0) {
        return run_inert_no_bind_test();
    }

    /* 1. stat / lstat / statx / O_PATH + fstat return S_IFCHR, major 189, minor vusb_dev_minor(bus, dev) */
    struct stat st;
    TEST_ASSERT(stat("/dev/bus/usb/001/002", &st) == 0);
    TEST_ASSERT(S_ISCHR(st.st_mode) && (st.st_mode & 0777) == 0660 &&
                major(st.st_rdev) == VUSB_USB_MAJOR && minor(st.st_rdev) == 1 &&
                st.st_size == 0 && st.st_blocks == 0);
    TEST_ASSERT(lstat("/dev/bus/usb/001/002", &st) == 0);
    TEST_ASSERT(S_ISCHR(st.st_mode) && major(st.st_rdev) == VUSB_USB_MAJOR && minor(st.st_rdev) == 1);

    struct statx stx;
    memset(&stx, 0, sizeof(stx));
    TEST_ASSERT(statx(AT_FDCWD, "/dev/bus/usb/001/002", 0, STATX_BASIC_STATS, &stx) == 0);
    TEST_ASSERT(S_ISCHR(stx.stx_mode) && (stx.stx_mode & 0777) == 0660 &&
                stx.stx_rdev_major == VUSB_USB_MAJOR && stx.stx_rdev_minor == 1 &&
                stx.stx_size == 0 && stx.stx_blocks == 0);

    /* High minor (>255): bus=3, dev=5 -> minor = 2*128 + 4 = 260 */
    TEST_ASSERT(stat("/dev/bus/usb/003/005", &st) == 0);
    TEST_ASSERT(S_ISCHR(st.st_mode) && major(st.st_rdev) == VUSB_USB_MAJOR && minor(st.st_rdev) == 260);
    memset(&stx, 0, sizeof(stx));
    TEST_ASSERT(statx(AT_FDCWD, "/dev/bus/usb/003/005", 0, STATX_BASIC_STATS, &stx) == 0);
    TEST_ASSERT(S_ISCHR(stx.stx_mode) && stx.stx_rdev_major == VUSB_USB_MAJOR && stx.stx_rdev_minor == 260);

    /* O_PATH + fstat / fstatat(AT_EMPTY_PATH) / statx(AT_EMPTY_PATH) */
    int opfd = open("/dev/bus/usb/001/002", O_PATH | O_CLOEXEC);
    TEST_ASSERT(opfd >= 0);
    TEST_ASSERT(fstat(opfd, &st) == 0 && S_ISCHR(st.st_mode) &&
                major(st.st_rdev) == VUSB_USB_MAJOR && minor(st.st_rdev) == 1);
    TEST_ASSERT(fstatat(opfd, "", &st, AT_EMPTY_PATH) == 0 && S_ISCHR(st.st_mode) &&
                major(st.st_rdev) == VUSB_USB_MAJOR && minor(st.st_rdev) == 1);
    memset(&stx, 0, sizeof(stx));
    TEST_ASSERT(statx(opfd, "", AT_EMPTY_PATH, STATX_BASIC_STATS, &stx) == 0 &&
                S_ISCHR(stx.stx_mode) && stx.stx_rdev_major == VUSB_USB_MAJOR && stx.stx_rdev_minor == 1);
    close(opfd);

    /* Symlink to /dev/bus/usb/001/002: lstat stays S_ISLNK, stat is S_IFCHR, open works */
    (void)unlink("/tmp/usb_symlink");
    TEST_ASSERT(symlink("/dev/bus/usb/001/002", "/tmp/usb_symlink") == 0);
    TEST_ASSERT(lstat("/tmp/usb_symlink", &st) == 0 && S_ISLNK(st.st_mode));
    TEST_ASSERT(stat("/tmp/usb_symlink", &st) == 0 && S_ISCHR(st.st_mode) &&
                major(st.st_rdev) == VUSB_USB_MAJOR && minor(st.st_rdev) == 1);
    int slfd = open("/tmp/usb_symlink", O_RDWR | O_CLOEXEC);
    TEST_ASSERT(slfd >= 0);
    close(slfd);
    (void)unlink("/tmp/usb_symlink");

    /* Non-matching file, non-0-byte file, and directory remain untouched */
    TEST_ASSERT(stat("/dev/bus/usb/001/regular.txt", &st) == 0 && S_ISREG(st.st_mode) && st.st_size == 6);
    int rfd = open("/dev/bus/usb/001/regular.txt", O_RDONLY | O_CLOEXEC);
    TEST_ASSERT(rfd >= 0);
    char rbuf[16] = {0};
    TEST_ASSERT(read(rfd, rbuf, sizeof(rbuf) - 1) == 6 && strcmp(rbuf, "PLAIN\n") == 0);
    close(rfd);

    TEST_ASSERT(stat("/dev/bus/usb/001/025", &st) == 0 && S_ISREG(st.st_mode) && st.st_size == 9);
    {
        int nfd = open("/dev/bus/usb/001/025", O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(nfd >= 0);
        char nbuf[16] = {0};
        TEST_ASSERT(read(nfd, nbuf, sizeof(nbuf) - 1) == 9 && strcmp(nbuf, "NONEMPTY\n") == 0);
        close(nfd);
    }
    TEST_ASSERT(stat("/dev/bus/usb/001/026", &st) == 0 && S_ISDIR(st.st_mode));
    int dfd = open("/dev/bus/usb/001/026", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    TEST_ASSERT(dfd >= 0);
    close(dfd);

    /* 2. open() via SCM_RIGHTS: read/write, FD_CLOEXEC (set & clear), O_NONBLOCK */
    int fd_ce = open("/dev/bus/usb/001/002", O_RDWR | O_CLOEXEC);
    TEST_ASSERT(fd_ce >= 0);
    int fdfl = fcntl(fd_ce, F_GETFD);
    TEST_ASSERT(fdfl >= 0 && (fdfl & FD_CLOEXEC) != 0);
    int fl = fcntl(fd_ce, F_GETFL);
    TEST_ASSERT(fl >= 0 && (fl & O_NONBLOCK) == 0);

    char gbuf[64] = {0};
    ssize_t gn = read(fd_ce, gbuf, sizeof(gbuf) - 1);
    TEST_ASSERT(gn > 0 && strncmp(gbuf, "USB_PING:", 9) == 0);
    unsigned int seen_flags = 0;
    TEST_ASSERT(sscanf(gbuf + 9, "%x", &seen_flags) == 1);
    TEST_ASSERT((seen_flags & (unsigned int)O_ACCMODE) == (unsigned int)O_RDWR);
    TEST_ASSERT((seen_flags & (unsigned int)O_CLOEXEC) != 0);

    TEST_ASSERT(write(fd_ce, "FLASH_OK", 8) == 8);
    char ebuf[32] = {0};
    read_exact(fd_ce, ebuf, 13);
    TEST_ASSERT(memcmp(ebuf, "ECHO:FLASH_OK", 13) == 0);

    /* Non-O_CLOEXEC open clears FD_CLOEXEC and survives execv while O_CLOEXEC FD closes */
    int fd_noce = open("/dev/bus/usb/001/002", O_RDWR);
    TEST_ASSERT(fd_noce >= 0);
    fdfl = fcntl(fd_noce, F_GETFD);
    TEST_ASSERT(fdfl >= 0 && (fdfl & FD_CLOEXEC) == 0);
    memset(gbuf, 0, sizeof(gbuf));
    TEST_ASSERT(read(fd_noce, gbuf, sizeof(gbuf) - 1) > 0 && strncmp(gbuf, "USB_PING:", 9) == 0);

    pid_t fp = fork();
    if (fp == 0) {
        char s1[16], s2[16];
        snprintf(s1, sizeof(s1), "%d", fd_noce);
        snprintf(s2, sizeof(s2), "%d", fd_ce);
        char *ea[] = { "/bin/t_vusb", "--post-exec", s1, s2, NULL };
        execv("/bin/t_vusb", ea);
        _exit(127);
    }
    int wst = 0;
    TEST_ASSERT(fp > 0 && waitpid(fp, &wst, 0) == fp && WIFEXITED(wst) && WEXITSTATUS(wst) == 0);
    close(fd_noce);
    close(fd_ce);

    /* O_NONBLOCK honored */
    int fd_nb = open("/dev/bus/usb/001/002", O_RDWR | O_NONBLOCK | O_CLOEXEC);
    TEST_ASSERT(fd_nb >= 0);
    fl = fcntl(fd_nb, F_GETFL);
    TEST_ASSERT(fl >= 0 && (fl & O_NONBLOCK) != 0);
    struct pollfd npfd = { .fd = fd_nb, .events = POLLIN, .revents = 0 };
    TEST_ASSERT(poll(&npfd, 1, 1000) == 1 && (npfd.revents & POLLIN));
    TEST_ASSERT(read(fd_nb, gbuf, sizeof(gbuf)) > 0);
    errno = 0;
    TEST_ASSERT(read(fd_nb, gbuf, sizeof(gbuf)) == -1 && (errno == EAGAIN || errno == EWOULDBLOCK));
    close(fd_nb);

    /* High minor device open works */
    int fd_hi = open("/dev/bus/usb/003/005", O_RDWR | O_CLOEXEC);
    TEST_ASSERT(fd_hi >= 0);
    memset(gbuf, 0, sizeof(gbuf));
    read_exact(fd_hi, gbuf, 9);
    TEST_ASSERT(memcmp(gbuf, "USB_HIGH\n", 9) == 0);
    close(fd_hi);

    /* 3. /sys/dev/char selective bind filtering (189:0..16255 virtual, 1:3 host, malformed rejected) */
    {
        char lnk[256];
        ssize_t ll = readlink("/sys/dev/char/189:0", lnk, sizeof(lnk) - 1);
        TEST_ASSERT(ll > 0);
        lnk[ll] = '\0';
        TEST_ASSERT(strcmp(lnk, "../../bus/usb/devices/1-1") == 0);

        ll = readlink("/sys/dev/char/189:1", lnk, sizeof(lnk) - 1);
        TEST_ASSERT(ll > 0);
        lnk[ll] = '\0';
        TEST_ASSERT(strcmp(lnk, "../../bus/usb/devices/1-2") == 0);

        ll = readlink("/sys/dev/char/189:260", lnk, sizeof(lnk) - 1);
        TEST_ASSERT(ll > 0);
        lnk[ll] = '\0';
        TEST_ASSERT(strcmp(lnk, "../../bus/usb/devices/3-5") == 0);

        ll = readlink("/sys/dev/char/189:16255", lnk, sizeof(lnk) - 1);
        TEST_ASSERT(ll > 0);
        lnk[ll] = '\0';
        TEST_ASSERT(strcmp(lnk, "../../bus/usb/devices/127-128") == 0);

        /* Non-USB 1:3 (/dev/null) falls through to host /sys/dev/char */
        ll = readlink("/sys/dev/char/1:3", lnk, sizeof(lnk) - 1);
        TEST_ASSERT(ll > 0);
        lnk[ll] = '\0';
        TEST_ASSERT(strstr(lnk, "null") != NULL);
        TEST_ASSERT(stat("/sys/dev/char/1:3/uevent", &st) == 0 && S_ISREG(st.st_mode));

        /* Leading zeros (189:01) and out-of-range (189:16256) MUST NOT hit virtual bind */
        TEST_ASSERT_ERRNO(lstat("/sys/dev/char/189:01", &st), ENOENT);
        TEST_ASSERT_ERRNO(lstat("/sys/dev/char/189:16256", &st), ENOENT);

        /* statfs / fstatfs on virtual /sys bind mounts must spoof SYSFS_MAGIC (0x62656572) for systemd libudev */
        struct statfs sfs;
        memset(&sfs, 0, sizeof(sfs));
        TEST_ASSERT(statfs("/sys/devices/virtual/usb/1-2", &sfs) == 0);
        TEST_ASSERT((unsigned long)sfs.f_type == 0x62656572UL);
        memset(&sfs, 0, sizeof(sfs));
        TEST_ASSERT(statfs("/sys/bus/usb/devices/1-2", &sfs) == 0);
        TEST_ASSERT((unsigned long)sfs.f_type == 0x62656572UL);
        int sdfd = open("/sys/devices/virtual/usb/1-2", O_RDONLY | O_PATH | O_CLOEXEC);
        TEST_ASSERT(sdfd >= 0);
        memset(&sfs, 0, sizeof(sfs));
        TEST_ASSERT(fstatfs(sdfd, &sfs) == 0);
        TEST_ASSERT((unsigned long)sfs.f_type == 0x62656572UL);
        close(sdfd);
        /* Non-/sys fd must NOT be spoofed to SYSFS_MAGIC */
        int efd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(efd >= 0);
        memset(&sfs, 0, sizeof(sfs));
        TEST_ASSERT(fstatfs(efd, &sfs) == 0);
        TEST_ASSERT((unsigned long)sfs.f_type != 0x62656572UL);
        close(efd);
    }

    /* 4. Error handling + zero FD leaks across all malformed/error/truncated responses */
    int fds_before = count_open_fds();
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/010", O_RDWR | O_CLOEXEC), EACCES);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/011", O_RDWR | O_CLOEXEC), ENODEV);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/012", O_RDWR | O_CLOEXEC), EIO);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/013", O_RDWR | O_CLOEXEC), EACCES);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/014", O_RDWR | O_CLOEXEC), EIO);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/015", O_RDWR | O_CLOEXEC), EIO);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/016", O_RDWR | O_CLOEXEC), EIO);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/017", O_RDWR | O_CLOEXEC), EIO);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/018", O_RDWR | O_CLOEXEC), EIO);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/019", O_RDWR | O_CLOEXEC), EIO);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/020", O_RDWR | O_CLOEXEC), EIO);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/021", O_RDWR | O_CLOEXEC), EIO);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/022", O_RDWR | O_CLOEXEC), EIO);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/023", O_RDWR | O_CLOEXEC), EIO);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/024", O_RDWR | O_CLOEXEC), EIO);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/099", O_RDWR | O_CLOEXEC), ENOENT);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/002", O_RDWR | O_CREAT | O_EXCL, 0600), EEXIST);
    TEST_ASSERT_ERRNO(open("/dev/bus/usb/001/002", O_RDONLY | O_DIRECTORY), ENOTDIR);
    TEST_ASSERT(count_open_fds() == fds_before);

    /* 5. Verify ioctl('U') is NOT trapped by seccomp SIGSYS (zero overhead on usbfs FDs) */
    {
        int plain_fd = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
        TEST_ASSERT(plain_fd >= 0);
        unsigned char *canary_stk = mmap(NULL, 32768, PROT_READ | PROT_WRITE,
                                         MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        TEST_ASSERT(canary_stk != MAP_FAILED);
        stack_t cnss = { .ss_sp = canary_stk, .ss_flags = 0, .ss_size = 32768 };
        TEST_ASSERT(sigaltstack(&cnss, NULL) == 0);

        memset(canary_stk, 0xAA, 32768);
        TEST_ASSERT_ERRNO(syscall(SYS_ioctl, plain_fd, (unsigned long)_IO('U', 18), 0), ENOTTY);
        TEST_ASSERT_ERRNO(syscall(SYS_ioctl, plain_fd, (unsigned long)_IOWR('U', 0, uint64_t), 0), ENOTTY);
        size_t touched = 0;
        for (size_t i = 0; i < 32768; i++) {
            if (canary_stk[i] != 0xAA) touched++;
        }
        TEST_ASSERT(touched == 0);

        /* Positive control: stat() DOES trap on altstack */
        memset(canary_stk, 0xAA, 32768);
        TEST_ASSERT(stat("/dev/bus/usb/001/002", &st) == 0 && S_ISCHR(st.st_mode));
        touched = 0;
        for (size_t i = 0; i < 32768; i++) {
            if (canary_stk[i] != 0xAA) touched++;
        }
        TEST_ASSERT(touched > 0);

        stack_t cdss = { .ss_sp = NULL, .ss_flags = SS_DISABLE, .ss_size = 0 };
        TEST_ASSERT(sigaltstack(&cdss, NULL) == 0);
        TEST_ASSERT(munmap(canary_stk, 32768) == 0);
        close(plain_fd);
    }

    /* 6. Dynamic mount table (DMNT_VDEV_SYS_CHAR) preserves /dev/bus/usb and selective /sys/dev/char */
    fp = fork();
    if (fp == 0) {
        TEST_ASSERT(unshare(CLONE_NEWNS) == 0);
        TEST_ASSERT(stat("/dev/bus/usb/001/002", &st) == 0 && S_ISCHR(st.st_mode) &&
                    major(st.st_rdev) == VUSB_USB_MAJOR && minor(st.st_rdev) == 1);
        char lnk[256];
        ssize_t ll = readlink("/sys/dev/char/189:1", lnk, sizeof(lnk) - 1);
        TEST_ASSERT(ll > 0);
        lnk[ll] = '\0';
        TEST_ASSERT(strcmp(lnk, "../../bus/usb/devices/1-2") == 0);
        ll = readlink("/sys/dev/char/1:3", lnk, sizeof(lnk) - 1);
        TEST_ASSERT(ll > 0);
        lnk[ll] = '\0';
        TEST_ASSERT(strstr(lnk, "null") != NULL);
        TEST_ASSERT_ERRNO(lstat("/sys/dev/char/189:01", &st), ENOENT);
        TEST_ASSERT_ERRNO(lstat("/sys/dev/char/189:16256", &st), ENOENT);
        int dfd_u = open("/dev/bus/usb/001/002", O_RDWR | O_CLOEXEC);
        TEST_ASSERT(dfd_u >= 0);
        close(dfd_u);
        _exit(0);
    }
    TEST_ASSERT(fp > 0 && waitpid(fp, &wst, 0) == fp && WIFEXITED(wst) && WEXITSTATUS(wst) == 0);

    printf("VUSB_ALL_OK\n");
    return 0;
}
