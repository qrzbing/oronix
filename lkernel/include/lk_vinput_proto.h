#ifndef ORONIX_LK_VINPUT_PROTO_H
#define ORONIX_LK_VINPUT_PROTO_H

/*
 * Frozen wire contract shared between:
 *   - lkernel/src/lk_vinput.c (freestanding -nostdlib guest syscall interceptor)
 *   - app/jni/gamepad/gpbridge.c (host Android/NDK virtual gamepad daemon)
 *   - host C unit tests (app/test/gpbridge_test.c, lkernel/test/test_vinput/)
 *
 * Keep this header freestanding-safe: depend only on <stdint.h> / <stddef.h>.
 * Zero static pointers or relocatable globals (lkernel requires zero relocs).
 */
#include <stddef.h>
#include <stdint.h>

#define GP_CTL_MAGIC          0x4F584750U /* "OXGP" */
#define GP_PROTO_VER          1U

#define GP_KIND_EVDEV         1U
#define GP_KIND_HIDRAW        2U

#define GP_MAX_DEVICES        16
#define GP_EVDEV_MAJOR        13U
#define GP_EVDEV_MINOR_BASE   64U
#define GP_HIDRAW_MAJOR       240U
#define GP_HIDRAW_MINOR_BASE  0U
#define GP_MAX_EFFECTS        16
#define GP_MAX_IOCTL_PAYLOAD  4104U /* covers struct hidraw_report_descriptor (4100B) */
#define GP_CTL_TIMEOUT_MS     500

/*
 * Abstract AF_UNIX client bind address encoding:
 *   sun_path[0] = '\0'
 *   "oxvd:<e|h><idx><r|w>:<16-hex-cookie>"
 * Example (26 bytes total including leading NUL):
 *   "\0oxvd:e0w:0000123400000001"
 *
 * Advantages:
 *   - Stateless across dup/dup3/fcntl(F_DUPFD)/fork/execve/SCM_RIGHTS.
 *   - Survives server disconnect (unlike getpeername which clears on peer close).
 *   - Carries open write permission ('w' vs 'r') and unique 64-bit cookie so
 *     gpbridge can linearize pending write(EV_FF) on the client's data socket
 *     before executing any control ioctl RPC from that same open file handle.
 */
#define GP_ADDR_PREFIX        "oxvd:"
#define GP_ADDR_PREFIX_LEN    5U
#define GP_ADDR_MAX_LEN       40U

/* Request flags in gp_ctl_req.flags */
#define GP_REQ_F_WRITABLE     (1U << 0)

/* Standard Linux _IOC macros (aarch64 / x86_64 generic UAPI values) */
#define GP_IOC_NRBITS         8U
#define GP_IOC_TYPEBITS       8U
#define GP_IOC_SIZEBITS       14U
#define GP_IOC_DIRBITS        2U

#define GP_IOC_NRSHIFT        0U
#define GP_IOC_TYPESHIFT      (GP_IOC_NRSHIFT + GP_IOC_NRBITS)
#define GP_IOC_SIZESHIFT      (GP_IOC_TYPESHIFT + GP_IOC_TYPEBITS)
#define GP_IOC_DIRSHIFT       (GP_IOC_SIZESHIFT + GP_IOC_SIZEBITS)

#define GP_IOC_NONE           0U
#define GP_IOC_WRITE          1U
#define GP_IOC_READ           2U

#define GP_IOC_DIR(cmd)       (((uint32_t)(cmd) >> GP_IOC_DIRSHIFT) & 0x3U)
#define GP_IOC_TYPE(cmd)      (((uint32_t)(cmd) >> GP_IOC_TYPESHIFT) & 0xFFU)
#define GP_IOC_NR(cmd)        (((uint32_t)(cmd) >> GP_IOC_NRSHIFT) & 0xFFU)
#define GP_IOC_SIZE(cmd)      (((uint32_t)(cmd) >> GP_IOC_SIZESHIFT) & 0x3FFFU)

#define GP_IOC(dir, type, nr, size) \
    (((uint32_t)(dir)  << GP_IOC_DIRSHIFT)  | \
     ((uint32_t)(type) << GP_IOC_TYPESHIFT) | \
     ((uint32_t)(nr)   << GP_IOC_NRSHIFT)   | \
     ((uint32_t)(size) << GP_IOC_SIZESHIFT))

