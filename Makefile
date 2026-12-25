CC ?= gcc
AR ?= ar
HOST_ARCH := $(shell uname -m)
HOST_ZINK_ARCH_FLAGS := $(if $(filter aarch64 arm64,$(HOST_ARCH)),-mno-outline-atomics,)

include janux/janux.mk

ANDROID_SDK_ROOT ?= $(if $(ANDROID_HOME),$(ANDROID_HOME),$(shell ls -d /nix/store/*-androidsdk/libexec/android-sdk 2>/dev/null | head -n 1))
JAVA_HOME ?= $(shell ls -d /nix/store/*-openjdk-21*/bin/javac 2>/dev/null | grep -v 'minimal\|headless' | head -n 1 | sed 's|/bin/javac$$||')
NDK_DIR ?= $(shell ls -d $(ANDROID_SDK_ROOT)/ndk/* $(ANDROID_SDK_ROOT)/ndk-bundle 2>/dev/null | sort -V | tail -n 1)
NDK_BIN ?= $(NDK_DIR)/toolchains/llvm/prebuilt/linux-x86_64/bin
BUILD_TOOLS ?= $(shell ls -d $(ANDROID_SDK_ROOT)/build-tools/* 2>/dev/null | sort -V | tail -n 1)
ANDROID_JAR ?= $(shell ls -d $(ANDROID_SDK_ROOT)/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1)
KEYSTORE_PROPERTIES ?=
KEYSTORE ?=
KEY_ALIAS ?=
KEYSTORE_PASS ?=
KEY_PASS ?=
BUILD_TYPE ?= release
export KEYSTORE_PASS KEY_PASS

ifeq ($(filter $(BUILD_TYPE),release debug),)
$(error BUILD_TYPE must be 'release' or 'debug' (got '$(BUILD_TYPE)'))
endif

ifeq ($(BUILD_TYPE),release)
D8_MODE_FLAGS := --release
LIB_COMPRESS := deflate
ZIPALIGN_FLAGS := -f -p -z 4
else
D8_MODE_FLAGS := --debug
LIB_COMPRESS := store
ZIPALIGN_FLAGS := -f -p 4
endif

JNI_FLAGS = -O2 -Wall -Wextra -shared -fPIC -Wl,-z,max-page-size=16384
GUEST_SHIM_ANDROID_FLAGS = $(JNI_FLAGS) -nostdlib -fno-stack-protector -mno-outline-atomics -fno-sanitize=shadow-call-stack -mbranch-protection=none -Wl,--pack-dyn-relocs=none -Wl,--allow-shlib-undefined

WL_INC = -Iapp/jni/wayland -Iapp/jni/gpu
PA_INC = -Iapp/jni/audio
GP_INC = -Iapp/jni/gamepad -Ijanux/include

WLBRIDGE_CORE_SRCS = \
	app/jni/wayland/wl_log.c app/jni/wayland/wl_wire.c app/jni/wayland/wlbridge.c app/jni/wayland/wl_cb.c app/jni/wayland/wl_present.c \
	app/jni/wayland/wl_shell.c app/jni/wayland/wl_subsurface.c app/jni/wayland/wl_popup.c \
	app/jni/wayland/wl_seat.c app/jni/wayland/wl_pointer.c \
	app/jni/wayland/wl_cursor.c app/jni/wayland/wl_cursor_raster.c app/jni/wayland/wl_data.c \
	app/jni/wayland/wl_dispatch.c app/jni/wayland/wl_dispatch_surface.c app/jni/wayland/wl_dispatch_input.c \
	app/jni/wayland/wl_jni.c app/jni/wayland/wl_jni_input.c app/jni/wayland/wl_jni_data.c \
	app/jni/wayland/wl_wm_ipc.c
WLBRIDGE_GPU_SRCS = app/jni/gpu/wlgpu_vk.c app/jni/gpu/wlgpu_probe.c app/jni/gpu/wlgpu_sc.c app/jni/gpu/wlgpu_present.c app/jni/gpu/wlgpu_stream.c
WLBRIDGE_SRCS = $(WLBRIDGE_CORE_SRCS) $(WLBRIDGE_GPU_SRCS)
WLBRIDGE_HDRS = \
	app/jni/wayland/wl_log.h app/jni/wayland/wlbridge_priv.h app/jni/wayland/wl_types.h app/jni/wayland/wl_wire.h \
	app/jni/wayland/wl_shell.h app/jni/wayland/wl_seat.h \
	app/jni/wayland/oronix_wm_proto.h app/jni/wayland/wl_wm_ipc.h \
	app/jni/gpu/wlgpu.h app/jni/gpu/wlgpu_priv.h
PABRIDGE_SRCS = app/jni/audio/pabridge.c app/jni/audio/pa_proto.c app/jni/audio/pa_aaudio.c app/jni/audio/pa_dsp.c app/jni/audio/pa_cmd.c
PABRIDGE_HDRS = app/jni/audio/pabridge_priv.h
GPBRIDGE_SRCS = app/jni/gamepad/gpbridge.c
GPBRIDGE_HDRS = janux/include/jx_vinput_proto.h

# --- Host C test build caching (.o + -MMD -MP + build/libwlcore_host.a) ---
HOST_WL_CFLAGS = -O2 -Wall -Wextra -Wno-format-truncation -DWL_TEST_FAKE_SURFACE_CAST -MMD -MP -Iapp/test/stubs $(WL_INC)
HOST_WLGPU_SC_CFLAGS = -O2 -Wall -Wextra -DWLGPU_SC_HOST_TEST -MMD -MP -Iapp/test/stubs -Iapp/jni/gpu
HOST_WLGPU_VK_CFLAGS = -O2 -Wall -Wextra -DWLGPU_VK_HOST_TEST -MMD -MP -Iapp/test/stubs -Iapp/jni/gpu
HOST_PA_CFLAGS = -O2 -Wall -Wextra -DPABRIDGE_HOST_TEST -MMD -MP -Iapp/test/stubs $(PA_INC)
HOST_PTY_CFLAGS = -O2 -Wall -Wextra -DPTYBRIDGE_HOST_TEST -MMD -MP
HOST_GP_CFLAGS = -O2 -Wall -Wextra -DGPBRIDGE_HOST_TEST -MMD -MP $(GP_INC)
HOST_ZINK_CFLAGS = -O2 -Wall -Wextra -shared -fPIC -nostdlib -fno-stack-protector $(HOST_ZINK_ARCH_FLAGS) -Wl,--allow-shlib-undefined
HOST_VGBM_CFLAGS = $(HOST_ZINK_CFLAGS) -DVGBM_HOST_TEST -fno-builtin -Wl,-Bsymbolic-functions

WL_CORE_OBJS := $(patsubst app/jni/wayland/%.c,build/obj/host/wl/%.o,$(WLBRIDGE_CORE_SRCS))
WL_HARNESS_OBJ := build/obj/host/wl_test_harness.o
WL_TESTS := \
	wl_pointer_constraints_test \
	wl_glock_decouple_test \
	wl_input_gestures_test \
	wl_xdg_dialog_test \
	wl_hud_test \
	wl_clipboard_test \
	wl_primary_selection_test \
	wl_cursor_test \
	wl_external_display_test \
	wl_tablet_cursor_test \
	wl_stream_test \
	wl_log_test \
	wl_desktop_proto_test \
	wl_desktop_sink_test \
	wl_wm_ipc_test
WL_TEST_OBJS := $(patsubst %,build/obj/host/tests/%.o,$(WL_TESTS))
WL_TEST_BINS := $(patsubst %,build/%,$(WL_TESTS))

WLGPU_SC_HOST_OBJS := build/obj/host/gpu/wlgpu_sc.o build/obj/host/gpu/wlgpu_sc_test.o
WLGPU_VK_HOST_OBJS := build/obj/host/gpu/wlgpu_vk.o build/obj/host/gpu/wlgpu_probe.o build/obj/host/gpu/wlgpu_present.o build/obj/host/gpu/wlgpu_vk_mode_test.o
PA_HOST_SRCS := app/jni/audio/pa_aaudio.c app/jni/audio/pa_dsp.c app/jni/audio/pa_cmd.c app/jni/audio/pa_proto.c
PA_HOST_OBJS := $(patsubst app/jni/audio/%.c,build/obj/host/pa/%.o,$(PA_HOST_SRCS)) build/obj/host/pa/pabridge_latency_test.o
PTY_HOST_OBJS := build/obj/host/pty/ptybridge.o build/obj/host/pty/ptybridge_test.o
GP_HOST_OBJS := build/obj/host/gp/gpbridge.o build/obj/host/gp/gpbridge_test.o
ZINK_TEST_OBJ := build/obj/host/gpu/zinkkopper_test.o
VGBM_TEST_OBJ := build/obj/host/gpu/vgbm_test.o

JNI_TEST_BINS := $(WL_TEST_BINS) build/wlgpu_sc_test build/wlgpu_vk_mode_test build/zinkkopper_test build/vgbm_test build/pabridge_latency_test build/ptybridge_test build/gpbridge_test
HOST_ZINK_SO := build/host/libzinkkopper_host.so
HOST_VGBM_SO := build/host/libvgbm_host.so
HOST_MOCK_VK_SO := build/host/libmock_vk_test.so
HOST_MOCK_ICD_SO := build/host/libmock_icd_test.so
HOST_MOCK_DOWNSTREAM_SO := build/host/libmock_downstream_dlsym.so
HOST_MOCK_GBM_SO := build/host/libgbm_mock.so
HOST_MOCK_DRM_SO := build/host/libdrm_mock.so
HOST_MOCK_DTNEEDED_SO := build/host/libmock_dtneeded_ctor.so
HOST_DEPS := $(WL_CORE_OBJS:.o=.d) $(WL_HARNESS_OBJ:.o=.d) $(WL_TEST_OBJS:.o=.d) $(WLGPU_SC_HOST_OBJS:.o=.d) $(WLGPU_VK_HOST_OBJS:.o=.d) $(ZINK_TEST_OBJ:.o=.d) $(VGBM_TEST_OBJ:.o=.d) $(PA_HOST_OBJS:.o=.d) $(PTY_HOST_OBJS:.o=.d) $(GP_HOST_OBJS:.o=.d)

DESKTOP_SPI_SRCS := $(shell find app/java/today/honkai/oronix/desktop/spi -name '*.java' 2>/dev/null | sort)

.SECONDARY: $(WL_CORE_OBJS) $(WL_HARNESS_OBJ) $(WL_TEST_OBJS) $(WLGPU_SC_HOST_OBJS) $(WLGPU_VK_HOST_OBJS) $(ZINK_TEST_OBJ) $(VGBM_TEST_OBJ) $(PA_HOST_OBJS) $(PTY_HOST_OBJS) $(GP_HOST_OBJS)
.PHONY: all i18n janux desktop-spi-jar test test-janux test-jni test-java bench-janux android-bins apk keybridge-apk clean

all: janux

i18n: tools/I18nCompiler.java $(wildcard app/i18n/*/*.json)
	@mkdir -p build/gen build/i18n-assets
	"$(if $(JAVA_HOME),$(JAVA_HOME)/bin/java,java)" tools/I18nCompiler.java app/i18n build/gen build/i18n-assets

build/janux: $(JANUX_SRCS)
	@mkdir -p build
	$(CC) $(JANUX_CFLAGS) $(JANUX_LDFLAGS) -o $@ $(JANUX_ENTRY)
	@if readelf -r $@ | grep -qE 'R_(X86_64|AARCH64)_'; then echo "ERROR: relocations in $@"; exit 1; fi
	@if readelf -l $@ | grep -q 'INTERP'; then echo "ERROR: PT_INTERP in $@"; exit 1; fi
	@ls -lh $@

janux: build/janux

desktop-spi-jar: $(DESKTOP_SPI_SRCS)
	@if [ -z "$(DESKTOP_SPI_SRCS)" ]; then echo "ERROR: no SPI sources found under app/java/today/honkai/oronix/desktop/spi" >&2; exit 1; fi
	@JAVAC_BIN=""; \
	if [ -n "$(JAVA_HOME)" ] && [ -x "$(JAVA_HOME)/bin/javac" ]; then \
		JAVAC_BIN="$(JAVA_HOME)/bin/javac"; \
	elif command -v javac >/dev/null 2>&1; then \
		JAVAC_BIN="$$(command -v javac)"; \
	else \
		echo "ERROR: javac not found (set JAVA_HOME or install JDK 11+)" >&2; \
		exit 1; \
	fi; \
	rm -rf build/desktop-spi build/oronix-desktop-spi.jar && \
	mkdir -p build/desktop-spi/classes && \
	"$$JAVAC_BIN" --release 11 -Xlint:all,-serial -Werror -parameters \
		-d build/desktop-spi/classes $(DESKTOP_SPI_SRCS)
	@python3 -c 'import hashlib, os, sys, zipfile; \
		cls_dir, out_jar = sys.argv[1:3]; \
		files = sorted((os.path.relpath(os.path.join(r, n), cls_dir).replace(os.sep, "/"), os.path.join(r, n)) for r, _, ns in os.walk(cls_dir) for n in ns if n.endswith(".class")); \
		assert files, "ERROR: no compiled .class files for desktop-spi-jar"; \
		bad_src = [rel for rel, _ in files if not rel.startswith("today/honkai/oronix/desktop/spi/")]; \
		assert not bad_src, f"ERROR: non-SPI class in SPI jar: {bad_src}"; \
		zf = zipfile.ZipFile(out_jar, "w"); \
		mf = "Manifest-Version: 1.0\r\nOronix-Desktop-SPI-Version: 1\r\nCreated-By: Oronix-Makefile\r\n\r\n"; \
		zf.writestr(zipfile.ZipInfo("META-INF/MANIFEST.MF", (1980,1,1,0,0,0)), mf.encode("utf-8"), compress_type=zipfile.ZIP_DEFLATED, compresslevel=9); \
		[zf.writestr(zipfile.ZipInfo(rel, (1980,1,1,0,0,0)), open(full, "rb").read(), compress_type=zipfile.ZIP_DEFLATED, compresslevel=9) for rel, full in files]; \
		zf.close(); \
		zr = zipfile.ZipFile(out_jar, "r"); \
		cls_entries = [n for n in zr.namelist() if n.endswith(".class")]; \
		zr.close(); \
		bad = [n for n in cls_entries if not n.startswith("today/honkai/oronix/desktop/spi/")]; \
		assert not bad, f"ERROR: unexpected classes in {out_jar}: {bad}"; \
		raw = open(out_jar, "rb").read(); \
		sha = hashlib.sha256(raw).hexdigest(); \
		print(f"Desktop SPI JAR verified: {out_jar} ({len(raw)} bytes, {len(cls_entries)} classes, sha256={sha})")' \
		build/desktop-spi/classes build/oronix-desktop-spi.jar

# --- Cached host C test compilation rules ---
build/obj/host/wl/%.o: app/jni/wayland/%.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_WL_CFLAGS) -c $< -o $@

