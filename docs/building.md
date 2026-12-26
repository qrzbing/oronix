[← README](../README.md) | English | [简体中文](zh-CN/building.md)

# Building from Source & Testing

Oronix builds its ~1.4 MB `arm64-v8a` release APK and all host/native test suites **without Gradle** using a single [`Makefile`](../Makefile).

---

## Prerequisites

Toolchain requirements depend on which targets you want to build or test:

| Target Scope | Required Tools |
| :--- | :--- |
| **Host `janux` & C bridge tests** (`make -C janux test`, `make test-janux`, `make test-jni`) | `gcc` (with `-static-pie` support), `readelf` (`binutils`), and `make` on an `x86_64` or `aarch64` glibc Linux host — no JDK or Android SDK required |
| **i18n & full test suite** (`make i18n`, `make test-java`, `make test`) | **JDK 11+** (`javac` / `java`), in addition to the host C toolchain above |
| **Android APK** (`make android-bins`, `make apk`) | **JDK 21** (or JDK 11+, compiled with `--release 11`), **Android SDK** (`build-tools`: `aapt2`, `d8`/`R8` via `d8.jar`, `dexdump`, `zipalign`, `apksigner`; `platforms/android-*/android.jar`), **Android NDK Clang** (`aarch64-linux-android29-clang` + `llvm-strip`), and `python3` |

> [!NOTE]
> In [`Makefile`](../Makefile), `make test` unconditionally runs `test-janux`, `test-jni`, and `test-java`, so **JDK 11+ is required for `make test`**. To run only the C suites without a JDK, invoke `make test-janux` (or `make -C janux test`) and `make test-jni` directly.

---

## Building the Android APK (Gradle-Free)

[`Makefile`](../Makefile) auto-detects Android SDK and JDK paths under `/nix/store` when present; on other Linux distributions, pass them via environment variables:

```bash
# 1. Validate & compile i18n translation tables (requires JDK 11+ only)
make i18n

# 2. Build host janux and run regression, C bridge, and Java unit tests (requires C toolchain + JDK 11+)
make test

# 3. Build arm64-v8a Android native binaries (build/jni/arm64-v8a/*.so)
make android-bins

# 4. Build and sign APK (output: build/oronix.apk; default BUILD_TYPE=release, pass BUILD_TYPE=debug for unstripped symbols)
make apk \
  ANDROID_SDK_ROOT=/path/to/android-sdk \
  JAVA_HOME=/path/to/jdk-21 \
  NDK_BIN=/path/to/android-ndk/toolchains/llvm/prebuilt/linux-x86_64/bin

# 5. Install on device
adb install -r build/oronix.apk

# 6. Clean build artifacts
make clean
```

> [!TIP]
> **Building optional companion APKs**: `Oronix KeyBridge` (`today.honkai.oronix.keybridge`, [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)) and `Oronix UsbBridge` (`today.honkai.oronix.usbbridge`, [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge)) are maintained in their own Gradle-free / NDK-free repositories. Sign each with the **same keystore** as Oronix (`KEYSTORE_PROPERTIES=/path/to/keystore.properties make apk`), verify wire-contract parity against this repo with `make check-sync WMDROID_DIR=/path/to/oronix`, and verify same-signer parity with `make verify-apk ORONIX_MAIN_APK=/path/to/oronix/build/oronix.apk`.

### Optional Build & Signing Overrides

| Variable | Default / Behavior |
| :--- | :--- |
| `BUILD_TYPE` | `release` (stripped `.so`, compressed native libs, `R8 --release` shrinking/obfuscation with `build/mapping.txt`, Zopfli) or `debug` (unstripped symbols, uncompressed `.so`, `d8 --debug`) |
| `USE_R8` | Defaults to `1` for `BUILD_TYPE=release` and `0` for `BUILD_TYPE=debug`; set `USE_R8=0` to build a non-R8 release APK via `d8 --release` |
| `BUILD_TOOLS` | Auto-detected latest `$(ANDROID_SDK_ROOT)/build-tools/*` |
| `ANDROID_JAR` | Auto-detected latest `$(ANDROID_SDK_ROOT)/platforms/android-*/android.jar` |
| `KEYSTORE_PROPERTIES` | Path to a `keystore.properties` file (`storeFile`, `keyAlias`, `storePassword`, `keyPassword`) |
| `KEYSTORE` / `KEY_ALIAS` / `KEYSTORE_PASS` / `KEY_PASS` | Explicit signing credentials (alternative to `KEYSTORE_PROPERTIES`) |

If signing variables are omitted, `tools/sign-apk.sh` reads `./keystore.properties` when present, or automatically generates and uses `~/.android/debug.keystore`.