/* Exact Linux UAPI evdev / hidraw ioctl command numbers (aarch64 & x86_64 LP64) */
#define GP_EVIOCGVERSION      0x80044501U /* _IOR('E', 0x01, int) */
#define GP_EVIOCGID           0x80084502U /* _IOR('E', 0x02, struct input_id) */
#define GP_EVIOCGREP          0x80084503U /* _IOR('E', 0x03, unsigned int[2]) */
#define GP_EVIOCSREP          0x40084503U /* _IOW('E', 0x03, unsigned int[2]) */
#define GP_EVIOCSFF           0x40304580U /* _IOW('E', 0x80, struct ff_effect) — IN+OUT! */
#define GP_EVIOCRMFF          0x40044581U /* _IOW('E', 0x81, int) — VALUE arg! */
#define GP_EVIOCGEFFECTS      0x80044584U /* _IOR('E', 0x84, int) */
#define GP_EVIOCGRAB          0x40044590U /* _IOW('E', 0x90, int) — VALUE arg! */
#define GP_EVIOCREVOKE        0x40044591U /* _IOW('E', 0x91, int) — VALUE arg! */
#define GP_EVIOCSCLOCKID      0x400445A0U /* _IOW('E', 0xA0, int) */

/* Variable-length / nr-indexed evdev ioctls (match by GP_IOC_NR) */
#define GP_EVIOC_NR_GNAME     0x06U
#define GP_EVIOC_NR_GPHYS     0x07U
#define GP_EVIOC_NR_GUNIQ     0x08U
#define GP_EVIOC_NR_GPROP     0x09U
#define GP_EVIOC_NR_GMTSLOTS  0x0AU
#define GP_EVIOC_NR_GKEY      0x18U
#define GP_EVIOC_NR_GLED      0x19U
#define GP_EVIOC_NR_GSND      0x1AU
#define GP_EVIOC_NR_GSW       0x1BU
#define GP_EVIOC_NR_GBIT_MIN  0x20U
#define GP_EVIOC_NR_GBIT_MAX  0x3FU
#define GP_EVIOC_NR_GABS_MIN  0x40U
#define GP_EVIOC_NR_GABS_MAX  0x7FU
#define GP_EVIOC_NR_SABS_MIN  0xC0U
#define GP_EVIOC_NR_SABS_MAX  0xFFU

/* Exact Linux UAPI hidraw ioctl command numbers */
#define GP_HIDIOCGRDESCSIZE   0x80044801U /* _IOR('H', 0x01, int) */
#define GP_HIDIOCGRDESC       0x90044802U /* _IOR('H', 0x02, struct hidraw_report_descriptor) — reads 4B size first! */
#define GP_HIDIOCGRAWINFO     0x80084803U /* _IOR('H', 0x03, struct hidraw_devinfo) */
#define GP_HIDIOCREVOKE       0x4004480DU /* _IOW('H', 0x0D, int) — VALUE arg! */

/* Linux evdev event types & codes */
#define GP_EV_SYN             0x00U
#define GP_EV_KEY             0x01U
#define GP_EV_ABS             0x03U
#define GP_EV_FF              0x15U
#define GP_EV_MAX             0x1FU

#define GP_SYN_REPORT         0U
#define GP_SYN_DROPPED        3U

/* Standard Linux Gamepad button codes (linux/input-event-codes.h) */
#define GP_BTN_SOUTH          0x130U /* 304: A / Cross */
#define GP_BTN_EAST           0x131U /* 305: B / Circle */
#define GP_BTN_NORTH          0x133U /* 307: X / Triangle (Linux BTN_NORTH == BTN_X) */
#define GP_BTN_WEST           0x134U /* 308: Y / Square (Linux BTN_WEST == BTN_Y) */
#define GP_BTN_TL             0x136U /* 310: L1 / LB */
#define GP_BTN_TR             0x137U /* 311: R1 / RB */
#define GP_BTN_TL2            0x138U /* 312: L2 digital */
#define GP_BTN_TR2            0x139U /* 313: R2 digital */
#define GP_BTN_SELECT         0x13AU /* 314: Back / View / Share */
#define GP_BTN_START          0x13BU /* 315: Start / Menu / Options */
#define GP_BTN_MODE           0x13CU /* 316: Guide / Home / PS */
#define GP_BTN_THUMBL         0x13DU /* 317: L3 */
#define GP_BTN_THUMBR         0x13EU /* 318: R3 */
#define GP_BTN_DPAD_UP        0x220U /* 544 */
#define GP_BTN_DPAD_DOWN      0x221U /* 545 */
#define GP_BTN_DPAD_LEFT      0x222U /* 546 */
#define GP_BTN_DPAD_RIGHT     0x223U /* 547 */
#define GP_KEY_MAX            0x2FFU