$(WL_HARNESS_OBJ): app/test/wl_test_harness.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_WL_CFLAGS) -c $< -o $@

build/libwlcore_host.a: $(WL_CORE_OBJS)
	@mkdir -p $(dir $@)
	@rm -f $@
	$(AR) rcs $@ $^

build/obj/host/tests/%.o: app/test/%.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_WL_CFLAGS) -c $< -o $@

$(WL_TEST_BINS): build/%: build/obj/host/tests/%.o $(WL_HARNESS_OBJ) build/libwlcore_host.a
	@mkdir -p $(dir $@)
	$(CC) $< $(WL_HARNESS_OBJ) build/libwlcore_host.a -pthread -o $@

build/obj/host/gpu/wlgpu_sc.o: app/jni/gpu/wlgpu_sc.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_WLGPU_SC_CFLAGS) -c $< -o $@

build/obj/host/gpu/wlgpu_sc_test.o: app/test/wlgpu_sc_test.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_WLGPU_SC_CFLAGS) -c $< -o $@

build/wlgpu_sc_test: $(WLGPU_SC_HOST_OBJS)
	@mkdir -p $(dir $@)
	$(CC) $^ -pthread -o $@

build/obj/host/gpu/wlgpu_vk.o: app/jni/gpu/wlgpu_vk.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_WLGPU_VK_CFLAGS) -c $< -o $@

