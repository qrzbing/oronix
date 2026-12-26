<!-- owns: app/java/today/honkai/oronix/ui/, app/i18n/ -->
<!-- tests: make i18n && make test-java -->

# UI, Settings Information Architecture & i18n

## 1. Scope & Key Files

| Area | Path & Key Files |
| :--- | :--- |
| Root Anchors & i18n | `app/java/today/honkai/oronix/MainActivity.java`, `app/java/today/honkai/oronix/I18n.java`, `app/java/today/honkai/oronix/I18nAndroid.java` |
| UI Primitives & Async | `app/java/today/honkai/oronix/ui/` — `OronixActivity.java`, `UiKit.java`, `FormBuilder.java`, `SelectionDialog.java`, `AsyncActionRunner.java`, `GuideBanners.java`, `WindowSizePickerView.java` |
| Global Settings & Search | `app/java/today/honkai/oronix/ui/` — `SettingsSectionActivity.java`, `SettingsAppSection.java`, `SettingsDisplaySection.java`, `SettingsInputSection.java`, `SettingsNetworkSection.java`, `SettingsSystemSection.java`, `SettingsUsbSection.java`, `SettingsSearchLogic.java`, `KeyRecorderDialog.java` |
| Instance & Tool Screens | `app/java/today/honkai/oronix/ui/` — `InstanceDetailActivity.java`, `InstanceSettingsActivity.java`, `InstanceAppDialogs.java`, `CreateInstanceActivity.java`, `ComponentsActivity.java`, `MirrorsActivity.java`, `ConfigEditorActivity.java`, `LogActivity.java`, `RunningTasksDialog.java` |
| Modular i18n Tables | `app/i18n/README.md`, `app/i18n/en/` (`_meta.json` + 9 domain JSONs), `app/i18n/zh-CN/` (`_meta.json` + 9 domain JSONs), `tools/I18nCompiler.java` |
| Pure-JVM Tests | `app/test/today/honkai/oronix/I18nTest.java`, `app/test/today/honkai/oronix/ui/SettingsSearchLogicTest.java` |

## 2. Runtime Flow & Contracts

### Global Settings (7 Sections) & Live Search
- `MainActivity` organizes Global Settings into 7 concise LSPosed-style sections: **1. Appearance**, **2. Window & Display**, **3. Input & Keyboard**, **4. Components, Drivers & Extensions**, **5. Network, Mirrors & Sources**, **6. Instance Defaults & Data**, and **7. Service, Permissions & About**.
- A persistent top live search bar queries `SettingsSearchLogic.buildDefaultCatalog()` (34 primary targets plus deep sub-settings with bilingual EN/`zh-CN` new and legacy aliases) and routes taps via `MainActivity.openSettingsSearchTarget()`.
- `SettingsSectionActivity` renders each `SECTION_*` subpage through `SettingsAppSection`, `SettingsDisplaySection`, `SettingsInputSection`, `SettingsNetworkSection`, `SettingsSystemSection`, and `SettingsUsbSection` using `FormBuilder` and `UiKit`.

### Instance Screens, Flow Chips & Actionable Badges
- Home cards and `InstanceDetailActivity`'s hero use `UiKit.flowRow()` (`UiKit.FlowLayout`) + `ChipLinearLayout` so multi-chip status bars wrap cleanly without ellipsizing pills.
- Clickable GPU and status chips (`UiKit.clickableGpuChip` / `UiKit.clickableMetaChip`) route directly to fix/management screens via pure-JVM `TurnipLogic.gpuBadgeClickTarget()` and `isGpuStateActionNeeded()`.
- `InstanceSettingsActivity` provides a unified 5-section instant-save page: **Tools**, **General & Environment**, **Graphics/Display/Compat**, **Maintenance & Backup** (including **Update Base & Default Config** via `InstanceProvisioner.updateManagedBase()`), and **Danger Zone**.
- `ConfigEditorActivity` places `${XDG_CONFIG_HOME:-$HOME/.config}/oronix/profile.sh` first for zero-rebuild per-instance shell customization.

### Off-Thread Work & Modular i18n Compilation
- `AsyncActionRunner.runAsync()` and `runWithProgress()` execute blocking work (logcat, `/proc`, `ApplicationExitInfo`, EGL/Vulkan probes, file I/O, network/Nix calls) on a worker `ThreadPoolExecutor` and post results safely back to the UI thread.
- `tools/I18nCompiler.java` reads `app/i18n/en/` and `app/i18n/zh-CN/` (`_meta.json` + 9 modules: `common`, `main`, `instance`, `settings`, `nix_store`, `templates`, `turnip`, `wayland`, `reliability`) and validates keys and `printf` specifiers against canonical `en/`.
- Compilation emits `build/gen/today/honkai/oronix/S.java` (compile-time `int` IDs) plus `build/i18n-assets/i18n/index.tsv` and `<tag>.txt`, which `I18nAndroid` loads into pure-JVM `I18n`.

## 3. Hard Invariants

