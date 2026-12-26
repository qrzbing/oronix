# Shared build metadata and compiler flags for janux (Unity Build).
# Included by both root Makefile (JANUX_DIR=janux) and janux/Makefile (JANUX_DIR=.).

ifndef JANUX_DIR
JANUX_DIR := $(patsubst %/,%,$(dir $(lastword $(MAKEFILE_LIST))))
endif

HOST_ARCH ?= $(shell uname -m)
EXTRA_CFLAGS ?=

JANUX_ENTRY := $(JANUX_DIR)/janux.c

JANUX_HDRS := \
	$(JANUX_DIR)/include/jx_config.h \
	$(JANUX_DIR)/include/jx_uapi.h \
	$(JANUX_DIR)/include/jx_state.h \
	$(JANUX_DIR)/include/jx_internal.h \
	$(JANUX_DIR)/include/jx_vinput_proto.h \
	$(JANUX_DIR)/include/jx_vusb_proto.h

JANUX_SRCS := \
	$(JANUX_ENTRY) \
	$(JANUX_HDRS) \
	$(JANUX_DIR)/src/jx_arch.c \
	$(JANUX_DIR)/src/jx_base.c \
	$(JANUX_DIR)/src/jx_nix_cache.c \
	$(JANUX_DIR)/src/jx_dir_cache.c \
	$(JANUX_DIR)/src/jx_vinput.c \
	$(JANUX_DIR)/src/jx_vusb.c \
	$(JANUX_DIR)/src/jx_path.c \
	$(JANUX_DIR)/src/jx_net_tcp.c \
	$(JANUX_DIR)/src/jx_procfs.c \
	$(JANUX_DIR)/src/jx_mount.c \
	$(JANUX_DIR)/src/jx_overlay.c \
	$(JANUX_DIR)/src/jx_netlink.c \
	$(JANUX_DIR)/src/jx_cred.c \
	$(JANUX_DIR)/src/jx_sysv.c \
	$(JANUX_DIR)/src/jx_robust.c \
	$(JANUX_DIR)/src/jx_seccomp.c \
	$(JANUX_DIR)/src/jx_execmod.c \
	$(JANUX_DIR)/src/jx_binfmt.c \
	$(JANUX_DIR)/src/jx_elf.c \
	$(JANUX_DIR)/src/jx_dispatch_fs.c \
	$(JANUX_DIR)/src/jx_dispatch.c \
	$(JANUX_DIR)/src/jx_main.c

JANUX_ARCH_FLAGS := $(if $(filter aarch64 arm64,$(HOST_ARCH)),-mno-outline-atomics -mbranch-protection=none,)

JANUX_CFLAGS = -O2 -Wall -Wextra -fvisibility=hidden -ffreestanding -nostdlib \
	-fno-stack-protector -fno-asynchronous-unwind-tables -fPIE \
	-I$(JANUX_DIR)/include $(JANUX_ARCH_FLAGS) $(EXTRA_CFLAGS)

JANUX_LDFLAGS = -nostdlib -static-pie -Wl,--no-dynamic-linker

JANUX_ANDROID_FLAGS = -O2 -Wall -Wextra -DJANUX_ENABLE_TEST_HOOKS=0 -fvisibility=hidden \
	-ffreestanding -nostdlib -fno-stack-protector -fno-asynchronous-unwind-tables -fPIE \
	-I$(JANUX_DIR)/include -fno-sanitize=shadow-call-stack -mbranch-protection=none \
	-mno-outline-atomics -static-pie -Wl,--no-dynamic-linker -Wl,-z,max-page-size=16384