build/obj/host/gpu/wlgpu_probe.o: app/jni/gpu/wlgpu_probe.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_WLGPU_VK_CFLAGS) -c $< -o $@

build/obj/host/gpu/wlgpu_present.o: app/jni/gpu/wlgpu_present.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_WLGPU_VK_CFLAGS) -c $< -o $@

build/obj/host/gpu/wlgpu_vk_mode_test.o: app/test/wlgpu_vk_mode_test.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_WLGPU_VK_CFLAGS) -c $< -o $@

$(HOST_MOCK_VK_SO): app/test/wlgpu_vk_mode_test.c
	@mkdir -p $(dir $@)
	$(CC) -O2 -Wall -Wextra -DMOCK_VK_SO -shared -fPIC -Wl,-z,max-page-size=16384 -Iapp/test/stubs -Iapp/jni/gpu $< -o $@

build/wlgpu_vk_mode_test: $(WLGPU_VK_HOST_OBJS) $(HOST_MOCK_VK_SO)
	@mkdir -p $(dir $@)
	$(CC) $(WLGPU_VK_HOST_OBJS) -rdynamic -ldl -pthread -o $@

build/obj/host/gpu/zinkkopper_test.o: app/test/zinkkopper_test.c
	@mkdir -p $(dir $@)
	$(CC) -O2 -Wall -Wextra -MMD -MP -c $< -o $@

$(HOST_MOCK_ICD_SO): app/test/zinkkopper_test.c
	@mkdir -p $(dir $@)
	$(CC) -O2 -Wall -Wextra -DMOCK_ICD_SO -shared -fPIC $< -o $@

$(HOST_MOCK_DOWNSTREAM_SO): app/test/zinkkopper_test.c
	@mkdir -p $(dir $@)
	$(CC) -O2 -Wall -Wextra -DMOCK_DOWNSTREAM_SO -shared -fPIC $< -o $@

build/zinkkopper_test: $(ZINK_TEST_OBJ) $(HOST_ZINK_SO) $(HOST_MOCK_ICD_SO) $(HOST_MOCK_DOWNSTREAM_SO)
	@mkdir -p $(dir $@)
	$(CC) $(ZINK_TEST_OBJ) -rdynamic -ldl -o $@

build/obj/host/gpu/vgbm_test.o: app/test/vgbm_test.c
	@mkdir -p $(dir $@)
	$(CC) -O2 -Wall -Wextra -MMD -MP -c $< -o $@

