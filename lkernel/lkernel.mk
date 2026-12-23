# Shared build metadata and compiler flags for lkernel (Unity Build).
# Included by both root Makefile (LKERNEL_DIR=lkernel) and lkernel/Makefile (LKERNEL_DIR=.).

ifndef LKERNEL_DIR
LKERNEL_DIR := $(patsubst %/,%,$(dir $(lastword $(MAKEFILE_LIST))))
endif

HOST_ARCH ?= $(shell uname -m)
EXTRA_CFLAGS ?=

LKERNEL_ENTRY := $(LKERNEL_DIR)/lkernel.c

LKERNEL_HDRS := \
	$(LKERNEL_DIR)/include/lk_config.h \
	$(LKERNEL_DIR)/include/lk_uapi.h \
	$(LKERNEL_DIR)/include/lk_state.h \
	$(LKERNEL_DIR)/include/lk_internal.h \
	$(LKERNEL_DIR)/include/lk_vinput_proto.h

LKERNEL_SRCS := \
	$(LKERNEL_ENTRY) \
	$(LKERNEL_HDRS) \
	$(LKERNEL_DIR)/src/lk_arch.c \
	$(LKERNEL_DIR)/src/lk_base.c \
	$(LKERNEL_DIR)/src/lk_nix_cache.c \
	$(LKERNEL_DIR)/src/lk_vinput.c \
	$(LKERNEL_DIR)/src/lk_path.c \
	$(LKERNEL_DIR)/src/lk_procfs.c \
	$(LKERNEL_DIR)/src/lk_netlink.c \
	$(LKERNEL_DIR)/src/lk_cred.c \
	$(LKERNEL_DIR)/src/lk_sysv.c \
	$(LKERNEL_DIR)/src/lk_seccomp.c \
	$(LKERNEL_DIR)/src/lk_execmod.c \
	$(LKERNEL_DIR)/src/lk_binfmt.c \
	$(LKERNEL_DIR)/src/lk_elf.c \
	$(LKERNEL_DIR)/src/lk_dispatch_fs.c \
	$(LKERNEL_DIR)/src/lk_dispatch.c \
	$(LKERNEL_DIR)/src/lk_main.c

LKERNEL_ARCH_FLAGS := $(if $(filter aarch64 arm64,$(HOST_ARCH)),-mno-outline-atomics -mbranch-protection=none,)

LKERNEL_CFLAGS = -O2 -Wall -Wextra -fvisibility=hidden -ffreestanding -nostdlib \
	-fno-stack-protector -fno-asynchronous-unwind-tables -fPIE \
	-I$(LKERNEL_DIR)/include $(LKERNEL_ARCH_FLAGS) $(EXTRA_CFLAGS)

LKERNEL_LDFLAGS = -nostdlib -static-pie -Wl,--no-dynamic-linker

LKERNEL_ANDROID_FLAGS = -O2 -Wall -Wextra -DLKERNEL_ENABLE_TEST_HOOKS=0 -fvisibility=hidden \
	-ffreestanding -nostdlib -fno-stack-protector -fno-asynchronous-unwind-tables -fPIE \
	-I$(LKERNEL_DIR)/include -fno-sanitize=shadow-call-stack -mbranch-protection=none \
	-mno-outline-atomics -static-pie -Wl,--no-dynamic-linker -Wl,-z,max-page-size=16384
