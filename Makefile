CC ?= gcc
AR ?= ar
HOST_ARCH := $(shell uname -m)
HOST_ZINK_ARCH_FLAGS := $(if $(filter aarch64 arm64,$(HOST_ARCH)),-mno-outline-atomics,)

include lkernel/lkernel.mk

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
export KEYSTORE_PASS KEY_PASS

JNI_FLAGS = -O2 -Wall -Wextra -shared -fPIC -Wl,-z,max-page-size=16384

WL_INC = -Iapp/jni/wayland -Iapp/jni/gpu
PA_INC = -Iapp/jni/audio
GP_INC = -Iapp/jni/gamepad -Ilkernel/include

WLBRIDGE_CORE_SRCS = \
	app/jni/wayland/wl_wire.c app/jni/wayland/wlbridge.c app/jni/wayland/wl_cb.c app/jni/wayland/wl_present.c \
	app/jni/wayland/wl_shell.c app/jni/wayland/wl_subsurface.c app/jni/wayland/wl_popup.c \
	app/jni/wayland/wl_seat.c app/jni/wayland/wl_pointer.c \
	app/jni/wayland/wl_cursor.c app/jni/wayland/wl_cursor_raster.c app/jni/wayland/wl_data.c \
	app/jni/wayland/wl_dispatch.c app/jni/wayland/wl_dispatch_surface.c app/jni/wayland/wl_dispatch_input.c \
	app/jni/wayland/wl_jni.c app/jni/wayland/wl_jni_input.c app/jni/wayland/wl_jni_data.c
WLBRIDGE_GPU_SRCS = app/jni/gpu/wlgpu_vk.c app/jni/gpu/wlgpu_sc.c app/jni/gpu/wlgpu_present.c
WLBRIDGE_SRCS = $(WLBRIDGE_CORE_SRCS) $(WLBRIDGE_GPU_SRCS)
WLBRIDGE_HDRS = \
	app/jni/wayland/wlbridge_priv.h app/jni/wayland/wl_types.h app/jni/wayland/wl_wire.h \
	app/jni/wayland/wl_shell.h app/jni/wayland/wl_seat.h \
	app/jni/gpu/wlgpu.h app/jni/gpu/wlgpu_priv.h
PABRIDGE_SRCS = app/jni/audio/pabridge.c app/jni/audio/pa_proto.c app/jni/audio/pa_aaudio.c app/jni/audio/pa_dsp.c app/jni/audio/pa_cmd.c
PABRIDGE_HDRS = app/jni/audio/pabridge_priv.h
GPBRIDGE_SRCS = app/jni/gamepad/gpbridge.c
GPBRIDGE_HDRS = lkernel/include/lk_vinput_proto.h

# --- Host C test build caching (.o + -MMD -MP + build/libwlcore_host.a) ---
HOST_WL_CFLAGS = -O2 -Wall -Wextra -Wno-format-truncation -DWL_TEST_FAKE_SURFACE_CAST -MMD -MP -Iapp/test/stubs $(WL_INC)
HOST_WLGPU_SC_CFLAGS = -O2 -Wall -Wextra -DWLGPU_SC_HOST_TEST -MMD -MP -Iapp/test/stubs -Iapp/jni/gpu
HOST_PA_CFLAGS = -O2 -Wall -Wextra -DPABRIDGE_HOST_TEST -MMD -MP -Iapp/test/stubs $(PA_INC)
HOST_PTY_CFLAGS = -O2 -Wall -Wextra -DPTYBRIDGE_HOST_TEST -MMD -MP
HOST_GP_CFLAGS = -O2 -Wall -Wextra -DGPBRIDGE_HOST_TEST -MMD -MP $(GP_INC)
HOST_ZINK_CFLAGS = -O2 -Wall -Wextra -shared -fPIC -nostdlib -fno-stack-protector $(HOST_ZINK_ARCH_FLAGS) -Wl,--allow-shlib-undefined

