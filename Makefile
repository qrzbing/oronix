CC ?= gcc
HOST_ARCH := $(shell uname -m)
LKERNEL_ARCH_FLAGS := $(if $(filter aarch64 arm64,$(HOST_ARCH)),-mno-outline-atomics -mbranch-protection=none,)
EXTRA_CFLAGS ?=
CFLAGS = -O2 -Wall -Wextra -fvisibility=hidden -ffreestanding -nostdlib -fno-stack-protector -fno-asynchronous-unwind-tables -fPIE $(LKERNEL_ARCH_FLAGS) $(EXTRA_CFLAGS)
LDFLAGS = -nostdlib -static-pie -Wl,--no-dynamic-linker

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

LKERNEL_ANDROID_FLAGS = -O2 -Wall -Wextra -DLKERNEL_ENABLE_TEST_HOOKS=0 -fvisibility=hidden -ffreestanding -nostdlib \
	-fno-stack-protector -fno-asynchronous-unwind-tables -fPIE -static-pie \
	-Wl,--no-dynamic-linker -Wl,-z,max-page-size=16384
JNI_FLAGS = -O2 -Wall -Wextra -shared -fPIC -Wl,-z,max-page-size=16384

LKERNEL_SRCS = lkernel.c lkernel_sysv.c lkernel_elf.c lkernel_vinput.c lkernel_dispatch.c app/jni/gp_proto.h
WLBRIDGE_CORE_SRCS = app/jni/wl_wire.c app/jni/wlbridge.c \
	app/jni/wl_shell.c app/jni/wl_subsurface.c app/jni/wl_popup.c \
	app/jni/wl_seat.c app/jni/wl_pointer.c app/jni/wl_cursor.c app/jni/wl_data.c \
	app/jni/wl_dispatch.c app/jni/wl_dispatch_surface.c app/jni/wl_dispatch_input.c \
	app/jni/wl_jni.c app/jni/wl_jni_input.c app/jni/wl_jni_data.c
WLBRIDGE_GPU_SRCS = app/jni/wlgpu_vk.c app/jni/wlgpu_present.c
WLBRIDGE_SRCS = $(WLBRIDGE_CORE_SRCS) $(WLBRIDGE_GPU_SRCS)
WLBRIDGE_HDRS = app/jni/wlbridge_priv.h app/jni/wl_types.h app/jni/wl_wire.h \
	app/jni/wl_shell.h app/jni/wl_seat.h app/jni/wlgpu.h app/jni/wlgpu_priv.h
PABRIDGE_SRCS = app/jni/pabridge.c app/jni/pa_proto.c app/jni/pa_audio.c app/jni/pa_cmd.c
PABRIDGE_HDRS = app/jni/pabridge_priv.h
GPBRIDGE_SRCS = app/jni/gpbridge.c
GPBRIDGE_HDRS = app/jni/gp_proto.h

.PHONY: all i18n test android-bins apk clean

all: lkernel