$(HOST_MOCK_GBM_SO): app/test/vgbm_test.c
	@mkdir -p $(dir $@)
	$(CC) -O2 -Wall -Wextra -DMOCK_GBM_SO -shared -fPIC -Wl,-Bsymbolic-functions $< -o $@

$(HOST_MOCK_DRM_SO): app/test/vgbm_test.c
	@mkdir -p $(dir $@)
	$(CC) -O2 -Wall -Wextra -DMOCK_DRM_SO -shared -fPIC $< -o $@

$(HOST_MOCK_DTNEEDED_SO): app/test/vgbm_test.c
	@mkdir -p $(dir $@)
	$(CC) -O2 -Wall -Wextra -DMOCK_DTNEEDED_CTOR_SO -shared -fPIC -Wl,-soname,libmock_dtneeded_ctor.so $< -o $@

build/vgbm_test: $(VGBM_TEST_OBJ) $(HOST_VGBM_SO) $(HOST_ZINK_SO) $(HOST_MOCK_ICD_SO) $(HOST_MOCK_GBM_SO) $(HOST_MOCK_DRM_SO) $(HOST_MOCK_DTNEEDED_SO)
	@mkdir -p $(dir $@)
	$(CC) $(VGBM_TEST_OBJ) -Wl,--no-as-needed $(HOST_MOCK_DTNEEDED_SO) -Wl,-rpath,'$$ORIGIN/host:./build/host' -rdynamic -ldl -o $@

build/obj/host/pa/%.o: app/jni/audio/%.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_PA_CFLAGS) -c $< -o $@

build/obj/host/pa/pabridge_latency_test.o: app/test/pabridge_latency_test.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_PA_CFLAGS) -c $< -o $@

build/pabridge_latency_test: $(PA_HOST_OBJS)
	@mkdir -p $(dir $@)
	$(CC) $^ -pthread -o $@

build/obj/host/pty/ptybridge.o: app/jni/pty/ptybridge.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_PTY_CFLAGS) -c $< -o $@

build/obj/host/pty/ptybridge_test.o: app/test/ptybridge_test.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_PTY_CFLAGS) -c $< -o $@

build/ptybridge_test: $(PTY_HOST_OBJS)
	@mkdir -p $(dir $@)
	$(CC) $^ -o $@

build/obj/host/gp/gpbridge.o: app/jni/gamepad/gpbridge.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_GP_CFLAGS) -c $< -o $@

build/obj/host/gp/gpbridge_test.o: app/test/gpbridge_test.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_GP_CFLAGS) -c $< -o $@

build/gpbridge_test: $(GP_HOST_OBJS)
	@mkdir -p $(dir $@)
	$(CC) $^ -pthread -o $@

$(HOST_ZINK_SO): app/jni/gpu/zinkkopper.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_ZINK_CFLAGS) $< -o $@
	@if readelf -d $@ | grep -q '(NEEDED)'; then \
		echo "ERROR: DT_NEEDED in $@"; readelf -d $@; exit 1; \
	fi
	@if readelf -d $@ | grep -qiE 'ANDROID_REL|\(RELR(SZ|ENT)?\)|0x0*6fffe00[0-3]|0x0*600000(0f|10|11|12)\b' || \
	    readelf -S $@ | grep -qE '\b(ANDROID_REL|ANDROID_RELR|RELR)\b|\.relr\.'; then \
		echo "ERROR: unsupported Android/RELR dynamic relocations in $@"; readelf -d -S $@; exit 1; \
	fi

$(HOST_VGBM_SO): app/jni/gpu/vgbm.c
	@mkdir -p $(dir $@)
	$(CC) $(HOST_VGBM_CFLAGS) $< -o $@
	@if readelf -d $@ | grep -q '(NEEDED)'; then \
		echo "ERROR: DT_NEEDED in $@"; readelf -d $@; exit 1; \
	fi
	@if readelf -d $@ | grep -qiE 'ANDROID_REL|\(RELR(SZ|ENT)?\)|0x0*6fffe00[0-3]|0x0*600000(0f|10|11|12)\b' || \
	    readelf -S $@ | grep -qE '\b(ANDROID_REL|ANDROID_RELR|RELR)\b|\.relr\.'; then \
		echo "ERROR: unsupported Android/RELR dynamic relocations in $@"; readelf -d -S $@; exit 1; \
	fi
	@python3 -c 'import subprocess, sys; p = sys.argv[1]; \
		syms = {w[7].split("@")[0]: w[6] for l in subprocess.check_output(["readelf", "--dyn-syms", "-W", p], text=True).splitlines() for w in [l.split()] if len(w) >= 8 and w[0].endswith(":")}; \
		bad = [(w[2], w[4].split("@")[0], syms.get(w[4].split("@")[0], "UND")) for l in subprocess.check_output(["readelf", "-r", "-W", p], text=True).splitlines() if ("JUMP_SLOT" in l or "GLOB_DAT" in l) for w in [l.split()] if len(w) >= 5 and syms.get(w[4].split("@")[0], "UND") != "UND"]; \
		assert not bad, f"internal JUMP_SLOT/GLOB_DAT in {p}: {bad}"' $@

-include $(HOST_DEPS)

test-janux: janux
	CC="$(CC)" JANUX_BIN=./build/janux ./janux/test/run.sh

bench-janux: janux
	CC="$(CC)" JANUX_BIN=./build/janux ./janux/test/run.sh --bench

test-jni: $(JNI_TEST_BINS) $(HOST_ZINK_SO) $(HOST_VGBM_SO) $(HOST_MOCK_VK_SO) $(HOST_MOCK_ICD_SO) $(HOST_MOCK_DOWNSTREAM_SO) $(HOST_MOCK_GBM_SO) $(HOST_MOCK_DRM_SO) $(HOST_MOCK_DTNEEDED_SO)
	@set -e; for t in $(JNI_TEST_BINS); do \
		echo "=== $$t ==="; \
		./"$$t"; \
	done