WL_CORE_OBJS := $(patsubst app/jni/wayland/%.c,build/obj/host/wl/%.o,$(WLBRIDGE_CORE_SRCS))
WL_HARNESS_OBJ := build/obj/host/wl_test_harness.o
WL_TESTS := \
	wl_pointer_constraints_test \
	wl_glock_decouple_test \
	wl_input_gestures_test \
	wl_xdg_dialog_test \
	wl_hud_test \
	wl_clipboard_test \
	wl_cursor_test \
	wl_external_display_test \
	wl_tablet_cursor_test
WL_TEST_OBJS := $(patsubst %,build/obj/host/tests/%.o,$(WL_TESTS))
WL_TEST_BINS := $(patsubst %,build/%,$(WL_TESTS))

WLGPU_SC_HOST_OBJS := build/obj/host/gpu/wlgpu_sc.o build/obj/host/gpu/wlgpu_sc_test.o
PA_HOST_SRCS := app/jni/audio/pa_aaudio.c app/jni/audio/pa_dsp.c app/jni/audio/pa_cmd.c app/jni/audio/pa_proto.c
PA_HOST_OBJS := $(patsubst app/jni/audio/%.c,build/obj/host/pa/%.o,$(PA_HOST_SRCS)) build/obj/host/pa/pabridge_latency_test.o
PTY_HOST_OBJS := build/obj/host/pty/ptybridge.o build/obj/host/pty/ptybridge_test.o
GP_HOST_OBJS := build/obj/host/gp/gpbridge.o build/obj/host/gp/gpbridge_test.o

JNI_TEST_BINS := $(WL_TEST_BINS) build/wlgpu_sc_test build/pabridge_latency_test build/ptybridge_test build/gpbridge_test
HOST_ZINK_SO := build/host/libzinkkopper_host.so
HOST_DEPS := $(WL_CORE_OBJS:.o=.d) $(WL_HARNESS_OBJ:.o=.d) $(WL_TEST_OBJS:.o=.d) $(WLGPU_SC_HOST_OBJS:.o=.d) $(PA_HOST_OBJS:.o=.d) $(PTY_HOST_OBJS:.o=.d) $(GP_HOST_OBJS:.o=.d)

.SECONDARY: $(WL_CORE_OBJS) $(WL_HARNESS_OBJ) $(WL_TEST_OBJS) $(WLGPU_SC_HOST_OBJS) $(PA_HOST_OBJS) $(PTY_HOST_OBJS) $(GP_HOST_OBJS)
.PHONY: all i18n lkernel test test-lkernel test-jni test-java bench-lkernel android-bins apk clean

all: lkernel