i18n: tools/I18nCompiler.java $(wildcard app/i18n/*.json)
	@mkdir -p build/gen build/i18n-assets
	"$(if $(JAVA_HOME),$(JAVA_HOME)/bin/java,java)" tools/I18nCompiler.java app/i18n build/gen build/i18n-assets

lkernel: $(LKERNEL_SRCS)
	$(CC) $(CFLAGS) $(LDFLAGS) -o $@ lkernel.c
	@if readelf -r $@ | grep -qE 'R_(X86_64|AARCH64)_'; then echo "ERROR: relocations in $@"; exit 1; fi
	@if readelf -l $@ | grep -q 'INTERP'; then echo "ERROR: PT_INTERP in $@"; exit 1; fi
	@ls -lh $@

test: lkernel
	CC="$(CC)" ./test.sh
	@mkdir -p build
	$(CC) -O2 -Wall -Wextra -Wno-format-truncation -Iapp/test/stubs -Iapp/jni \
		app/test/wl_pointer_constraints_test.c \
		$(WLBRIDGE_CORE_SRCS) \
		-pthread -o build/wl_pointer_constraints_test && \
		./build/wl_pointer_constraints_test
	$(CC) -O2 -Wall -Wextra -DPABRIDGE_HOST_TEST -Iapp/test/stubs -Iapp/jni \
		app/test/pabridge_latency_test.c \
		app/jni/pa_audio.c app/jni/pa_cmd.c app/jni/pa_proto.c \
		-pthread -o build/pabridge_latency_test && \
		./build/pabridge_latency_test
	$(CC) -O2 -Wall -Wextra -Wno-format-truncation -DWL_TEST_FAKE_SURFACE_CAST -Iapp/test/stubs -Iapp/jni \
		app/test/wl_glock_decouple_test.c \
		$(WLBRIDGE_CORE_SRCS) \
		-pthread -o build/wl_glock_decouple_test && \
		./build/wl_glock_decouple_test
	$(CC) -O2 -Wall -Wextra -Wno-format-truncation -Iapp/test/stubs -Iapp/jni \
		app/test/wl_input_gestures_test.c \
		$(WLBRIDGE_CORE_SRCS) \
		-pthread -o build/wl_input_gestures_test && \
		./build/wl_input_gestures_test
	$(CC) -O2 -Wall -Wextra -Wno-format-truncation -Iapp/test/stubs -Iapp/jni \
		app/test/wl_xdg_dialog_test.c \
		$(WLBRIDGE_CORE_SRCS) \
		-pthread -o build/wl_xdg_dialog_test && \
		./build/wl_xdg_dialog_test
	$(CC) -O2 -Wall -Wextra -Wno-format-truncation -DWL_TEST_FAKE_SURFACE_CAST \
		-Iapp/test/stubs -Iapp/jni \
		app/test/wl_hud_test.c \
		$(WLBRIDGE_CORE_SRCS) \
		-pthread -o build/wl_hud_test && \
		./build/wl_hud_test
	$(CC) -O2 -Wall -Wextra -Wno-format-truncation -Iapp/test/stubs -Iapp/jni \
		app/test/wl_clipboard_test.c \
		$(WLBRIDGE_CORE_SRCS) \
		-pthread -o build/wl_clipboard_test && \
		./build/wl_clipboard_test
	$(CC) -O2 -Wall -Wextra -Wno-format-truncation -DWL_TEST_FAKE_SURFACE_CAST -Iapp/test/stubs -Iapp/jni \
		app/test/wl_cursor_test.c \
		$(WLBRIDGE_CORE_SRCS) \
		-pthread -o build/wl_cursor_test && \
		./build/wl_cursor_test
	$(CC) -O2 -Wall -Wextra -Wno-format-truncation -DWL_TEST_FAKE_SURFACE_CAST -Iapp/test/stubs -Iapp/jni \
		app/test/wl_external_display_test.c \
		$(WLBRIDGE_CORE_SRCS) \
		-pthread -o build/wl_external_display_test && \
		./build/wl_external_display_test
	$(CC) -O2 -Wall -Wextra -Wno-format-truncation -DWL_TEST_FAKE_SURFACE_CAST -Iapp/test/stubs -Iapp/jni \
		app/test/wl_tablet_cursor_test.c \
		$(WLBRIDGE_CORE_SRCS) \
		-pthread -o build/wl_tablet_cursor_test && \
		./build/wl_tablet_cursor_test
	$(CC) -O2 -Wall -Wextra -DGPBRIDGE_HOST_TEST -Iapp/jni \
		app/test/gpbridge_test.c \
		$(GPBRIDGE_SRCS) \
		-pthread -o build/gpbridge_test && \
		./build/gpbridge_test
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
			app/java/today/honkai/oronix/DesktopLogic.java app/java/today/honkai/oronix/DbusCodec.java \
			app/java/today/honkai/oronix/DocumentsLogic.java \
			app/java/today/honkai/oronix/DndLogic.java \
			app/java/today/honkai/oronix/HudLogic.java \
			app/java/today/honkai/oronix/MirrorLogic.java app/java/today/honkai/oronix/GithubMirrorPolicy.java app/java/today/honkai/oronix/TurnipLogic.java \
			app/java/today/honkai/oronix/NixStoreLogic.java \
			app/java/today/honkai/oronix/ReliabilityLogic.java \
			app/java/today/honkai/oronix/SshKeyLogic.java \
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
			app/test/DesktopLogicTest.java app/test/DbusCodecTest.java \
			app/test/DocumentsLogicTest.java \
			app/test/DndLogicTest.java \
			app/test/HudLogicTest.java \
			app/test/MirrorLogicTest.java app/test/GithubMirrorPolicyTest.java app/test/TurnipLogicTest.java app/test/NixStoreLogicTest.java \
			app/test/ReliabilityLogicTest.java \
			app/test/SshKeyLogicTest.java app/test/TemplateLogicTest.java \
			app/test/WaylandInputLogicTest.java \
			app/test/ModifierRailLogicTest.java \
			app/test/TrackpadLogicTest.java \
			app/test/ClipboardLogicTest.java \
			app/test/ExternalDisplayLogicTest.java \
			app/test/GraphicsTabletLogicTest.java \
			app/test/AudioOutputLogicTest.java \
			app/test/GamepadLogicTest.java && \
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.I18nTest && \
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
		"$$JAVA_BIN" -cp build/test-classes today.honkai.oronix.SshKeyLogicTest && \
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

android-bins: $(LKERNEL_SRCS) app/jni/ptybridge.c $(PABRIDGE_SRCS) $(PABRIDGE_HDRS) $(WLBRIDGE_SRCS) $(WLBRIDGE_HDRS) $(GPBRIDGE_SRCS) $(GPBRIDGE_HDRS) app/jni/hwstub.c app/jni/zinkkopper.c
	@rm -rf build/jni/x86_64
	@mkdir -p build/jni/arm64-v8a
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(LKERNEL_ANDROID_FLAGS) \
		-fno-sanitize=shadow-call-stack -mbranch-protection=none -mno-outline-atomics \
		lkernel.c -o build/jni/arm64-v8a/liblkernel.so
	@if readelf -r build/jni/arm64-v8a/liblkernel.so | grep -q 'R_AARCH64_'; then echo "ERROR: arm64 relocs"; exit 1; fi
	@if readelf -l build/jni/arm64-v8a/liblkernel.so | grep -q 'INTERP'; then echo "ERROR: arm64 INTERP"; exit 1; fi
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) app/jni/ptybridge.c -o build/jni/arm64-v8a/libptybridge.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) $(PABRIDGE_SRCS) -laaudio -llog -ldl -o build/jni/arm64-v8a/libpabridge.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) $(WLBRIDGE_SRCS) -landroid -llog -ldl -o build/jni/arm64-v8a/libwlbridge.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) $(GPBRIDGE_SRCS) -llog -o build/jni/arm64-v8a/libgpbridge.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) -nostdlib -fno-stack-protector -mno-outline-atomics -Wl,--allow-shlib-undefined -Wl,-soname,libzinkkopper.so app/jni/zinkkopper.c -o build/jni/arm64-v8a/libzinkkopper.so
	@if readelf -d build/jni/arm64-v8a/libzinkkopper.so | grep -q '(NEEDED)'; then echo "ERROR: DT_NEEDED in libzinkkopper.so"; readelf -d build/jni/arm64-v8a/libzinkkopper.so; exit 1; fi
	@rm -f build/jni/arm64-v8a/libhardware.so build/jni/arm64-v8a/libvulkan_freedreno.so
	"$(NDK_BIN)/aarch64-linux-android29-clang" $(JNI_FLAGS) -Wl,-soname,libhardware.so app/jni/hwstub.c -o build/jni/arm64-v8a/libhardware.so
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
	@props="$(KEYSTORE_PROPERTIES)"; \
	ks="$(KEYSTORE)"; alias="$(KEY_ALIAS)"; sp="$$KEYSTORE_PASS"; kp="$$KEY_PASS"; \
	if [ -n "$$props" ] && [ ! -f "$$props" ]; then \
		echo "ERROR: KEYSTORE_PROPERTIES not found: $$props" >&2; exit 1; \
	fi; \
	if [ -z "$$ks" ] && [ -z "$$props" ] && [ -f keystore.properties ]; then \
		props="keystore.properties"; \
	fi; \
	if [ -z "$$ks" ] && [ -n "$$props" ]; then \
		cr="$$(printf '\r')"; \
		while IFS='=' read -r k v || [ -n "$$k" ]; do \
			v="$${v%$$cr}"; \
			case "$$k" in \
				storeFile) ks="$$v" ;; \
				keyAlias) alias="$$v" ;; \
				storePassword) sp="$$v" ;; \
				keyPassword) kp="$$v" ;; \
			esac; \
		done < "$$props"; \
		case "$$ks" in /*) ;; "") ;; *) ks="$$(dirname "$$props")/$$ks" ;; esac; \
		if [ -z "$$ks" ] || [ -z "$$alias" ] || [ -z "$$sp" ] || [ ! -f "$$ks" ]; then \
			echo "ERROR: invalid KEYSTORE_PROPERTIES or missing storeFile in $$props" >&2; exit 1; \
		fi; \
	elif [ -n "$$ks" ]; then \
		if [ ! -f "$$ks" ]; then \
			echo "ERROR: KEYSTORE not found: $$ks" >&2; exit 1; \
		fi; \
		: "$${alias:=androiddebugkey}"; : "$${sp:=android}"; \
	else \
		ks="$(HOME)/.android/debug.keystore"; alias="androiddebugkey"; sp="android"; \
		if [ ! -f "$$ks" ]; then \
			mkdir -p "$$(dirname "$$ks")"; \
			"$(JAVA_HOME)/bin/keytool" -genkeypair -v -keystore "$$ks" -storepass android \
				-alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
				-dname "CN=Android Debug,O=Android,C=US"; \
		fi; \
	fi; \
	: "$${kp:=$$sp}"; \
	echo "Signing APK with $$ks (alias=$$alias)"; \
	KEYSTORE_PASS="$$sp" KEY_PASS="$$kp" PATH="$(JAVA_HOME)/bin:$$PATH" \
		"$(BUILD_TOOLS)/apksigner" sign \
		--ks "$$ks" --ks-key-alias "$$alias" \
		--ks-pass env:KEYSTORE_PASS --key-pass env:KEY_PASS \
		--out build/oronix.apk build/aligned.apk
	@ls -lh build/oronix.apk

clean:
	rm -rf lkernel build
