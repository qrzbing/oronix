[← README](../../README_zh.md) | [English](../building.md) | 简体中文

# 从源码构建与测试

Oronix 通过单个 [`Makefile`](../../Makefile) 实现**免 Gradle** 构建，可打包出约 1.4 MB 的 `arm64-v8a` 正式版 APK 并运行全部宿主机与原生测试套件。

---

## 前置依赖

所需工具链取决于你要编译或测试的目标范围：

| 目标范围 | 所需工具 |
| :--- | :--- |
| **宿主机 `janux` 与 C 桥接测试**（`make -C janux test`、`make test-janux`、`make test-jni`） | `x86_64` 或 `aarch64` glibc Linux 宿主机上的 `gcc`（支持 `-static-pie`）、`readelf`（`binutils`）与 `make`——无需 JDK 或 Android SDK |
| **多语言编译与完整测试套件**（`make i18n`、`make test-java`、`make test`） | 除上述宿主机 C 工具链外，还需 **JDK 11+**（`javac` / `java`） |
| **Android APK**（`make android-bins`、`make apk`） | **JDK 21**（或 JDK 11+，以 `--release 11` 目标编译）、**Android SDK**（`build-tools`：`aapt2`、`d8`/`R8`（内置于 `d8.jar`）、`dexdump`、`zipalign`、`apksigner`；`platforms/android-*/android.jar`）、**Android NDK Clang**（`aarch64-linux-android29-clang` + `llvm-strip`）以及 `python3` |

> [!NOTE]
> 在 [`Makefile`](../../Makefile) 中，`make test` 会无条件依次执行 `test-janux`、`test-jni` 与 `test-java`，因此**运行 `make test` 需要 JDK 11+**。如需在没有 JDK 的环境中仅运行 C 测试套件，请直接执行 `make test-janux`（或 `make -C janux test`）与 `make test-jni`。

---

## 构建 Android APK（免 Gradle）

[`Makefile`](../../Makefile) 会优先自动探测 `/nix/store` 下的 Android SDK 与 JDK 路径；在其他 Linux 发行版上通过环境变量显式指定即可：

```bash
# 1. 校验并编译多语言翻译表（仅需 JDK 11+）
make i18n

# 2. 编译宿主机 janux 并运行回归测试、C 桥接测试与 Java 单元测试（需 C 工具链 + JDK 11+）
make test

# 3. 编译 arm64-v8a Android 原生二进制（build/jni/arm64-v8a/*.so）
make android-bins

# 4. 打包并签名 APK（产物：build/oronix.apk；默认 BUILD_TYPE=release，传 BUILD_TYPE=debug 保留未剥离符号）
make apk \
  ANDROID_SDK_ROOT=/path/to/android-sdk \
  JAVA_HOME=/path/to/jdk-21 \
  NDK_BIN=/path/to/android-ndk/toolchains/llvm/prebuilt/linux-x86_64/bin

# 5. 安装到设备
adb install -r build/oronix.apk

# 6. 清理构建产物
make clean
```

> [!TIP]
> **构建可选伴生插件**：`Oronix KeyBridge`（`today.honkai.oronix.keybridge`，[`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)）与 `Oronix UsbBridge`（`today.honkai.oronix.usbbridge`，[`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge)）均维护在独立的免 Gradle / 免 NDK 仓库中。自行构建时请使用与 Oronix **同一套签名密钥**（`KEYSTORE_PROPERTIES=/path/to/keystore.properties make apk`），并运行 `make check-sync WMDROID_DIR=/path/to/oronix` 与 `make verify-apk ORONIX_MAIN_APK=/path/to/oronix/build/oronix.apk` 校验共享契约逐字节一致与同签名匹配。

### 可选构建与签名覆写变量

| 变量 | 默认值 / 行为 |
| :--- | :--- |
| `BUILD_TYPE` | `release`（剥离符号的 `.so`、压缩原生库、`R8 --release` 裁剪混淆并输出 `build/mapping.txt`、Zopfli）或 `debug`（保留未剥离符号、不压缩 `.so`、`d8 --debug`） |
| `USE_R8` | `BUILD_TYPE=release` 默认 `1`、`BUILD_TYPE=debug` 默认 `0`；传 `USE_R8=0` 可退回 `d8 --release` 对比或排障 |
| `BUILD_TOOLS` | 自动探测最新版本的 `$(ANDROID_SDK_ROOT)/build-tools/*` |
| `ANDROID_JAR` | 自动探测最新版本的 `$(ANDROID_SDK_ROOT)/platforms/android-*/android.jar` |
| `KEYSTORE_PROPERTIES` | 指向 `keystore.properties` 文件的路径（含 `storeFile`、`keyAlias`、`storePassword`、`keyPassword`） |
| `KEYSTORE` / `KEY_ALIAS` / `KEYSTORE_PASS` / `KEY_PASS` | 显式签名凭据（可替代 `KEYSTORE_PROPERTIES`） |

若未指定签名变量，`tools/sign-apk.sh` 会优先读取仓库根目录下的 `./keystore.properties`；若不存在，则自动生成并使用 `~/.android/debug.keystore`。

