<!-- owns: app/java/today/honkai/oronix/distro/, app/java/today/honkai/oronix/store/, app/java/today/honkai/oronix/template/, app/assets/compat/ -->
<!-- tests: make test-java -->

# Nix, Distro, Package Store & Templates

## 1. Scope & Key Files

| Area | Path & Key Files |
| :--- | :--- |
| Distro & Provisioning | `app/java/today/honkai/oronix/distro/` — `Instance.java`, `InstanceStore.java`, `InstanceProvisioner.java`, `GithubFlakeFetcher.java`, `SharedNixStore.java`, `FlakeAssetSync.java`, `GuestFsSync.java`, `AppCatalog.java`, `AppCompatStore.java`, `AppCompatLogic.java`, `DesktopEntryLogic.java` |
| Package Store & Sources | `app/java/today/honkai/oronix/store/` — `StoreActivity.java`, `SourcesActivity.java`, `NixStoreRepo.java`, `NixStoreLogic.java`, `NixGcHelper.java`, `StorePrefs.java`, `StoreFeaturedStore.java`, `StoreFeaturedLogic.java`, `StoreBatchUpdateHelper.java`, `StorePackageDialog.java`, `StoreListAdapter.java` |
| Templates & Backup | `app/java/today/honkai/oronix/template/` — `TemplatesActivity.java`, `TemplateStore.java`, `TemplateApplyHelper.java`, `TemplateLogic.java`, `TemplateSourceLogic.java`, `BuiltinTemplates.java`, `ConfigBundleLogic.java`, `ConfigSyncStore.java`, `ConfigTransferHelper.java` |
| Core Nix & Archive Helpers | `app/java/today/honkai/oronix/core/` — `GuestCommandRunner.java`, `GuestConfigLogic.java`, `GuestPathResolver.java`, `MirrorLogic.java`, `GithubMirrorPolicy.java`, `NixCommonLogic.java`, `TarGzExtractor.java`, `TarGzLogic.java`, `PrefsStore.java`, `PosixFs.java`, `HttpClient.java` |
| Bundled Assets & Backup XML | `app/assets/compat/app-recipes.json`, `app/assets/presets-index.json`, `app/assets/store-featured.json`, `app/res/xml/backup_rules.xml`, `app/res/xml/data_extraction_rules.xml` |
| External Repo Contracts | `Era-Nova/oronix-packages` (`legacyPackages.<system>.bases.{desktop,cli}`, `compat/app-recipes.json`, `templates/index.json`, `#wm-niri`, `#usb-tools`, `#preset-<slug>`, `gpu-tools`, `store/index.json`, `store/featured.json`, `catalog/updates-v1.json`); `qrzbing/nur-packages` (`NixStoreLogic.QRZ_NUR_SOURCE_ID` + Honkai Attic cache + `store/index.json`) |

## 2. Runtime Flow & Contracts

