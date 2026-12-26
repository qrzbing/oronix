#ifndef JANUX_CONFIG_H
#define JANUX_CONFIG_H

/* Compile-time feature gates for standalone or embedded janux builds. */

#ifndef JANUX_ENABLE_SYSV
#define JANUX_ENABLE_SYSV 1
#endif

#ifndef JANUX_ENABLE_BINFMT
#define JANUX_ENABLE_BINFMT 1
#endif

#ifndef JANUX_ENABLE_VINPUT
#define JANUX_ENABLE_VINPUT 1
#endif

#ifndef JANUX_ENABLE_VUSB
#define JANUX_ENABLE_VUSB 1
#endif

#ifndef JANUX_ENABLE_DIR_CACHE
#define JANUX_ENABLE_DIR_CACHE 1
#endif

#ifndef JANUX_ENABLE_DYN_MOUNT
#define JANUX_ENABLE_DYN_MOUNT 1
#endif

#ifndef JANUX_ENABLE_TEST_HOOKS
#define JANUX_ENABLE_TEST_HOOKS 1
#endif

#endif /* JANUX_CONFIG_H */