> [!NOTE]
> **CI 与 GitHub Releases（`.github/workflows/ci.yml`、`.github/workflows/release.yml`）**：两条工作流均会自动构建并验签 **Oronix 主包**的正式版与调试版 APK；推送 `v*` 标签（含正式版 `vX.Y.Z` 与 RC 预发布 `vX.Y.Z-rcN`）时自动发布 `oronix-<tag>.apk`、`oronix-<tag>-debug.apk` 及对应 `.sha256` 校验文件。可选的 **Oronix KeyBridge** 与 **Oronix UsbBridge** 伴生插件由独立仓库 [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard) 与 [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge) 使用同一正式签名密钥独立构建与发版。

---

## 独立构建 `janux` 与 Linux CLI 用法

`janux` 可在常规 `x86_64` 或 `aarch64` Linux 宿主机上零 Android SDK / JDK 依赖直接编译、测试与运行（编译期特性开关与详情见 [`janux/README.md`](../../janux/README.md)）：

```bash
make -C janux && make -C janux test
./janux/janux [--no-fake-root] [--user <name>] [--ro-root] [-w <guest_path>]... [-b host[:guest]]... <rootfs_dir> <guest_cmd> [args...]
```

带绑定挂载的使用示例：

```bash
./janux/janux -b "$HOME/nix:/nix" -b "$HOME/work:/mnt/work" ./work/nix-rootfs /bin/bash -l
```

---

## 运行测试与架构边界检查

| 命令 | 所需工具链 | 验证内容 |
| :--- | :--- | :--- |
| `make test` | C 工具链 + JDK 11+ | 完整测试套件：依次运行 `test-janux`、`test-jni` 与 `test-java` |
| `make test-janux` / `make -C janux test` | `gcc`、`readelf`、`make` | 编译 `janux`（校验 0 重定位、0 `PT_INTERP`）并运行全部 10 套 C 回归测试套件（`fs`、`proc`、`sig`、`sysv`、`execmod`、`android`、`vinput`、`vusb`、`mount`、`robind`） |
| `make -C janux test SUITE=<name>` | `gcc`、`readelf`、`make` | 仅运行单个 `janux` 测试套件（等价于 `./janux/test/run.sh --suite <name>`） |
| `make bench-janux` / `make -C janux bench` | `gcc`、`readelf`、`make` | 运行 `janux` 微基准测试（`./janux/test/run.sh --bench`，支持 `--markdown` / `--json`；详见 [性能基准测试](./benchmarks.md)） |
| `make test-jni` | `gcc`、`readelf`、`make` | 编译并运行全部 24 套宿主机 C 桥接测试（17 套 Wayland 含 `wl_protocol_conformance_test`、`wl_log_test`、`wl_opaque_region_test`、`wl_desktop_proto_test`、`wl_desktop_sink_test` 与 `wl_wm_ipc_test`、`wlgpu_sc`、`wlgpu_vk_mode`、`zinkkopper`、`vgbm`、`pabridge_latency`、`ptybridge`、`gpbridge`），并校验宿主机 `libzinkkopper_host.so` 与 `libvgbm_host.so` 具有 0 `DT_NEEDED` 与 0 Android / RELR 重定位 |
| `make test-java` | JDK 11+ | 执行 `./tools/check-arch.sh`、编译多语言资源表（`make i18n`），并以 `--release 11 -Xlint:deprecation` 运行全部 48 套纯 JVM Java 单元测试 |
| `./tools/check-arch.sh` | `bash`、`awk`、`python3` | 静态架构边界门禁，校验全部 8 项约束：包目录、根锚点、模块隔离、纯 JVM、零 AndroidX、Manifest / 无障碍卫生，以及 Agent 文档预算与存活性门禁（`tools/check-agents.py`） |
| `python3 -m unittest tools/test_check_agents.py tools/test_gen_release_manifest.py -v` | `python3` | 校验 Gate 8 Agent 文档门禁（`AGENTS.md`、`CLAUDE.md`、`.agents/maps/`）以及去中心化 `release-meta` Schema v1 清单生成、双语变更摘要提取、URL 白名单与防降级门禁 |
| `make sync-assets` | `python3`、同级 `../oronix-packages`（可选 `../oronix-gpu`） | 从 `ORONIX_PACKAGES_DIR` 同步离线兜底目录（`app/assets/{compat/app-recipes.json,presets-index.json,store-featured.json}`，当 `ORONIX_GPU_DIR` 存在时一并同步 `app/assets/gpu/rules-seed.json`），同时保持 `presets-index.json` 指向 `Era-Nova/oronix-packages` |

提交 Pull Request 前，请阅读 [`CONTRIBUTING.md`](../../CONTRIBUTING.md) 了解贡献流程与双授权条款、[`AGENTS.md`](../../AGENTS.md)（及其按需阅读的 `.agents/maps/` 模块地图）了解工程架构不变量，以及 [`app/i18n/README.md`](../../app/i18n/README.md) 了解多语言翻译校验规范。