- **Zero AndroidX & zero legacy widgets (Gate 6)**: `androidx.*`, `android.app.AlertDialog`, and `android.widget.Spinner` are forbidden across `app/java` (`tools/check-arch.sh`); always use `UiKit` (`styledDialog`, `styledConfirmDialog`, `SelectionDialog`, `FormBuilder`) and compile cleanly under `--release 11 -Xlint:deprecation`.
- **Root anchor & pure-JVM boundaries (Gates 2 & 5)**: `MainActivity` stays pinned in `today.honkai.oronix`; `I18n` and `SettingsSearchLogic` must contain zero `android.*` references.
- **Strict App vs. Instance scope**: Android app-wide permissions (All Files Access, Notifications, Battery Optimization, Shortcut Permissions, Phantom Process Limit) belong ONLY in Global Settings (`SettingsSectionActivity.SECTION_PERMISSIONS`), never per-instance.
- `InstanceSettingsActivity` owns only per-instance tools, overrides, base maintenance/backup, and destructive actions.
- **Zero duplicate entry points & instant-save screens**: never duplicate on-screen actions (e.g., Terminal in Hero, Package Store in Apps bar) inside top-bar menus.
- **Categorized full-page rule**: any settings/management surface with >5 actions must be a full `OronixActivity` + `FormBuilder` categorized-card screen with instant-save rows and scroll-position preservation across `render()` — never sprawling multi-field dialogs or uncategorized `PopupMenu`s.
- **Concise LSPosed-style layout**: omit decorative leading row icons on settings lists; keep each card focused (2–6 cohesive rows; never mix Appearance, Window, Input, and Portal).
- **Lean row copy**: when a navigation row already shows a self-explanatory right-hand summary value, omit its subtitle (`null`) or keep it to one concise line; move technical explanations and security warnings into the dedicated subpage (`SECTION_COMPAT`, `SECTION_PERMISSIONS`).
- **Clear settings domain boundaries**: `SECTION_IME_MODE` owns soft-keyboard layout only; `SECTION_KEYBINDINGS` groups local physical keyboard mode, shortcuts, key remapping, and KeyBridge; `SECTION_COMPAT` groups rendering/sandbox/clipboard toggles; `SECTION_ABOUT` holds host/kernel/PID diagnostics.
- **Flow chips & subtle watermarks**: always use `UiKit.flowRow()` (`FlowLayout`) + `ChipLinearLayout` for multi-chip rows and keep card watermarks low-alpha (`0.16f`) for light/dark readability.
- **Modular i18n parity**: never create single-file `<lang>.json` (rejected by `tools/I18nCompiler.java`); keep keys and `printf` format specifiers 100% synced between `app/i18n/en/` and `app/i18n/zh-CN/` (`requireComplete`) and prune zero-referenced keys symmetrically.

## 4. Why & Footguns

- **Mandatory Search Index & Doc-Sync checklist** (run whenever adding, renaming, moving, or removing settings):
  - Update `SettingsSearchLogic.buildDefaultCatalog()` (EN + `zh-CN` titles, deep sub-settings, bilingual aliases), `MainActivity.openSettingsSearchTarget()`, `SettingsSearchLogicTest`, and `app/i18n/en/` + `app/i18n/zh-CN/` JSONs (`main.json`, `settings.json`, `instance.json`).
  - Register any new pure-JVM `*Logic` class in both `tools/check-arch.sh` (`PURE_JVM_FILES`) and `Makefile` (`test-java`).
  - Sync paired EN + `docs/zh-CN/` docs by domain: architecture/counts → `AGENTS.md`, `docs/architecture.md`, `docs/zh-CN/architecture.md`, `docs/building.md`, `docs/zh-CN/building.md`.
  - Sync permissions/quick start → `README.md`, `README_zh.md`, `docs/getting-started.md`, `docs/zh-CN/getting-started.md`.
  - Sync input/casting → `docs/keyboard-and-ime.md`, `docs/zh-CN/keyboard-and-ime.md`, `docs/desktop-and-casting.md`, `docs/zh-CN/desktop-and-casting.md`.
  - Sync GPU/security → `docs/gpu-acceleration.md`, `docs/zh-CN/gpu-acceleration.md`, `docs/security-and-limitations.md`, `docs/zh-CN/security-and-limitations.md`.
  - Leave historical archives untouched (`CHANGELOG.md` past `## v*` entries, `docs/comparisons/`) and grep `AGENTS.md`, `README.md`, `README_zh.md`, and `docs/` for stale EN/`zh-CN` setting names before committing.
- **Never run blocking I/O on the UI thread**: `/proc` scans, logcat reads, `ApplicationExitInfo`, EGL/Vulkan probes, and Nix calls must always run inside `AsyncActionRunner`.
- **`S.class` is intentionally stripped before R8/D8**: all `S.*` fields are compile-time `static final int` constants inlined by `javac`, so `Makefile` removes `S.class` to save DEX space.

## 5. Verification

```bash
# Validate EN/zh-CN key & printf parity and regenerate S.java + i18n assets
make i18n

# Static architecture gates (incl. Gate 6 zero AndroidX/AlertDialog/Spinner) + all 48 Java tests
make test-java

# Focused i18n & settings search tests
java -cp build/test-classes today.honkai.oronix.I18nTest
java -cp build/test-classes today.honkai.oronix.ui.SettingsSearchLogicTest
```
