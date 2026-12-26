<!-- owns: Makefile, tools/, app/test/ -->
<!-- tests: make test -->

# Build System, Native & Java Testing, and CI

## 1. Scope & Key Files

| Area | Path & Key Files |
| :--- | :--- |
| Build Drivers & Rules | `Makefile`, `janux/janux.mk`, `app/AndroidManifest.xml`, `app/proguard-rules.pro` |
| Gates & Packaging Tools | `tools/check-arch.sh`, `tools/check-agents.py`, `tools/test_check_agents.py`, `tools/verify-dex-contracts.py`, `tools/sign-apk.sh`, `tools/I18nCompiler.java`, `tools/gen-release-manifest.py`, `tools/test_gen_release_manifest.py` |
| Pkg-Manager Benchmarks | `tools/bench-pkg-managers/` — `README.md`, `run-android-bench.sh`, `linkat_eacces_wrap.c`, `analyze.py`, `fixtures/package.json`, `fixtures/requirements-locked.txt`, `results/opd2413-20261225.json` |
| Host C Test Harness | `app/test/wl_test_harness.c`, `app/test/wl_test_harness.h`, `app/test/wl_jni_exports.h`, `app/test/stubs/` |
| Host C Test Suites | `app/test/` — `wl_*_test.c` suites (incl. `wl_protocol_conformance_test.c`) + `wlgpu_sc_test.c`, `wlgpu_vk_mode_test.c`, `zinkkopper_test.c`, `vgbm_test.c`, `pabridge_latency_test.c`, `ptybridge_test.c`, `gpbridge_test.c` |
| `janux` & Pure-JVM Tests | `janux/test/run.sh`; pure-JVM `*Test.java` classes under `app/test/today/honkai/oronix/` |
| CI Workflows | `.github/workflows/ci.yml`, `.github/actions/setup-android/action.yml` |

## 2. Runtime Flow & Contracts

### Zero-Gradle Build Pipeline (`Makefile`)
- `make i18n` executes `tools/I18nCompiler.java` (JDK 11+ single-file launch) to validate `app/i18n/` and generate `build/gen/today/honkai/oronix/S.java` and `build/i18n-assets/`.
- `make android-bins` cross-compiles all 8 `arm64-v8a` `.so` libraries with NDK `aarch64-linux-android29-clang` (`-Wl,-z,max-page-size=16384`), strips release binaries (`--strip-all` on `libjanux.so`, `--strip-unneeded` on the other 7), and runs `readelf` ELF64 checks.
- `make apk` (`BUILD_TYPE=release|debug`, `USE_R8=1` default in release / `0` in debug) compiles resources (`aapt2 compile`/`link --proguard build/aapt-rules.pro`), compiles Java 11 (`javac --release 11 -Xlint:deprecation`), and deletes `S.class`.
- DEX compilation runs `com.android.tools.r8.R8` from `d8.jar` with `app/proguard-rules.pro` emitting `build/mapping.txt` (or `d8` when `USE_R8=0`), followed immediately by `tools/verify-dex-contracts.py`.
- Packaging writes deterministic 1980-timestamp ZIP entries (release: deflated `.so` + `zipalign -f -p -z 4` Zopfli; debug: stored `.so` + `zipalign -f -p 4`), signs via `tools/sign-apk.sh` (`KEYSTORE_PROPERTIES` / `KEYSTORE` / `~/.android/debug.keystore`), and asserts zero Accessibility declarations via `aapt2 dump`.
- `make sync-assets` copies offline fallbacks from `ORONIX_PACKAGES_DIR` (`../oronix-packages`) into `app/assets/compat/app-recipes.json`, `app/assets/presets-index.json`, and `app/assets/store-featured.json` (normalizing legacy `github:qrzbing/oronix-packages` → `github:Era-Nova/oronix-packages`).
- When `ORONIX_GPU_DIR` (`../oronix-gpu`) exists, `make sync-assets` also copies `catalog/v2/rules-seed.json` → `app/assets/gpu/rules-seed.json`.

### Multi-Layer Test Pyramid & CI Jobs
- `make test` runs `test-janux`, `test-jni`, and `test-java` in order.
- `make test-janux` builds host `build/janux` and invokes `janux/test/run.sh` (`SUITE=fs|proc|sig|sysv|execmod|android|vinput|vusb|mount|robind|all`; `make bench-janux` passes `--bench`).
- `make test-jni` builds cached `.o` files (`-MMD -MP` + `build/libwlcore_host.a` + `app/test/stubs/` + mock `.so`s) and executes all host C test binaries registered in `Makefile`.
- `make test-java` runs `./tools/check-arch.sh`, regenerates i18n, compiles all `PURE_JVM_FILES` classes + plain-`main()` tests (zero JUnit) with `--release 11 -Xlint:deprecation`, and runs every test.
- `.github/workflows/ci.yml` runs two jobs: `build` (`ubuntu-latest`: `setup-android`, `make test`, signed release+debug or debug APK + `apksigner verify`) and `test-janux-arm64` (`ubuntu-24.04-arm`: GCC/Clang `-Werror` + `JANUX_ENABLE_{VINPUT,BINFMT,SYSV,TEST_HOOKS}=0` matrix + `make CC=gcc SKIP_JAVA_TESTS=1 test`).