/* Standard Linux Gamepad absolute axes */
#define GP_ABS_X              0x00U  /* Left stick X: -32768..32767 */
#define GP_ABS_Y              0x01U  /* Left stick Y: -32768..32767 */
#define GP_ABS_Z              0x02U  /* Left trigger:  0..1023 (or 0..255) */
#define GP_ABS_RX             0x03U  /* Right stick X: -32768..32767 */
#define GP_ABS_RY             0x04U  /* Right stick Y: -32768..32767 */
#define GP_ABS_RZ             0x05U  /* Right trigger: 0..1023 */
#define GP_ABS_HAT0X          0x10U  /* D-Pad X: -1..1 */
#define GP_ABS_HAT0Y          0x11U  /* D-Pad Y: -1..1 */
#define GP_ABS_MAX            0x3FU

/* Linux Force Feedback constants */
#define GP_FF_RUMBLE          0x50U
#define GP_FF_GAIN            0x60U
#define GP_FF_MAX             0x7FU

/* Linux evdev bus & version constants */
#define GP_EV_VERSION         0x010001U
#define GP_BUS_USB            0x0003U
#define GP_BUS_BLUETOOTH      0x0005U
#define GP_BUS_VIRTUAL        0x0006U

/* Standardized virtual gamepad ID (avoids SDL double-remapping Android .kl layouts) */
#define GP_VIRTUAL_VENDOR     0x1D6BU /* Linux Foundation / generic virtual */
#define GP_VIRTUAL_PRODUCT    0x045EU /* Oronix Virtual Gamepad */
#define GP_VIRTUAL_VERSION    0x0100U

/*
 * ABI-exact Linux LP64 input structures (aarch64 & x86_64).
 */
struct gp_input_event {
    int64_t  tv_sec;
    int64_t  tv_usec;
    uint16_t type;
    uint16_t code;
    int32_t  value;
};

struct gp_input_id {
    uint16_t bustype;
    uint16_t vendor;
    uint16_t product;
    uint16_t version;
};

struct gp_input_absinfo {
    int32_t value;
    int32_t minimum;
    int32_t maximum;
    int32_t fuzz;
    int32_t flat;
    int32_t resolution;
};

struct gp_ff_effect {
    uint16_t type;
    int16_t  id;
    uint16_t direction;
    uint16_t trigger_button;
    uint16_t trigger_interval;
    uint16_t replay_length;
    uint16_t replay_delay;
    uint16_t _pad;
    union {
        struct {
            uint16_t strong_magnitude;
            uint16_t weak_magnitude;
        } rumble;
        uint8_t raw[32];
    } u;
};

/*
 * Control RPC wire headers (SOCK_SEQPACKET on <vinput_dir>/ctl).
 * Request message = [struct gp_ctl_req] + [in_len bytes from guest pointer (if in_len > 0)].
 * Response message = [struct gp_ctl_resp] + [out_len bytes to guest pointer (if out_len > 0)].
 */
struct gp_ctl_req {
    uint32_t magic;
    uint16_t version;
    uint8_t  kind;       /* GP_KIND_EVDEV or GP_KIND_HIDRAW */
    uint8_t  dev_idx;    /* 0..GP_MAX_DEVICES-1 */
    uint64_t cookie;     /* client identity from abstract socket name */
    uint32_t cmd;        /* Linux ioctl command (low 32 bits) */
    uint32_t in_len;     /* bytes appended after this header */
    uint32_t out_cap;    /* max bytes guest buffer accepts */
    uint32_t flags;      /* GP_REQ_F_* */
    uint64_t raw_arg;    /* raw integer arg for value-based ioctls */
};

struct gp_ctl_resp {
    uint32_t magic;
    int32_t  ret;        /* syscall return value (>=0 or -errno) */
    uint32_t out_len;    /* payload bytes appended after this header */
    uint32_t reserved;
};