i18n: tools/I18nCompiler.java $(wildcard app/i18n/*/*.json)
	@mkdir -p build/gen build/i18n-assets
	"$(if $(JAVA_HOME),$(JAVA_HOME)/bin/java,java)" tools/I18nCompiler.java app/i18n build/gen build/i18n-assets

build/lkernel: $(LKERNEL_SRCS)
	@mkdir -p build
	$(CC) $(LKERNEL_CFLAGS) $(LKERNEL_LDFLAGS) -o $@ $(LKERNEL_ENTRY)
	@if readelf -r $@ | grep -qE 'R_(X86_64|AARCH64)_'; then echo "ERROR: relocations in $@"; exit 1; fi
	@if readelf -l $@ | grep -q 'INTERP'; then echo "ERROR: PT_INTERP in $@"; exit 1; fi
	@ls -lh $@

lkernel: build/lkernel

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

-include $(HOST_DEPS)

test-lkernel: lkernel
	CC="$(CC)" LKERNEL_BIN=./build/lkernel ./lkernel/test/run.sh

bench-lkernel: lkernel
	CC="$(CC)" LKERNEL_BIN=./build/lkernel ./lkernel/test/run.sh --bench

test-jni: $(JNI_TEST_BINS) $(HOST_ZINK_SO)
	@set -e; for t in $(JNI_TEST_BINS); do \
		echo "=== $$t ==="; \
		./"$$t"; \
	done

test-java:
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
			app/java/today/honkai/oronix/DesktopEntryLogic.java app/java/today/honkai/oronix/GuestConfigLogic.java \
			app/java/today/honkai/oronix/ViewportLayoutLogic.java app/java/today/honkai/oronix/WindowTaskMatcher.java \
			app/java/today/honkai/oronix/ImePolicyLogic.java app/java/today/honkai/oronix/X11WireCodec.java \
			app/java/today/honkai/oronix/DesktopLogic.java app/java/today/honkai/oronix/DbusCodec.java \
			app/java/today/honkai/oronix/DocumentsLogic.java \
			app/java/today/honkai/oronix/DndLogic.java app/java/today/honkai/oronix/XdndClientSession.java \
			app/java/today/honkai/oronix/HudLogic.java \
			app/java/today/honkai/oronix/MirrorLogic.java app/java/today/honkai/oronix/GithubMirrorPolicy.java app/java/today/honkai/oronix/TurnipLogic.java \
			app/java/today/honkai/oronix/NixStoreLogic.java \
			app/java/today/honkai/oronix/ReliabilityLogic.java \
			app/java/today/honkai/oronix/BuiltinTemplates.java app/java/today/honkai/oronix/TemplateLogic.java \
			app/java/today/honkai/oronix/WaylandInputLogic.java \
			app/java/today/honkai/oronix/ModifierRailLogic.java \
			app/java/today/honkai/oronix/TrackpadLogic.java \
			app/java/today/honkai/oronix/ClipboardLogic.java \
			app/java/today/honkai/oronix/ExternalDisplayLogic.java \
			app/java/today/honkai/oronix/GraphicsTabletLogic.java \
			app/java/today/honkai/oronix/AudioOutputLogic.java \
			app/java/today/honkai/oronix/GamepadLogic.java \
			app/test/I18nTest.java \
			app/test/DesktopEntryLogicTest.java app/test/GuestConfigLogicTest.java \
			app/test/ViewportLayoutLogicTest.java app/test/WindowTaskMatcherTest.java \
			app/test/ImePolicyLogicTest.java app/test/X11WireCodecTest.java \
			app/test/DesktopLogicTest.java app/test/DbusCodecTest.java \
			app/test/DocumentsLogicTest.java \
			app/test/DndLogicTest.java \
			app/test/HudLogicTest.java \
			app/test/MirrorLogicTest.java app/test/GithubMirrorPolicyTest.java app/test/TurnipLogicTest.java app/test/NixStoreLogicTest.java \
			app/test/ReliabilityLogicTest.java \
			app/test/TemplateLogicTest.java \
			app/test/WaylandInputLogicTest.java \
			app/test/ModifierRailLogicTest.java \
			app/test/TrackpadLogicTest.java \
			app/test/ClipboardLogicTest.java \
			app/test/ExternalDisplayLogicTest.java \
			app/test/GraphicsTabletLogicTest.java \
			app/test/AudioOutputLogicTest.java \
			app/test/GamepadLogicTest.java && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.I18nTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.DesktopEntryLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.GuestConfigLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.ViewportLayoutLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.WindowTaskMatcherTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.ImePolicyLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.X11WireCodecTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.DesktopLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.DbusCodecTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.DocumentsLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.DndLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.HudLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.MirrorLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.GithubMirrorPolicyTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.TurnipLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.NixStoreLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.ReliabilityLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.TemplateLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.WaylandInputLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.ModifierRailLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.TrackpadLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.ClipboardLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.ExternalDisplayLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.GraphicsTabletLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.AudioOutputLogicTest && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.GamepadLogicTest; \
	fi

test:
	$(MAKE) test-lkernel
	$(MAKE) test-jni
	$(MAKE) test-java

android-bins: $(LKERNEL_SRCS) app/jni/pty/ptybridge.c $(PABRIDGE_SRCS) $(PABRIDGE_HDRS) $(WLBRIDGE_SRCS) $(WLBRIDGE_HDRS) $(GPBRIDGE_SRCS) $(GPBRIDGE_HDRS) app/jni/gpu/hwstub.c app/jni/gpu/zinkkopper.c
	@rm -rf build/jni/x86_64
	@mkdir -p build/jni/arm64-v8a
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(LKERNEL_ANDROID_FLAGS) \
		$(LKERNEL_ENTRY) -o build/jni/arm64-v8a/liblkernel.so
	@if readelf -r build/jni/arm64-v8a/liblkernel.so | grep -q 'R_AARCH64_'; then echo "ERROR: arm64 relocs"; exit 1; fi
	@if readelf -l build/jni/arm64-v8a/liblkernel.so | grep -q 'INTERP'; then echo "ERROR: arm64 INTERP"; exit 1; fi
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) app/jni/pty/ptybridge.c -o build/jni/arm64-v8a/libptybridge.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) $(PA_INC) $(PABRIDGE_SRCS) -laaudio -llog -ldl -o build/jni/arm64-v8a/libpabridge.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) $(WL_INC) $(WLBRIDGE_SRCS) -landroid -llog -ldl -o build/jni/arm64-v8a/libwlbridge.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) $(GP_INC) $(GPBRIDGE_SRCS) -llog -o build/jni/arm64-v8a/libgpbridge.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) -nostdlib -fno-stack-protector -mno-outline-atomics -fno-sanitize=shadow-call-stack -mbranch-protection=none -Wl,--pack-dyn-relocs=none -Wl,--allow-shlib-undefined -Wl,-soname,libzinkkopper.so app/jni/gpu/zinkkopper.c -o build/jni/arm64-v8a/libzinkkopper.so
	@if readelf -d build/jni/arm64-v8a/libzinkkopper.so | grep -q '(NEEDED)'; then echo "ERROR: DT_NEEDED in libzinkkopper.so"; readelf -d build/jni/arm64-v8a/libzinkkopper.so; exit 1; fi
	@if readelf -d build/jni/arm64-v8a/libzinkkopper.so | grep -qiE 'ANDROID_REL|\(RELR(SZ|ENT)?\)|0x0*6fffe00[0-3]|0x0*600000(0f|10|11|12)\b' || \
	    readelf -S build/jni/arm64-v8a/libzinkkopper.so | grep -qE '\b(ANDROID_REL|ANDROID_RELR|RELR)\b|\.relr\.'; then \
		echo "ERROR: unsupported Android/RELR dynamic relocations in libzinkkopper.so"; readelf -d -S build/jni/arm64-v8a/libzinkkopper.so; exit 1; \
	fi
	@rm -f build/jni/arm64-v8a/libhardware.so build/jni/arm64-v8a/libvulkan_freedreno.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) -Wl,-soname,libhardware.so app/jni/gpu/hwstub.c -o build/jni/arm64-v8a/libhardware.so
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
		app/java/today/honkai/oronix/*.java build/gen/today/honkai/oronix/R.java build/gen/today/honkai/oronix/S.java
	@rm -f build/classes/today/honkai/oronix/S.class
	PATH="$(JAVA_HOME)/bin:$$PATH" "$(BUILD_TOOLS)/d8" --min-api 29 \
		--lib "$(ANDROID_JAR)" --output build/dex build/classes/today/honkai/oronix/*.class
	(cd build && PATH="$(JAVA_HOME)/bin:$$PATH" jar uf base.apk -C dex classes.dex)
	(cd build/pkg && PATH="$(JAVA_HOME)/bin:$$PATH" jar uf0 ../base.apk lib)
	"$(BUILD_TOOLS)/zipalign" -f -p 4 build/base.apk build/aligned.apk
	@KEYSTORE_PROPERTIES="$(KEYSTORE_PROPERTIES)" \
	KEYSTORE="$(KEYSTORE)" \
	KEY_ALIAS="$(KEY_ALIAS)" \
	JAVA_HOME="$(JAVA_HOME)" \
	BUILD_TOOLS="$(BUILD_TOOLS)" \
		./tools/sign-apk.sh build/aligned.apk build/oronix.apk
	@ls -lh build/oronix.apk

clean:
	rm -rf build