## 3. Hard Invariants

- **Zero Gradle & zero bundled GPU `.so`s**: never add Gradle files or commit third-party GPU driver `.so` binaries.
- **8 `arm64-v8a` ELF64 `.so` invariants (`make android-bins`)**:
  - All 8 `.so`s (`libjanux.so`, `libptybridge.so`, `libpabridge.so`, `libwlbridge.so`, `libgpbridge.so`, `libzinkkopper.so`, `libvgbm.so`, `libhardware.so`) MUST have 16 KB `PT_LOAD` alignment (`>= 0x4000`).
  - `libjanux.so`: 0 `R_AARCH64_*` relocations and 0 `PT_INTERP`.
  - `libzinkkopper.so` (`app/jni/gpu/zinkkopper.c`) & `libvgbm.so` (`app/jni/gpu/vgbm.c`): `-nostdlib`, 0 `DT_NEEDED`, 0 Android/RELR dynamic relocations; `libvgbm.so` also uses `-Wl,-Bsymbolic-functions` with 0 internal `JUMP_SLOT`/`GLOB_DAT`.
  - `libwlbridge.so`: 0 static `DT_NEEDED` on `libEGL`, `libGLES*`, or `libvulkan` (lazy `dlopen` only).
  - `libhardware.so` (`app/jni/gpu/hwstub.c`): 0 `VERDEF`/`VERDEFNUM`, unversioned global `FUNC` exports `hw_get_module` and C11 `call_once` (forwarding to `pthread_once` without `<threads.h>` so NDK 30 `__RENAME` never renames it).
- **Static architecture Gates 1–8 (`tools/check-arch.sh`)**: enforce package/dir match & zero wildcard internal imports, 10 pinned root anchors, `core/` boundary, `store/` isolation, pure-JVM zero-Android boundary (`PURE_JVM_FILES`), zero AndroidX/`AlertDialog`/`Spinner`, Manifest Accessibility hygiene, and Gate 8 agent docs hygiene (`tools/check-agents.py`: budgets, anti-prose-wall limits, path & 1:1 `.agents/maps/` index liveness, and top-level `owns:` coverage).
- **Pure-JVM dual registration**: every new pure-JVM `*Logic`/`*Codec` class MUST be registered in BOTH `tools/check-arch.sh` (`PURE_JVM_FILES`) AND `Makefile` (`test-java` `javac` + `java` run lists).
- **Post-DEX contract gate**: `tools/verify-dex-contracts.py` runs on both R8 (`release`) and D8 (`debug`); any new C `GetStaticMethodID` lookup must be registered in `app/proguard-rules.pro` and `tools/verify-dex-contracts.py`.

## 4. Why & Footguns

- **Ubuntu CI `_FORTIFY_SOURCE=3` & ARM64 glibc strictness** (does NOT reproduce under default NixOS GCC; `janux/test/run.sh` builds with `-O2 -Wall -Wextra -Werror`):
  - NEVER write `(void)read(...)`, `(void)write(...)`, `(void)chdir(...)`, `(void)ftruncate(...)`, `(void)chown(...)`, or `(void)getcwd(...)` — GCC ignores `(void)` for `warn_unused_result` under `_FORTIFY_SOURCE=3` and fails `-Werror=unused-result`; always check the return value (`if (read(...) < 0) ...` or `TEST_ASSERT(...)`).
  - NEVER pass literal `NULL` to `__nonnull`-annotated glibc wrappers (e.g., `utimensat(fd, NULL, ts, 0)` fails `-Werror=nonnull` on Ubuntu ARM64 glibc); use `futimens(fd, ts)` and/or raw `syscall(SYS_utimensat, fd, (const char *)NULL, ts, 0)`.
  - Smoke-compile edited `janux/test/` C files locally before pushing: `cc -O2 -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=3 -Wall -Wextra -Werror -Ijanux/test <file.c> -o /tmp/check && rm -f /tmp/check`.
  - When CI fails, inspect BOTH x86_64 (`build`/`release`) and ARM64 (`test-janux-arm64`) logs before fixing.
- **Host shim ABI checks**: `Makefile` runs the same 0-`DT_NEEDED`, 0-RELR, and 0-internal-`JUMP_SLOT` `readelf` gates on `libzinkkopper_host.so` and `libvgbm_host.so` during `make test-jni`, catching ABI regressions without NDK.
- **ARM64 CI runs with `SKIP_JAVA_TESTS=1`**: Java and APK builds run only on `ubuntu-latest`; `test-janux-arm64` focuses on native ARM64 `janux` + host C tests.

## 5. Verification

```bash
# Full local test pyramid (janux + host C JNI suites + check-arch.sh + i18n + pure-JVM Java tests)
make test

# Targeted gates & suites
./tools/check-arch.sh
make i18n && make test-java
make test-jni
make test-janux
make -C janux test SUITE=robind
python3 -m unittest tools/test_check_agents.py tools/test_gen_release_manifest.py -v

# Android arm64-v8a native libs + signed APK (BUILD_TYPE=release default, or BUILD_TYPE=debug / USE_R8=0)
make android-bins && make apk
```