test-java:
	./tools/check-arch.sh
	@if [ "$(SKIP_JAVA_TESTS)" = "1" ]; then \
		echo "Skipping Java tests (SKIP_JAVA_TESTS=1)"; \
	else \
		JAVAC_BIN=""; JAVA_BIN=""; \
		if [ -n "$(JAVA_HOME)" ] && [ -x "$(JAVA_HOME)/bin/javac" ] && [ -x "$(JAVA_HOME)/bin/java" ]; then \
			JAVAC_BIN="$(JAVA_HOME)/bin/javac"; \
			JAVA_BIN="$(JAVA_HOME)/bin/java"; \
		elif command -v javac >/dev/null 2>&1 && command -v java >/dev/null 2>&1; then \
			JAVAC_BIN="$$(command -v javac)"; \
			JAVA_BIN="$$(command -v java)"; \
		else \
			echo "ERROR: javac/java not found (set JAVA_HOME, install JDK, or pass SKIP_JAVA_TESTS=1)" >&2; \
			exit 1; \
		fi; \
		mkdir -p build/gen build/i18n-assets && \
		"$$JAVA_BIN" tools/I18nCompiler.java app/i18n build/gen build/i18n-assets && \
		rm -rf build/test-classes && mkdir -p build/test-classes && \
		"$$JAVAC_BIN" --release 11 -Xlint:deprecation -d build/test-classes \
			build/gen/today/honkai/oronix/S.java \
			app/java/today/honkai/oronix/I18n.java \
			app/java/today/honkai/oronix/core/GithubMirrorPolicy.java \
			app/java/today/honkai/oronix/core/GuestConfigLogic.java \
			app/java/today/honkai/oronix/core/JsonStream.java \
			app/java/today/honkai/oronix/core/MirrorLogic.java \
			app/java/today/honkai/oronix/core/NixCommonLogic.java \
			app/java/today/honkai/oronix/core/TarGzLogic.java \
			app/java/today/honkai/oronix/distro/AppCompatLogic.java \
			app/java/today/honkai/oronix/distro/DesktopEntryLogic.java \
			app/java/today/honkai/oronix/store/NixStoreLogic.java \
			app/java/today/honkai/oronix/store/StoreFeaturedLogic.java \
			app/java/today/honkai/oronix/template/BuiltinTemplates.java \
			app/java/today/honkai/oronix/template/ConfigBundleLogic.java \
			app/java/today/honkai/oronix/template/TemplateLogic.java \
			app/java/today/honkai/oronix/template/TemplateSourceLogic.java \
			app/java/today/honkai/oronix/gpu/TurnipLogic.java \
			app/java/today/honkai/oronix/platform/AudioFocusLogic.java \
			app/java/today/honkai/oronix/platform/CastAtlasLogic.java \
			app/java/today/honkai/oronix/platform/CastProtocolLogic.java \
			app/java/today/honkai/oronix/platform/CastWebLogic.java \
			app/java/today/honkai/oronix/platform/DiagnosticsLogic.java \
			app/java/today/honkai/oronix/platform/ReliabilityLogic.java \
			app/java/today/honkai/oronix/portal/DbusCodec.java \
			app/java/today/honkai/oronix/portal/DocumentsLogic.java \
			app/java/today/honkai/oronix/portal/PortalFileChooserLogic.java \
			app/java/today/honkai/oronix/x11/ClipboardLogic.java \
			app/java/today/honkai/oronix/x11/DndLogic.java \
			app/java/today/honkai/oronix/x11/X11WireCodec.java \
			app/java/today/honkai/oronix/x11/XdndClientSession.java \
			app/java/today/honkai/oronix/input/GamepadLogic.java \
			app/java/today/honkai/oronix/input/GraphicsTabletLogic.java \
			app/java/today/honkai/oronix/input/ImePolicyLogic.java \
			app/java/today/honkai/oronix/input/KeyBridgeLogic.java \
			app/java/today/honkai/oronix/input/KeybindingLogic.java \
			app/java/today/honkai/oronix/input/ModifierRailLogic.java \
			app/java/today/honkai/oronix/input/TrackpadLogic.java \
			app/java/today/honkai/oronix/input/WaylandInputLogic.java \
			app/java/today/honkai/oronix/display/ExternalDisplayLogic.java \
			app/java/today/honkai/oronix/display/HudLogic.java \
			app/java/today/honkai/oronix/display/SurfaceSinkArbiterLogic.java \
			app/java/today/honkai/oronix/display/ViewportLayoutLogic.java \
			app/java/today/honkai/oronix/display/WindowTaskMatcher.java \
			app/java/today/honkai/oronix/desktop/spi/DesktopSpiVersion.java \
			app/java/today/honkai/oronix/desktop/spi/DesktopPluginDescriptor.java \
			app/java/today/honkai/oronix/desktop/spi/DesktopHostInfo.java \
			app/java/today/honkai/oronix/desktop/spi/DesktopPluginFactory.java \
			app/java/today/honkai/oronix/desktop/spi/DesktopWindowMeta.java \
			app/java/today/honkai/oronix/desktop/spi/DesktopAppEntry.java \
			app/java/today/honkai/oronix/desktop/spi/DesktopLayerSpec.java \
			app/java/today/honkai/oronix/desktop/spi/DesktopFrameOut.java \
			app/java/today/honkai/oronix/desktop/spi/DesktopSession.java \
			app/java/today/honkai/oronix/desktop/spi/DesktopHost.java \
			app/java/today/honkai/oronix/desktop/DesktopPluginLogic.java \
			app/java/today/honkai/oronix/desktop/DesktopSpiLogic.java \
			app/java/today/honkai/oronix/desktop/GuardedDesktopSession.java \
			app/test/today/honkai/oronix/I18nTest.java \
			app/test/today/honkai/oronix/core/GithubMirrorPolicyTest.java \
			app/test/today/honkai/oronix/core/GuestConfigLogicTest.java \
			app/test/today/honkai/oronix/core/MirrorLogicTest.java \
			app/test/today/honkai/oronix/core/NixCommonLogicTest.java \
			app/test/today/honkai/oronix/core/TarGzLogicTest.java \
			app/test/today/honkai/oronix/distro/AppCompatLogicTest.java \
			app/test/today/honkai/oronix/distro/DesktopEntryLogicTest.java \
			app/test/today/honkai/oronix/store/NixStoreLogicTest.java \
			app/test/today/honkai/oronix/store/StoreFeaturedLogicTest.java \
			app/test/today/honkai/oronix/template/ConfigBundleLogicTest.java \
			app/test/today/honkai/oronix/template/TemplateLogicTest.java \
			app/test/today/honkai/oronix/template/TemplateSourceLogicTest.java \
			app/test/today/honkai/oronix/gpu/TurnipLogicTest.java \
			app/test/today/honkai/oronix/platform/AudioFocusLogicTest.java \
			app/test/today/honkai/oronix/platform/CastAtlasLogicTest.java \
			app/test/today/honkai/oronix/platform/CastProtocolLogicTest.java \
			app/test/today/honkai/oronix/platform/CastWebLogicTest.java \
			app/test/today/honkai/oronix/platform/DiagnosticsLogicTest.java \
			app/test/today/honkai/oronix/platform/ReliabilityLogicTest.java \
			app/test/today/honkai/oronix/portal/DbusCodecTest.java \
			app/test/today/honkai/oronix/portal/DocumentsLogicTest.java \
			app/test/today/honkai/oronix/portal/PortalFileChooserLogicTest.java \
			app/test/today/honkai/oronix/x11/ClipboardLogicTest.java \
			app/test/today/honkai/oronix/x11/DndLogicTest.java \
			app/test/today/honkai/oronix/x11/X11WireCodecTest.java \
			app/test/today/honkai/oronix/input/GamepadLogicTest.java \
			app/test/today/honkai/oronix/input/GraphicsTabletLogicTest.java \
			app/test/today/honkai/oronix/input/ImePolicyLogicTest.java \
			app/test/today/honkai/oronix/input/KeyBridgeLogicTest.java \
			app/test/today/honkai/oronix/input/KeybindingLogicTest.java \
			app/test/today/honkai/oronix/input/ModifierRailLogicTest.java \
			app/test/today/honkai/oronix/input/TrackpadLogicTest.java \
			app/test/today/honkai/oronix/input/WaylandInputLogicTest.java \
			app/test/today/honkai/oronix/display/ExternalDisplayLogicTest.java \
			app/test/today/honkai/oronix/display/HudLogicTest.java \
			app/test/today/honkai/oronix/display/SurfaceSinkArbiterLogicTest.java \
			app/test/today/honkai/oronix/display/ViewportLayoutLogicTest.java \
			app/test/today/honkai/oronix/display/WindowTaskMatcherTest.java \
			app/test/today/honkai/oronix/desktop/spi/DesktopSpiContractTest.java \
			app/test/today/honkai/oronix/desktop/DesktopPluginLogicTest.java \
			app/test/today/honkai/oronix/desktop/DesktopSpiLogicTest.java && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.I18nTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.core.GithubMirrorPolicyTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.core.GuestConfigLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.core.MirrorLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.core.NixCommonLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.core.TarGzLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.distro.AppCompatLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.distro.DesktopEntryLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.store.NixStoreLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.store.StoreFeaturedLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.template.ConfigBundleLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.template.TemplateLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.template.TemplateSourceLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.gpu.TurnipLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.platform.AudioFocusLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.platform.CastAtlasLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.platform.CastProtocolLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.platform.CastWebLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.platform.DiagnosticsLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.platform.ReliabilityLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.portal.DbusCodecTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.portal.DocumentsLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.portal.PortalFileChooserLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.x11.ClipboardLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.x11.DndLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.x11.X11WireCodecTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.input.GamepadLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.input.GraphicsTabletLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.input.ImePolicyLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.input.KeyBridgeLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.input.KeybindingLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.input.ModifierRailLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.input.TrackpadLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.input.WaylandInputLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.display.ExternalDisplayLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.display.HudLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.display.SurfaceSinkArbiterLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.display.ViewportLayoutLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.display.WindowTaskMatcherTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.desktop.spi.DesktopSpiContractTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.desktop.DesktopPluginLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.desktop.DesktopSpiLogicTest; \
	fi