### Shared `/nix`, Managed Bases & Guest Config Sync
- All Nix instances share `<filesDir>/nix` (`:/nix`, serialized by `SharedNixStore.NIX_LOCK`) and immutable `<filesDir>/gpu-guest` (`:/run/oronix/gpu:ro`).
- Each instance owns an isolated `inst.rootfsDir()` (`<filesDir>/instances/<id>`), profile `/nix/var/nix/profiles/oronix/<safeId>/profile`, and GC roots `/nix/var/nix/gcroots/oronix/<safeId>/{runtime,opengl-driver,fonts-conf,config}`.
- Oronix never generates per-instance `flake.nix` or `local.nix`; `InstanceProvisioner` evaluates `github:Era-Nova/oronix-packages#legacyPackages.<system>.bases.<profile>.{runtime,config[,fonts-conf,opengl-driver]}` (`desktop` includes Option A WSI libs in `/run/current-system/sw/share/nix-ld/lib` + `patchelf`; `cli` includes `unzip` + `patchelf`).
- Managed base installs pin the shared `base-oronix-packages` GC root and write the 40-hex commit SHA to `<rootfs>/etc/oronix/base-rev` (read via `O_NOFOLLOW` + size cap by `InstanceProvisioner.readInstanceBaseRev()`).
- `GuestFsSync` projects `$GC/config` to `/root/.local/state/oronix/config` and non-root `$HOME/.local/state/oronix/config` and writes instance `extraEnv` (`KEY=VALUE` / `!KEY` / `unset KEY`) to `/etc/oronix/instance-env.sh`.
- `zz-oronix-nix.sh`/`config-*` auto-source `profile.d/*.sh` (`GSETTINGS_BACKEND=keyfile`, `GTK_A11Y=none`, idempotent `user-dirs.dirs` + `set -eu`-safe `GuestConfigLogic.buildFallbackUserDirsProfile()` for pre-v0.5.7 instances, `applications.menu`).
- Shell init also sources `/etc/oronix/instance-env.sh` and zero-rebuild `${XDG_CONFIG_HOME:-$HOME/.config}/oronix/profile.sh` (`if [ -f ... ] && [ -r ... ]`).
- `AppCompatStore` + `AppCompatLogic` load `app/assets/compat/app-recipes.json` (APK fallback + Tier-1 `ETag` refresh, defaulting `wordcraft` to `WORDCRAFT_WAYLAND=1`) into `DesktopEntryLogic.buildLaunchScript()`.

