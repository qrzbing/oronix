#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include "jx_vinput_proto.h"

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

static int make_listener(const char *dir, const char *name) {
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    snprintf(un.sun_path, sizeof(un.sun_path), "%s/%s", dir, name);
    unlink(un.sun_path);
    socklen_t slen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + strlen(un.sun_path) + 1);
    if (bind(fd, (struct sockaddr *)&un, slen) != 0) {
        close(fd);
        return -1;
    }
    if (listen(fd, 64) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void touch_file(const char *path, const char *content) {
    int fd = open(path, O_CREAT | O_WRONLY | O_TRUNC, 0660);
    if (fd >= 0) {
        if (content) {
            ssize_t wr = write(fd, content, strlen(content));
            (void)wr;
        }
        close(fd);
    }
}

static void set_bit(uint8_t *buf, size_t len, uint32_t bit) {
    if (bit / 8 < len) buf[bit / 8] |= (uint8_t)(1U << (bit & 7U));
}

int main(int argc, char **argv) {
    if (argc < 2) return 2;
    signal(SIGPIPE, SIG_IGN);
    const char *dir = argv[1];
    char devdir[256], pbuf[512];
    snprintf(devdir, sizeof(devdir), "%s/dev", dir);
    mkdir(devdir, 0755);
    snprintf(pbuf, sizeof(pbuf), "%s/event0", devdir); touch_file(pbuf, NULL);
    snprintf(pbuf, sizeof(pbuf), "%s/event1", devdir); touch_file(pbuf, NULL);
    snprintf(pbuf, sizeof(pbuf), "%s/event2", devdir); touch_file(pbuf, NULL);
    snprintf(pbuf, sizeof(pbuf), "%s/event3", devdir); unlink(pbuf);
    snprintf(pbuf, sizeof(pbuf), "%s/hidraw0", devdir); touch_file(pbuf, NULL);
    snprintf(pbuf, sizeof(pbuf), "%s/regular.txt", devdir); touch_file(pbuf, "plain\n");

    int l_e0  = make_listener(dir, "e0");
    int l_e1  = make_listener(dir, "e1");
    int l_e2  = make_listener(dir, "e2");
    int l_h0  = make_listener(dir, "h0");
    int l_ctl = make_listener(dir, "ctl");
    if (l_e0 < 0 || l_e1 < 0 || l_e2 < 0 || l_h0 < 0 || l_ctl < 0) return 3;

    snprintf(pbuf, sizeof(pbuf), "%s/ready", dir);
    touch_file(pbuf, "1");

    int e0_fds[64], ne0 = 0;
    int e1_fds[64], ne1 = 0;
    int e2_fds[64], ne2 = 0;
    int h0_fds[64], nh0 = 0;
    int e1_disconnected = 0;
    struct { int fd; int64_t expire; } hung[32];
    int nhung = 0;

    for (;;) {
        struct pollfd pfds[5 + 64 + 64 + 64 + 64];
        int np = 0;
        pfds[np++] = (struct pollfd){ l_e0, POLLIN, 0 };
        pfds[np++] = (struct pollfd){ l_e1, POLLIN, 0 };
        pfds[np++] = (struct pollfd){ l_e2, POLLIN, 0 };
        pfds[np++] = (struct pollfd){ l_ctl, POLLIN, 0 };
        pfds[np++] = (struct pollfd){ l_h0, POLLIN, 0 };
        for (int i = 0; i < ne0; i++) pfds[np++] = (struct pollfd){ e0_fds[i], POLLIN, 0 };
        for (int i = 0; i < ne1; i++) pfds[np++] = (struct pollfd){ e1_fds[i], POLLIN, 0 };
        for (int i = 0; i < ne2; i++) pfds[np++] = (struct pollfd){ e2_fds[i], POLLIN, 0 };
        int h0_base = 5 + ne0 + ne1 + ne2;
        int polled_nh0 = nh0;
        for (int i = 0; i < nh0; i++) pfds[np++] = (struct pollfd){ h0_fds[i], POLLIN, 0 };

        int pr = poll(pfds, (nfds_t)np, 50);
        int64_t tnow = now_ms();
        for (int i = 0; i < nhung; ) {
            if (tnow >= hung[i].expire) {
                close(hung[i].fd);
                hung[i] = hung[--nhung];
            } else {
                i++;
            }
        }
        if (pr <= 0) continue;

        /* Accept e0 */
        if (pfds[0].revents & POLLIN) {
            for (;;) {
                int c = accept4(l_e0, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
                if (c < 0) break;
                struct sockaddr_un pun;
                socklen_t plen = sizeof(pun);
                if (getpeername(c, (struct sockaddr *)&pun, &plen) != 0 ||
                    plen < 10 || pun.sun_family != AF_UNIX ||
                    pun.sun_path[0] != '\0' || memcmp(pun.sun_path + 1, "oxvd:e0", 7) != 0) {
                    close(c);
                    continue;
                }
                struct gp_input_event ev1 = { 123, 456, GP_EV_KEY, GP_BTN_SOUTH, 1 };
                (void)send(c, &ev1, sizeof(ev1), MSG_NOSIGNAL);
                struct gp_input_event batch[3] = {
                    { 123, 457, GP_EV_ABS, GP_ABS_X, 1234 },
                    { 123, 457, GP_EV_ABS, GP_ABS_Y, -5678 },
                    { 123, 457, GP_EV_SYN, GP_SYN_REPORT, 0 },
                };
                (void)send(c, batch, sizeof(batch), MSG_NOSIGNAL);
                if (ne0 < 64) e0_fds[ne0++] = c; else close(c);
            }
        }
        /* Accept e1 */
        if (pfds[1].revents & POLLIN) {
            for (;;) {
                int c = accept4(l_e1, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
                if (c < 0) break;
                if (e1_disconnected) { close(c); continue; }
                if (ne1 < 64) e1_fds[ne1++] = c; else close(c);
            }
        }
        /* Accept e2 */
        if (pfds[2].revents & POLLIN) {
            for (;;) {
                int c = accept4(l_e2, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
                if (c < 0) break;
                if (ne2 < 64) e2_fds[ne2++] = c; else close(c);
            }
        }
        /* Accept h0 */
        if (pfds[4].revents & POLLIN) {
            for (;;) {
                int c = accept4(l_h0, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
                if (c < 0) break;
                struct sockaddr_un pun;
                socklen_t plen = sizeof(pun);
                if (getpeername(c, (struct sockaddr *)&pun, &plen) != 0 ||
                    plen < 10 || pun.sun_family != AF_UNIX ||
                    pun.sun_path[0] != '\0' || memcmp(pun.sun_path + 1, "oxvd:h0", 7) != 0) {
                    close(c);
                    continue;
                }
                if (nh0 < 64) h0_fds[nh0++] = c; else close(c);
            }
        }
        /* Accept ctl */
        if (pfds[3].revents & POLLIN) {
            for (;;) {
                int c = accept4(l_ctl, NULL, NULL, SOCK_CLOEXEC);
                if (c < 0) break;
                uint8_t rbuf[sizeof(struct gp_ctl_req) + GP_MAX_IOCTL_PAYLOAD];
                ssize_t nr = recv(c, rbuf, sizeof(rbuf), 0);
                if (nr < (ssize_t)sizeof(struct gp_ctl_req)) { close(c); continue; }
                struct gp_ctl_req req;
                memcpy(&req, rbuf, sizeof(req));
                if (req.magic != GP_CTL_MAGIC || req.version != GP_PROTO_VER) { close(c); continue; }

                if (req.dev_idx == 2) {
                    /* Hung device: intentionally do not reply so client hits 500ms timeout */
                    if (nhung < 32) {
                        hung[nhung].fd = c;
                        hung[nhung].expire = now_ms() + 1500;
                        nhung++;
                    } else {
                        close(c);
                    }
                    continue;
                }

                struct gp_ctl_resp resp;
                memset(&resp, 0, sizeof(resp));
                resp.magic = GP_CTL_MAGIC;
                uint8_t out[GP_MAX_IOCTL_PAYLOAD];
                memset(out, 0, sizeof(out));
                uint32_t out_len = 0;

                if (req.kind == GP_KIND_HIDRAW) {
                    if (req.dev_idx != 0) {
                        resp.ret = -ENODEV;
                    } else if (req.cmd == GP_HIDIOCGRDESCSIZE) {
                        int32_t sz = 42;
                        memcpy(out, &sz, 4);
                        out_len = 4;
                        resp.ret = 0;
                    } else if (req.cmd == GP_HIDIOCGRAWINFO) {
                        struct {
                            uint32_t bustype;
                            int16_t  vendor;
                            int16_t  product;
                        } hinfo = {
                            GP_BUS_VIRTUAL, (int16_t)GP_VIRTUAL_VENDOR, (int16_t)GP_VIRTUAL_PRODUCT
                        };
                        memcpy(out, &hinfo, sizeof(hinfo));
                        out_len = (uint32_t)sizeof(hinfo);
                        resp.ret = 0;
                    } else if (GP_IOC_TYPE(req.cmd) == (uint32_t)'H' && GP_IOC_NR(req.cmd) == 0x04U) {
                        const char *nm = "Oronix Virtual HID";
                        uint32_t n = (uint32_t)(strlen(nm) + 1);
                        if (n > req.out_cap) n = req.out_cap;
                        memcpy(out, nm, n);
                        out_len = n;
                        resp.ret = (int32_t)n;
                    } else if (req.cmd == GP_HIDIOCREVOKE) {
                        resp.ret = (req.in_len == 0 && req.out_cap == 0) ? 0 : -EINVAL;
                    } else {
                        resp.ret = -ENOTTY;
                    }
                } else if (req.dev_idx == 1 && e1_disconnected) {
                    resp.ret = -ENODEV;
                } else if (req.cmd == GP_EVIOCGVERSION) {
                    int32_t v = (int32_t)GP_EV_VERSION;
                    memcpy(out, &v, 4);
                    out_len = 4;
                    resp.ret = 0;
                } else if (req.cmd == GP_EVIOCGID) {
                    struct gp_input_id id = {
                        GP_BUS_VIRTUAL, GP_VIRTUAL_VENDOR, GP_VIRTUAL_PRODUCT, GP_VIRTUAL_VERSION
                    };
                    memcpy(out, &id, sizeof(id));
                    out_len = sizeof(id);
                    resp.ret = 0;
                } else if (GP_IOC_NR(req.cmd) == GP_EVIOC_NR_GNAME) {
                    const char *nm = "Oronix Virtual Gamepad";
                    uint32_t n = (uint32_t)(strlen(nm) + 1);
                    if (n > req.out_cap) n = req.out_cap;
                    memcpy(out, nm, n);
                    out_len = n;
                    resp.ret = (int32_t)n;
                } else if (GP_IOC_NR(req.cmd) >= GP_EVIOC_NR_GBIT_MIN &&
                           GP_IOC_NR(req.cmd) <= GP_EVIOC_NR_GBIT_MAX) {
                    uint32_t ev = GP_IOC_NR(req.cmd) - GP_EVIOC_NR_GBIT_MIN;
                    uint32_t n = req.out_cap;
                    if (n > GP_MAX_IOCTL_PAYLOAD) n = GP_MAX_IOCTL_PAYLOAD;
                    if (ev == 0) {
                        set_bit(out, n, GP_EV_SYN); set_bit(out, n, GP_EV_KEY);
                        set_bit(out, n, GP_EV_ABS); set_bit(out, n, GP_EV_FF);
                    } else if (ev == GP_EV_KEY) {
                        set_bit(out, n, GP_BTN_SOUTH); set_bit(out, n, GP_BTN_START);
                    } else if (ev == GP_EV_ABS) {
                        set_bit(out, n, GP_ABS_X); set_bit(out, n, GP_ABS_Y);
                    } else if (ev == GP_EV_FF) {
                        set_bit(out, n, GP_FF_RUMBLE);
                    }
                    out_len = n;
                    resp.ret = (int32_t)n;
                } else if (GP_IOC_NR(req.cmd) >= GP_EVIOC_NR_GABS_MIN &&
                           GP_IOC_NR(req.cmd) <= GP_EVIOC_NR_GABS_MAX) {
                    struct gp_input_absinfo ai = { 0, -32768, 32767, 0, 128, 0 };
                    memcpy(out, &ai, sizeof(ai));
                    out_len = sizeof(ai);
                    resp.ret = 0;
                } else if (req.cmd == GP_EVIOCGEFFECTS) {
                    int32_t effs = GP_MAX_EFFECTS;
                    memcpy(out, &effs, 4);
                    out_len = 4;
                    resp.ret = 0;
                } else if (req.cmd == GP_EVIOCSFF) {
                    if (!(req.flags & GP_REQ_F_WRITABLE)) {
                        resp.ret = -EACCES;
                    } else if (req.in_len != sizeof(struct gp_ff_effect) ||
                               (size_t)nr < sizeof(req) + sizeof(struct gp_ff_effect)) {
                        resp.ret = -EINVAL;
                    } else {
                        struct gp_ff_effect eff;
                        memcpy(&eff, rbuf + sizeof(req), sizeof(eff));
                        if (eff.id == -1) eff.id = 3;
                        memcpy(out, &eff, sizeof(eff));
                        out_len = sizeof(eff);
                        resp.ret = 0;
                    }
                } else if (req.cmd == GP_EVIOCRMFF) {
                    if (!(req.flags & GP_REQ_F_WRITABLE)) resp.ret = -EACCES;
                    else if (req.in_len == 0 && req.out_cap == 0 && req.raw_arg == 3) resp.ret = 0;
                    else resp.ret = -EINVAL;
                } else if (req.cmd == GP_EVIOCGRAB) {
                    if (req.in_len != 0 || req.out_cap != 0) {
                        resp.ret = -EINVAL;
                    } else {
                        if (req.raw_arg == 99) {
                            snprintf(pbuf, sizeof(pbuf), "%s/event3", devdir);
                            touch_file(pbuf, NULL);
                        } else if (req.raw_arg == 98) {
                            snprintf(pbuf, sizeof(pbuf), "%s/event3", devdir);
                            unlink(pbuf);
                        }
                        resp.ret = 0;
                    }
                } else if (req.cmd == GP_EVIOCREVOKE) {
                    if (req.dev_idx == 1) {
                        for (int i = 0; i < ne1; i++) close(e1_fds[i]);
                        ne1 = 0;
                        e1_disconnected = 1;
                    }
                    resp.ret = 0;
                } else {
                    resp.ret = -ENOTTY;
                }

                resp.out_len = out_len;
                struct iovec iov[2] = { { &resp, sizeof(resp) }, { out, out_len } };
                struct msghdr mh;
                memset(&mh, 0, sizeof(mh));
                mh.msg_iov = iov;
                mh.msg_iovlen = out_len > 0 ? 2 : 1;
                (void)sendmsg(c, &mh, MSG_NOSIGNAL);
                close(c);
            }
        }

        /* Handle incoming EV_FF writes on e0 */
        int base = 5;
        for (int i = 0; i < ne0; ) {
            if (pfds[base + i].revents & (POLLIN | POLLHUP | POLLERR)) {
                struct gp_input_event ev;
                ssize_t nr = recv(e0_fds[i], &ev, sizeof(ev), 0);
                if (nr <= 0) {
                    close(e0_fds[i]);
                    e0_fds[i] = e0_fds[--ne0];
                    pfds[base + i] = pfds[base + ne0];
                    continue;
                }
                if (nr == (ssize_t)sizeof(ev) && ev.type == GP_EV_FF && ev.code == 3 && ev.value == 1) {
                    struct gp_input_event ack = { 999, 111, GP_EV_KEY, GP_BTN_START, 1 };
                    (void)send(e0_fds[i], &ack, sizeof(ack), MSG_NOSIGNAL);
                }
            }
            i++;
        }
        /* Clean up closed h0 clients to avoid POLLHUP busy-looping */
        int h0_dirty = 0;
        for (int i = 0; i < polled_nh0; i++) {
            if (pfds[h0_base + i].revents & (POLLIN | POLLHUP | POLLERR)) {
                uint8_t tmp[64];
                ssize_t nr = recv(h0_fds[i], tmp, sizeof(tmp), 0);
                if (nr <= 0) {
                    close(h0_fds[i]);
                    h0_fds[i] = -1;
                    h0_dirty = 1;
                }
            }
        }
        if (h0_dirty) {
            int dst = 0;
            for (int i = 0; i < nh0; i++) {
                if (h0_fds[i] >= 0) h0_fds[dst++] = h0_fds[i];
            }
            nh0 = dst;
        }
    }
    return 0;
}