_Static_assert(sizeof(struct gp_input_event) == 24, "gp_input_event must be 24B LP64");
_Static_assert(sizeof(struct gp_input_id) == 8, "gp_input_id must be 8B");
_Static_assert(sizeof(struct gp_input_absinfo) == 24, "gp_input_absinfo must be 24B");
_Static_assert(sizeof(struct gp_ff_effect) == 48, "gp_ff_effect must be 48B LP64");
_Static_assert(offsetof(struct gp_ff_effect, u.rumble.strong_magnitude) == 16,
               "ff_effect.u.rumble offset must match Linux LP64 ABI");
_Static_assert(sizeof(struct gp_ctl_req) == 40, "gp_ctl_req must be 40B");
_Static_assert(sizeof(struct gp_ctl_resp) == 16, "gp_ctl_resp must be 16B");

/*
 * ioctl ABI classification (handles the 4 Linux evdev/hidraw quirks cleanly):
 *   GP_IOCTL_VALUE     : 3rd arg is integer value, NEVER dereference!
 *   GP_IOCTL_INOUT     : send in_len from guest AND write back up to out_cap (e.g. EVIOCSFF!)
 *   GP_IOCTL_HID_RDESC : HIDIOCGRDESC — read 4B desc.size first, then write back <= 4100B
 *   GP_IOCTL_OUT       : _IOC_READ only
 *   GP_IOCTL_IN        : _IOC_WRITE only
 *   GP_IOCTL_NONE      : no payload
 */
enum gp_ioctl_mode {
    GP_IOCTL_NONE = 0,
    GP_IOCTL_VALUE = 1,
    GP_IOCTL_IN = 2,
    GP_IOCTL_OUT = 3,
    GP_IOCTL_INOUT = 4,
    GP_IOCTL_HID_RDESC = 5,
};

static inline enum gp_ioctl_mode gp_classify_ioctl(uint32_t cmd, uint32_t *in_len_out, uint32_t *out_cap_out) {
    uint32_t size = GP_IOC_SIZE(cmd);
    uint32_t dir = GP_IOC_DIR(cmd);
    uint32_t type = GP_IOC_TYPE(cmd);
    uint32_t nr = GP_IOC_NR(cmd);

    *in_len_out = 0;
    *out_cap_out = 0;

    /* 1. Value-passed ioctls: dereferencing arg would SIGSEGV */
    if (cmd == GP_EVIOCRMFF || cmd == GP_EVIOCGRAB ||
        cmd == GP_EVIOCREVOKE || cmd == GP_HIDIOCREVOKE) {
        return GP_IOCTL_VALUE;
    }

    /* 2. EVIOCSFF is declared _IOW but writes back allocated effect.id */
    if (cmd == GP_EVIOCSFF) {
        *in_len_out = sizeof(struct gp_ff_effect);
        *out_cap_out = sizeof(struct gp_ff_effect);
        return GP_IOCTL_INOUT;
    }

    /* 3. HIDIOCGRDESC is declared _IOR but reads 4B desc.size before writing back */
    if (cmd == GP_HIDIOCGRDESC) {
        *in_len_out = 4U;
        *out_cap_out = 4100U;
        return GP_IOCTL_HID_RDESC;
    }

    /* 4. EVIOCGMTSLOTS reads requested code (4B) and writes back values */
    if (type == (uint32_t)'E' && nr == GP_EVIOC_NR_GMTSLOTS && size >= 4U) {
        if (size > GP_MAX_IOCTL_PAYLOAD) size = GP_MAX_IOCTL_PAYLOAD;
        *in_len_out = 4U;
        *out_cap_out = size;
        return GP_IOCTL_INOUT;
    }

    if (size > GP_MAX_IOCTL_PAYLOAD) size = GP_MAX_IOCTL_PAYLOAD;

    if (dir == (GP_IOC_READ | GP_IOC_WRITE)) {
        *in_len_out = size;
        *out_cap_out = size;
        return GP_IOCTL_INOUT;
    }
    if (dir == GP_IOC_READ) {
        *out_cap_out = size;
        return GP_IOCTL_OUT;
    }
    if (dir == GP_IOC_WRITE) {
        *in_len_out = size;
        return GP_IOCTL_IN;
    }
    return GP_IOCTL_NONE;
}

#endif /* ORONIX_LK_VINPUT_PROTO_H */
