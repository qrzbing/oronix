#ifndef ORONIX_LK_CONFIG_H
#define ORONIX_LK_CONFIG_H

/* Compile-time feature gates for standalone or embedded lkernel builds. */

#ifndef LKERNEL_ENABLE_SYSV
#define LKERNEL_ENABLE_SYSV 1
#endif

#ifndef LKERNEL_ENABLE_BINFMT
#define LKERNEL_ENABLE_BINFMT 1
#endif

#ifndef LKERNEL_ENABLE_VINPUT
#define LKERNEL_ENABLE_VINPUT 1
#endif

#ifndef LKERNEL_ENABLE_TEST_HOOKS
#define LKERNEL_ENABLE_TEST_HOOKS 1
#endif

#endif /* ORONIX_LK_CONFIG_H */