> [!NOTE]
> **CI & GitHub Releases (`.github/workflows/ci.yml`, `.github/workflows/release.yml`)**: Both workflows automatically build and verify release and debug APKs for **Oronix**, publishing `oronix-<tag>.apk` and `oronix-<tag>-debug.apk` alongside `.sha256` checksums on `v*` tags (supporting both stable releases `vX.Y.Z` and RC pre-releases `vX.Y.Z-rcN`). The optional **Oronix KeyBridge** and **Oronix UsbBridge** companion APKs are built and released independently from [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard) and [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge) using the same release signing key.

---

## Standalone `janux` Build & CLI (Linux)

`janux` can be built, tested, and run directly on a standard `x86_64` or `aarch64` Linux host without an Android SDK or JDK (see [`janux/README.md`](../janux/README.md) for compile-time feature flags and details):

```bash
make -C janux && make -C janux test
./janux/janux [--no-fake-root] [--user <name>] [--ro-root] [-w <guest_path>]... [-b host[:guest]]... <rootfs_dir> <guest_cmd> [args...]
```

Example with bind mounts:

```bash
./janux/janux -b "$HOME/nix:/nix" -b "$HOME/work:/mnt/work" ./work/nix-rootfs /bin/bash -l
```

---

## Running Tests & Architecture Checks

| Command | Toolchain | What It Verifies |
| :--- | :--- | :--- |
| `make test` | C toolchain + JDK 11+ | Full suite: runs `test-janux`, `test-jni`, and `test-java` |
| `make test-janux` / `make -C janux test` | `gcc`, `readelf`, `make` | Builds `janux` (0 relocations, 0 `PT_INTERP`) and runs all 10 C regression suites (`fs`, `proc`, `sig`, `sysv`, `execmod`, `android`, `vinput`, `vusb`, `mount`, `robind`) |
| `make -C janux test SUITE=<name>` | `gcc`, `readelf`, `make` | Runs a single `janux` suite (equivalent to `./janux/test/run.sh --suite <name>`) |
| `make bench-janux` / `make -C janux bench` | `gcc`, `readelf`, `make` | Runs the `janux` microbenchmark (`./janux/test/run.sh --bench`, supports `--markdown` / `--json`; see [Benchmarks](./benchmarks.md)) |
| `make test-jni` | `gcc`, `readelf`, `make` | Builds and runs all 24 host-side C bridge test suites (17 Wayland incl. `wl_protocol_conformance_test`, `wl_log_test`, `wl_opaque_region_test`, `wl_desktop_proto_test`, `wl_desktop_sink_test` & `wl_wm_ipc_test`, `wlgpu_sc`, `wlgpu_vk_mode`, `zinkkopper`, `vgbm`, `pabridge_latency`, `ptybridge`, `gpbridge`) and verifies host `libzinkkopper_host.so` & `libvgbm_host.so` have 0 `DT_NEEDED` and 0 Android/RELR relocations |
| `make test-java` | JDK 11+ | Runs `./tools/check-arch.sh`, compiles i18n tables (`make i18n`), and executes all 48 pure-JVM Java unit tests under `--release 11 -Xlint:deprecation` |
| `./tools/check-arch.sh` | `bash`, `awk`, `python3` | Static architecture boundary gate enforcing all 8 checks: package, anchor, isolation, pure-JVM, zero-AndroidX, manifest/accessibility hygiene, and agent-doc budgets/liveness (`tools/check-agents.py`) |
| `python3 -m unittest tools/test_check_agents.py tools/test_gen_release_manifest.py -v` | `python3` | Verifies Gate 8 agent-doc checks (`AGENTS.md`, `CLAUDE.md`, `.agents/maps/`) and decentralized `release-meta` schema v1 manifest generation, bilingual changelog extraction, URL allowlists, and anti-downgrade guards |
| `make sync-assets` | `python3`, sibling `../oronix-packages` (optional `../oronix-gpu`) | Syncs offline bundled fallback catalogs (`app/assets/{compat/app-recipes.json,presets-index.json,store-featured.json}` from `ORONIX_PACKAGES_DIR`, plus `app/assets/gpu/rules-seed.json` when `ORONIX_GPU_DIR` is present) while preserving `Era-Nova/oronix-packages` |

Before opening a pull request, see [`CONTRIBUTING.md`](../CONTRIBUTING.md) for contribution guidelines and dual-licensing terms, [`AGENTS.md`](../AGENTS.md) (and its on-demand `.agents/maps/` domain maps) for engineering invariants, and [`app/i18n/README.md`](../app/i18n/README.md) for translation validation.