test:
	$(MAKE) test-janux
	$(MAKE) test-jni
	$(MAKE) test-java

android-bins: $(JANUX_SRCS) app/jni/pty/ptybridge.c $(PABRIDGE_SRCS) $(PABRIDGE_HDRS) $(WLBRIDGE_SRCS) $(WLBRIDGE_HDRS) $(GPBRIDGE_SRCS) $(GPBRIDGE_HDRS) app/jni/gpu/hwstub.c app/jni/gpu/zinkkopper.c app/jni/gpu/vgbm.c
	@rm -rf build/jni/x86_64
	@mkdir -p build/jni/arm64-v8a
	@rm -f build/jni/arm64-v8a/*.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JANUX_ANDROID_FLAGS) \
		$(JANUX_ENTRY) -o build/jni/arm64-v8a/libjanux.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) app/jni/pty/ptybridge.c -o build/jni/arm64-v8a/libptybridge.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) $(PA_INC) $(PABRIDGE_SRCS) -laaudio -llog -ldl -o build/jni/arm64-v8a/libpabridge.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) $(WL_INC) $(WLBRIDGE_SRCS) -landroid -llog -ldl -o build/jni/arm64-v8a/libwlbridge.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) $(GP_INC) $(GPBRIDGE_SRCS) -llog -o build/jni/arm64-v8a/libgpbridge.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(GUEST_SHIM_ANDROID_FLAGS) -Wl,-soname,libzinkkopper.so app/jni/gpu/zinkkopper.c -o build/jni/arm64-v8a/libzinkkopper.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(GUEST_SHIM_ANDROID_FLAGS) -fno-builtin -Wl,-Bsymbolic-functions -Wl,-soname,libvgbm.so app/jni/gpu/vgbm.c -o build/jni/arm64-v8a/libvgbm.so
	@rm -f build/jni/arm64-v8a/libhardware.so build/jni/arm64-v8a/libvulkan_freedreno.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) -Wl,-soname,libhardware.so app/jni/gpu/hwstub.c -o build/jni/arm64-v8a/libhardware.so
ifeq ($(BUILD_TYPE),release)
	"$(NDK_BIN)/llvm-strip" --strip-all build/jni/arm64-v8a/libjanux.so
	"$(NDK_BIN)/llvm-strip" --strip-unneeded \
		build/jni/arm64-v8a/libptybridge.so \
		build/jni/arm64-v8a/libpabridge.so \
		build/jni/arm64-v8a/libwlbridge.so \
		build/jni/arm64-v8a/libgpbridge.so \
		build/jni/arm64-v8a/libzinkkopper.so \
		build/jni/arm64-v8a/libvgbm.so \
		build/jni/arm64-v8a/libhardware.so
endif
	@if readelf -r build/jni/arm64-v8a/libjanux.so | grep -q 'R_AARCH64_'; then echo "ERROR: arm64 relocs"; exit 1; fi
	@if readelf -l build/jni/arm64-v8a/libjanux.so | grep -q 'INTERP'; then echo "ERROR: arm64 INTERP"; exit 1; fi
	@for so in build/jni/arm64-v8a/libzinkkopper.so build/jni/arm64-v8a/libvgbm.so; do \
		if readelf -d "$$so" | grep -q '(NEEDED)'; then echo "ERROR: DT_NEEDED in $$so"; readelf -d "$$so"; exit 1; fi; \
		if readelf -d "$$so" | grep -qiE 'ANDROID_REL|\(RELR(SZ|ENT)?\)|0x0*6fffe00[0-3]|0x0*600000(0f|10|11|12)\b' || \
		   readelf -S "$$so" | grep -qE '\b(ANDROID_REL|ANDROID_RELR|RELR)\b|\.relr\.'; then \
			echo "ERROR: unsupported Android/RELR dynamic relocations in $$so"; readelf -d -S "$$so"; exit 1; \
		fi; \
		python3 -c 'import subprocess, sys; p = sys.argv[1]; \
			loads = [l.split()[-1] for l in subprocess.check_output(["readelf", "-l", "-W", p], text=True).splitlines() if l.lstrip().startswith("LOAD")]; \
			assert loads and all(int(a, 16) >= 0x4000 for a in loads), f"PT_LOAD not 16KB aligned in {p}: {loads}"' "$$so"; \
	done
	@python3 -c 'import subprocess, sys; p = sys.argv[1]; \
		syms = {w[7].split("@")[0]: w[6] for l in subprocess.check_output(["readelf", "--dyn-syms", "-W", p], text=True).splitlines() for w in [l.split()] if len(w) >= 8 and w[0].endswith(":")}; \
		bad = [(w[2], w[4].split("@")[0], syms.get(w[4].split("@")[0], "UND")) for l in subprocess.check_output(["readelf", "-r", "-W", p], text=True).splitlines() if ("JUMP_SLOT" in l or "GLOB_DAT" in l) for w in [l.split()] if len(w) >= 5 and syms.get(w[4].split("@")[0], "UND") != "UND"]; \
		assert not bad, f"internal JUMP_SLOT/GLOB_DAT in {p}: {bad}"' build/jni/arm64-v8a/libvgbm.so
	@if readelf -d build/jni/arm64-v8a/libwlbridge.so | grep -qiE 'libEGL|libGLES|libvulkan'; then echo "ERROR: static EGL/GLES/Vulkan DT_NEEDED in libwlbridge.so"; readelf -d build/jni/arm64-v8a/libwlbridge.so; exit 1; fi
	@ls -lh build/jni/arm64-v8a/*.so

apk: android-bins
	@rm -rf build/pkg/lib build/classes build/dex build/gen build/i18n-assets build/res.zip build/base.apk build/aligned.apk
	@mkdir -p build/classes build/dex build/gen build/i18n-assets build/pkg/lib/arm64-v8a
	"$(JAVA_HOME)/bin/java" tools/I18nCompiler.java app/i18n build/gen build/i18n-assets
	cp build/jni/arm64-v8a/*.so build/pkg/lib/arm64-v8a/
	"$(BUILD_TOOLS)/aapt2" compile --dir app/res -o build/res.zip
	"$(BUILD_TOOLS)/aapt2" link -o build/base.apk -I "$(ANDROID_JAR)" \
		--manifest app/AndroidManifest.xml -A app/assets -A build/i18n-assets --java build/gen build/res.zip
	PATH="$(JAVA_HOME)/bin:$$PATH" javac --release 11 -Xlint:deprecation \
		-classpath "$(ANDROID_JAR)" -d build/classes \
		$$(find app/java -name '*.java' | sort) build/gen/today/honkai/oronix/R.java build/gen/today/honkai/oronix/S.java
	@rm -f build/classes/today/honkai/oronix/S.class
	PATH="$(JAVA_HOME)/bin:$$PATH" "$(BUILD_TOOLS)/d8" $(D8_MODE_FLAGS) --min-api 29 \
		--lib "$(ANDROID_JAR)" --output build/dex $$(find build/classes -name '*.class' | sort)
	python3 -c 'import os, sys, zipfile; \
		base, dex, libdir, mode = sys.argv[1:5]; \
		lib_ct = zipfile.ZIP_DEFLATED if mode == "deflate" else zipfile.ZIP_STORED; \
		tmp = base + ".tmp"; \
		zin = zipfile.ZipFile(base, "r"); \
		zout = zipfile.ZipFile(tmp, "w"); \
		[zout.writestr(zipfile.ZipInfo(i.filename, (1980,1,1,0,0,0)), zin.read(i.filename), compress_type=i.compress_type, compresslevel=(9 if i.compress_type == zipfile.ZIP_DEFLATED else None)) for i in zin.infolist() if i.filename != "classes.dex" and not i.filename.startswith("lib/")]; \
		zout.writestr(zipfile.ZipInfo("classes.dex", (1980,1,1,0,0,0)), open(dex, "rb").read(), compress_type=zipfile.ZIP_DEFLATED, compresslevel=9); \
		[zout.writestr(zipfile.ZipInfo("lib/arm64-v8a/" + f, (1980,1,1,0,0,0)), open(os.path.join(libdir, f), "rb").read(), compress_type=lib_ct, compresslevel=(9 if lib_ct == zipfile.ZIP_DEFLATED else None)) for f in sorted(os.listdir(libdir)) if os.path.isfile(os.path.join(libdir, f))]; \
		zin.close(); zout.close(); os.replace(tmp, base)' \
		build/base.apk build/dex/classes.dex build/pkg/lib/arm64-v8a "$(LIB_COMPRESS)"
	"$(BUILD_TOOLS)/zipalign" $(ZIPALIGN_FLAGS) build/base.apk build/aligned.apk
	@KEYSTORE_PROPERTIES="$(KEYSTORE_PROPERTIES)" \
	KEYSTORE="$(KEYSTORE)" \
	KEY_ALIAS="$(KEY_ALIAS)" \
	JAVA_HOME="$(JAVA_HOME)" \
	BUILD_TOOLS="$(BUILD_TOOLS)" \
		./tools/sign-apk.sh build/aligned.apk build/oronix.apk
	@set -e; \
	perms="$$("$(BUILD_TOOLS)/aapt2" dump permissions build/oronix.apk)"; \
	manifest="$$("$(BUILD_TOOLS)/aapt2" dump xmltree build/oronix.apk --file AndroidManifest.xml)"; \
	if printf '%s\n' "$$perms" | grep -q 'BIND_ACCESSIBILITY_SERVICE' || \
	   printf '%s\n' "$$manifest" | grep -qE 'BIND_ACCESSIBILITY_SERVICE|AccessibilityService'; then \
		echo "ERROR: build/oronix.apk must not contain BIND_ACCESSIBILITY_SERVICE or AccessibilityService"; exit 1; \
	fi
	@ls -lh build/oronix.apk

keybridge-apk:
	@rm -rf build/keybridge build/oronix-keybridge.apk
	@mkdir -p build/keybridge/classes build/keybridge/dex build/keybridge/gen
	"$(BUILD_TOOLS)/aapt2" compile --dir keybridge/res -o build/keybridge/res.zip
	"$(BUILD_TOOLS)/aapt2" link -o build/keybridge/base.apk -I "$(ANDROID_JAR)" \
		--manifest keybridge/AndroidManifest.xml --java build/keybridge/gen build/keybridge/res.zip
	PATH="$(JAVA_HOME)/bin:$$PATH" javac --release 11 -Xlint:deprecation \
		-classpath "$(ANDROID_JAR)" -d build/keybridge/classes \
		app/java/today/honkai/oronix/core/CompanionPackageVerifier.java \
		app/java/today/honkai/oronix/input/KeyBridgeLogic.java \
		app/java/today/honkai/oronix/input/KeyBridgeVerifier.java \
		app/java/today/honkai/oronix/input/KeyBridgeProtocol.java \
		$$(find keybridge/java -name '*.java' | sort) \
		build/keybridge/gen/today/honkai/oronix/keybridge/R.java
	@rm -f build/keybridge/classes/today/honkai/oronix/keybridge/R.class build/keybridge/classes/today/honkai/oronix/keybridge/R\$$*.class
	PATH="$(JAVA_HOME)/bin:$$PATH" "$(BUILD_TOOLS)/d8" $(D8_MODE_FLAGS) --min-api 29 \
		--lib "$(ANDROID_JAR)" --output build/keybridge/dex $$(find build/keybridge/classes -name '*.class' | sort)
	python3 -c 'import os, sys, zipfile; \
		base, dex = sys.argv[1:3]; \
		tmp = base + ".tmp"; \
		zin = zipfile.ZipFile(base, "r"); \
		zout = zipfile.ZipFile(tmp, "w"); \
		[zout.writestr(zipfile.ZipInfo(i.filename, (1980,1,1,0,0,0)), zin.read(i.filename), compress_type=i.compress_type, compresslevel=(9 if i.compress_type == zipfile.ZIP_DEFLATED else None)) for i in zin.infolist() if i.filename != "classes.dex" and not i.filename.startswith("lib/")]; \
		zout.writestr(zipfile.ZipInfo("classes.dex", (1980,1,1,0,0,0)), open(dex, "rb").read(), compress_type=zipfile.ZIP_DEFLATED, compresslevel=9); \
		zin.close(); zout.close(); os.replace(tmp, base)' \
		build/keybridge/base.apk build/keybridge/dex/classes.dex
	"$(BUILD_TOOLS)/zipalign" $(ZIPALIGN_FLAGS) build/keybridge/base.apk build/keybridge/aligned.apk
	@KEYSTORE_PROPERTIES="$(KEYSTORE_PROPERTIES)" \
	KEYSTORE="$(KEYSTORE)" \
	KEY_ALIAS="$(KEY_ALIAS)" \
	JAVA_HOME="$(JAVA_HOME)" \
	BUILD_TOOLS="$(BUILD_TOOLS)" \
		./tools/sign-apk.sh build/keybridge/aligned.apk build/oronix-keybridge.apk
	@set -e; \
	perms="$$("$(BUILD_TOOLS)/aapt2" dump permissions build/oronix-keybridge.apk)"; \
	if printf '%s\n' "$$perms" | grep -q 'uses-permission'; then \
		echo "ERROR: build/oronix-keybridge.apk must declare ZERO uses-permission"; \
		printf '%s\n' "$$perms"; exit 1; \
	fi; \
	a11y_xml="$$("$(BUILD_TOOLS)/aapt2" dump xmltree build/oronix-keybridge.apk --file res/xml/key_bridge_accessibility.xml)"; \
	if ! printf '%s\n' "$$a11y_xml" | grep -qE 'canRetrieveWindowContent.*=false'; then \
		echo "ERROR: build/oronix-keybridge.apk must have canRetrieveWindowContent=false"; \
		printf '%s\n' "$$a11y_xml"; exit 1; \
	fi; \
	if ! printf '%s\n' "$$a11y_xml" | grep -qE 'canRequestFilterKeyEvents.*=true'; then \
		echo "ERROR: build/oronix-keybridge.apk must have canRequestFilterKeyEvents=true"; \
		printf '%s\n' "$$a11y_xml"; exit 1; \
	fi
	@python3 -c 'import os, sys, zipfile; \
		p = sys.argv[1]; \
		sz = os.path.getsize(p); \
		z = zipfile.ZipFile(p, "r"); \
		libs = [n for n in z.namelist() if n.startswith("lib/")]; \
		dex_names = [n for n in z.namelist() if n.startswith("classes") and n.endswith(".dex")]; \
		kb_refs = [n for n in dex_names if b"KeybindingLogic" in z.read(n)]; \
		z.close(); \
		assert not libs, f"ERROR: unexpected lib/ entries in {p}: {libs}"; \
		assert dex_names, f"ERROR: missing classes*.dex in {p}"; \
		assert not kb_refs, f"ERROR: dangling KeybindingLogic reference in {p}: {kb_refs}"; \
		print(f"KeyBridge APK verified: {sz} bytes, 0 lib/ entries, 0 KeybindingLogic DEX refs")' \
		build/oronix-keybridge.apk
	@ls -lh build/oronix-keybridge.apk

clean:
	rm -rf build