### Host-Side GitHub Flake Prefetch & Custom GitHub PAT
- `GithubFlakeFetcher` prefetches `github:` archive tarballs via `PrefsStore.githubCandidateUrls` (default mirrors `hk.gh-proxy.org` and `gh-proxy.com`, retrying transient `502`/`503`/`504`) **outside** `SharedNixStore.NIX_LOCK`.
- Prefetch enforces a 64 MiB cap, `MirrorLogic.validateHttpRedirect()` (blocking HTTPS→HTTP downgrades and non-loopback→loopback SSRF), Gzip validation, and bounded commit-SHA probing (`TarGzLogic.extractGithubArchiveRev()`).
- `NIX_LOCK` is acquired only for `nix store prefetch-file --unpack --json`, canonical non-symlink verification (`<rootfs>/tmp` via `PosixFs.ensureSafeSubdir`, `unpackedDir`, `flake.nix`, `flake.lock`), and atomic GC-root pinning (`base-oronix-packages` for bases so Store's `nixpkgs-oronix-packages` is never clobbered).
- `GithubFlakeFetcher` preserves `?narHash=` on `lockedFlakeUrl`, verifies explicit 40-hex SHAs and historical `narHash` pins, falls back via `NixCommonLogic.fallbackRevFromStorePath()`, preserves `exit 137` and `extra-substituters` in `prefetchFlakeInputsLocked()`, and relaxes direct-fallback timeouts to 15s connect / 30s stalled.
- Custom GitHub PATs are stored in private `oronix_secrets` prefs excluded from `app/res/xml/backup_rules.xml` and `app/res/xml/data_extraction_rules.xml`.
- `MirrorLogic.buildNixConf()` appends `!include /etc/nix/oronix-access-tokens.conf` **after** `!include /etc/nix/nix.local.conf`; `GuestFsSync.syncGuestGithubToken()` writes `extra-access-tokens = github.com=<token>` via `PosixFs.writePrivateTextIfChanged(..., 0600)` (`O_NOFOLLOW`, deleted when cleared).

### Package Store Conflicts, Priorities & Config Bundles
- `SourcesActivity` unifies Built-in Nix Sources, Custom Nix Flake Sources, Template & Preset Sources, and Download Acceleration links; `StoreActivity` / `NixStoreRepo` handle installs, batch updates, and GC.
- `NixCommonLogic.parseProfileConflict()` parses `nix profile install`/`add` collisions (path, existing/new store paths & names, `remove` key, priority); `extractError()` retains bounded indented continuation lines after trailing `:`/`;`, and `GuestCommandRunner` logs the conflict summary to `AppLogStore`.
- `NixStoreLogic.parseManifestJson()` reads per-element `priority` (default 5); `computeCoexistPriorities()` computes collision-free `[preferNew, preferExisting]` bounds across the live profile (excluding `replaceKey`).
- `NixStoreRepo` throws `ProfileConflictException` for interactive resolution in `StorePackageDialog` (offline priority coexistence retries or conflict uninstall) and preserves non-default priorities across single/batch updates and rollbacks.
- `ConfigBundleLogic` (`schemaVersion: 1`) exports `kind: "instance"` (Share Mode stripping `proxy`, `binds`, `vkIcd`, secrets) and `kind: "backup"` (Full Migration normalizing `guestGpuMode` `pinned` → `default`, keeping `mesa`, strictly excluding `github_token`, Turnip/SysVK circuit-breakers, `rootfsPath`, `/nix` blobs, and `$HOME` files).
- Bundle import uses a categorized `UiKit` preview (SAF, HTTPS/GitHub Raw with mirror failover + SSRF checks, plus 1 Sync Target), never overwrites an existing rootfs, and calls `TemplateApplyHelper.applyPreReviewed()` (`official = false`, `allowVerifiedOronixGlue = true`).

## 3. Hard Invariants

- **`store/` isolation (Gate 4)**: `core`, `distro`, `gpu`, `display`, `input`, `x11`, `portal`, `platform`, `desktop`, and `usb` must NEVER import or reference `today.honkai.oronix.store.` (`tools/check-arch.sh`).
- **Zero on-phone compilation**: default installs run `nix build --dry-run` first and substitute via `--max-jobs 0`; NEVER combine `--max-jobs 1` with `--option fallback true`.
- **Closed Oronix glue allowlist**: `NixStoreLogic.isOnlyOronixGlueBuilds()` permits `--max-jobs 1 --offline` (after `--max-jobs 0` fetches deps) only for `oronix-preset-*`, `oronix-box64-*`, `oronix-wine*`, `oronix-gpu-{tools,info,smoke}`, `oronix-ai-tools`, `oronix-fonts.conf`, `builder.pl`, and `oronix-opengl-driver*`.
- **Managed base allowlist & zero-Nix GPU**: `MirrorLogic.buildManagedBaseInstallCmd()` limits offline builds to `oronix-{runtime,runtime-desktop,runtime-cli,opengl-driver,fonts.conf,config,config-desktop,config-cli,nix-ld-libraries,alsa-pulse}.drv` + `builder.pl.drv`.
- Guest GPU driver installation stays strictly zero-Nix (`/run/oronix/gpu:ro`).
- **Nix `--priority` syntax & rollback**: `buildInstallCmd`/`buildRestoreFlakeCmd`/`buildInstallStorePathCmd` must emit space-separated `--priority <N>` (NEVER `--priority=<N>`) and guard replacement installs after `remove` with an `OLD_PROF`-verified `nix profile rollback`.
- **Default flake pin alignment**: `NixStoreLogic.DEFAULT_REV`, `DEFAULT_NAR_HASH`, and `DEFAULT_STORE_PATH` must match `Era-Nova/oronix-packages/flake.lock` (checked by `NixStoreLogicTest`).
- **Strict per-hop GitHub PAT gate**: `HttpClient` and `CastWebStore` re-evaluate `GithubMirrorPolicy.shouldAttachGithubToken(cur)` on every redirect hop (`HttpClient.probeGithubRateLimit()` disables redirects).
- `Authorization: Bearer` attaches ONLY on direct HTTPS port-443 first-party GitHub hosts (`api.github.com`, `github.com`, `codeload.github.com`, `raw.githubusercontent.com`, `gist.githubusercontent.com`, no userinfo) — NEVER mirrors, HTTP, or presigned CDNs (`objects.githubusercontent.com`, `release-assets.githubusercontent.com`).
- **Third-party template source isolation**: `TemplateSourceLogic` caps custom catalogs at 16 (`<filesDir>/template-sources/<sourceId>.{json,etag}`), enforces `<sourceId>:<rawId>` anti-shadowing IDs, HTTPS-only + SSRF/userinfo rejection, and official-only quick-start/default.
- Third-party presets force `allowLocalBuild = false`, zero green-light auto-install, and a mandatory Review dialog with default-unchecked `customApps` and `extraEnv`/`extraArgs`.
- **Dangerous env & sensitive import review**: `AppCompatLogic` and `ConfigBundleLogic` hard-block dangerous env vars (`LD_PRELOAD`, `PATH`, `ORONIX_*`, etc.); bundle import leaves `customApps`, `extraEnv`/`extraArgs`, `networkAndSources`, and `hostBindsAndIcd` expanded verbatim and default-unchecked.
- **Deferred preset customizations**: separate `TemplateLogic.hasBaseInstanceSettings()` from `hasAppCustomizations()` so failed/cancelled package preflights never leave broken `code=127` launchers.
- Official preset loading (`InstanceStore.loadAndMigrate`, `TemplateLogic.readCustomApps()`) migrates legacy `vkcube-wayland` → `vkcube --wsi wayland` via `DesktopEntryLogic.migrateLegacyPresetCustomAppExec()` without modifying third-party catalogs.
- **`TarGzExtractor` / `TarGzLogic` containment**: enforce canonical root containment (`ensureParentInside`, `isInsideOrEqual`), `lstat` `S_ISREG` on hardlink fallbacks, and drain oversized (>1 MiB `MAX_META_BYTES`) PAX entries without desynchronizing tar framing.
- **Native `arm64-v8a` Runtime ABI**: `MirrorLogic.evaluateRuntimeAbi()` + `InstanceProvisioner.runtimeAbiStatus()` cross-check `Os.uname().machine`, `Build.SUPPORTED_64_BIT_ABIS`, and packaged `libjanux.so` ELF64 `e_machine`, blocking `x86_64`/translated emulators and missing `libjanux.so` before provisioning.
- **Lock ordering**: NEVER nest `GuestGpuStore.GUEST_GPU_LOCK`, `TurnipStore.HOST_TURNIP_LOCK`, or `HOST_SYSVK_LOCK` inside `SharedNixStore.NIX_LOCK`, and NEVER bypass `NIX_LOCK` for shared `/nix` writes.

## 4. Why & Footguns

- **Never download GitHub tarballs while holding `NIX_LOCK`**: network stalls would block every other instance's Nix operations; always prefetch archives first and enter `NIX_LOCK` only for store import and GC-root updates.
- **Never emit `--priority=<N>`**: Nix rejects the equals form at CLI parse time; always emit two tokens `--priority <N>`.
- **Keep `base-oronix-packages` distinct from `nixpkgs-oronix-packages`**: sharing one GC root allows Store index refreshes to clobber the managed base pin.
- **Isolate software Lavapipe ICDs from hardware shims**: `Instance.resolveEffectiveVkIcd()` falls back to `GuestConfigLogic.LVP_VK_ICD` (`lvp_icd.aarch64.json`) when no hardware pack is active (bypassing DRM-only `powervr_mesa`), while `isSoftwareVkIcdSpec()` strictly blocks Zink, `libzinkkopper.so`, Electron ANGLE-Vulkan, and `vGBM`.
- **Keep PATs out of `nix.conf`**: writing `extra-access-tokens` to `0600` `/etc/nix/oronix-access-tokens.conf` keeps secrets out of `ConfigEditorActivity` while preserving user overrides in `nix.local.conf`.

## 5. Verification

```bash
# Static architecture gates (incl. Gate 4 store/ isolation) + all 48 pure-JVM Java tests
make test-java

# Focused domain test runs (core, distro, store, template)
for cls in core.NixCommonLogicTest core.MirrorLogicTest core.GithubMirrorPolicyTest \
           core.GuestConfigLogicTest core.TarGzLogicTest distro.AppCompatLogicTest \
           distro.DesktopEntryLogicTest store.NixStoreLogicTest store.StoreFeaturedLogicTest \
           template.ConfigBundleLogicTest template.TemplateLogicTest template.TemplateSourceLogicTest; do
  java -cp build/test-classes "today.honkai.oronix.$cls"
done
```
