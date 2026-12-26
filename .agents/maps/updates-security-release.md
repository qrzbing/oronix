<!-- owns: .github/, app/AndroidManifest.xml, app/proguard-rules.pro -->
<!-- tests: python3 -m unittest tools/test_gen_release_manifest.py -v && make test-java -->

# Updates, Security Hygiene & Release Pipeline

## 1. Scope & Key Files

| Area | Path & Key Files |
| :--- | :--- |
| Update Hub & Installer | `app/java/today/honkai/oronix/platform/UpdateHubStore.java`, `app/java/today/honkai/oronix/platform/CompanionApkInstaller.java`, `app/java/today/honkai/oronix/core/CompanionPackageVerifier.java`, `app/java/today/honkai/oronix/core/UpdateManifestLogic.java`, `app/java/today/honkai/oronix/core/ComponentHubLogic.java`, `app/java/today/honkai/oronix/ui/ComponentsActivity.java` |
| Version Anchors (3 files) | `app/AndroidManifest.xml`, `app/java/today/honkai/oronix/core/MirrorLogic.java` (`DEFAULT_USER_AGENT`), `app/java/today/honkai/oronix/ui/OronixActivity.java` (`FALLBACK_VERSION`) |
| Manifest, Backup & R8 | `app/AndroidManifest.xml`, `app/proguard-rules.pro`, `app/res/xml/backup_rules.xml`, `app/res/xml/data_extraction_rules.xml`, `app/assets/gpu/rules-seed.json`, `app/assets/compat/app-recipes.json`, `app/assets/presets-index.json` |
| Release Tools & CI | `tools/gen-release-manifest.py`, `tools/test_gen_release_manifest.py`, `tools/verify-dex-contracts.py`, `.github/workflows/ci.yml`, `.github/workflows/release.yml`, `.github/actions/setup-android/action.yml`, `CHANGELOG.md` |
| Pure-JVM Tests | `app/test/today/honkai/oronix/core/UpdateManifestLogicTest.java`, `app/test/today/honkai/oronix/core/ComponentHubLogicTest.java` |

## 2. Runtime Flow & Contracts

### 3-Tier Update Policy (`ComponentHubLogic.UpdateTier` & `UpdateHubStore`)
- **Tier 1 (`SILENT_DATA`)**: `compat/app-recipes.json`, signed `Era-Nova/oronix-gpu` `catalog/v2/index.json` + `.sig`, and `presets-index.json` refresh silently via `ETag` on passive checks.
- GPU catalog v2 verification checks pinned ECDSA P-256 `k1`/`k2` keys, canonical Base64/ASN.1 DER, `catalogSeq` anti-rollback, identity-encoded `.sig` fetch, and offline `app/assets/gpu/rules-seed.json`.
- **Tier 2 (`NOTIFY_BINARY`)**: `oronix`, `keybridge`, `usbbridge`, `aquicast`, `gpu_driver`, and `managed_base` check metadata passively and NEVER auto-download binaries.
- APK components read decentralized single-hop `raw.githubusercontent.com/Era-Nova/<repo>/release-meta/release-manifest.json` with `ETag` 304, `O_NOFOLLOW` `0600` private caches, strict `id`/`packageName`/32 KiB (`MAX_SINGLE_MANIFEST_BYTES`) validation, and installed-only passive companion checks.
- `UpdateManifestLogic.selectPreferredPackageRelease()` falls back cleanly to legacy `updates-v1.json`; UI alerts (dismissible Home banner + Settings dot) appear ONLY for already-installed components with unskipped updates.
- **Tier 3 (`MANUAL_STORE`)**: Nix Package Store stays strictly manual.
- `UpdateHubStore.maybeRunPassiveRefreshAsync()` enforces the auto-check toggle, Wi-Fi/unmetered default, 12h cooldown (`DEFAULT_PASSIVE_COOLDOWN_MS`), non-overlapping `PASSIVE_RUNNING`, silent 404/network/parse handling, and lock-free coalesced off-thread snapshot builds (`SNAPSHOT_DIRTY` + monotonic `SNAPSHOT_SEQ`).

### Verified Self-Update & Companion APK Installer
- `CompanionApkInstaller` (`REQUEST_INSTALL_PACKAGES`) restricts download URLs to `https://github.com/Era-Nova/` and `https://raw.githubusercontent.com/Era-Nova/` (plus legacy `qrzbing/` during org migration), enforcing HTTPS-only non-loopback checks, `MirrorLogic.validateHttpRedirect()`, and per-hop `GithubMirrorPolicy.shouldAttachGithubToken()`.
- Downloads enforce a 64 MiB cap (`MAX_APK_BYTES`), `O_NOFOLLOW` `0700` staging, and constant-time streaming SHA-256 verification.
- Pre-install verification (`CompanionPackageVerifier` via `getPackageArchiveInfo(GET_SIGNING_CERTIFICATES)`) rejects multi-signer APKs and checks exact `packageName`, `versionCode >= expectedMinVersionCode` (no host self-downgrade), and sole-signer SHA-256 match (`KeyBridgeVerifier`/`UsbBridgeVerifier` delegate to it).
- Verified APKs stream via `O_RDONLY | O_NOFOLLOW` into `PackageInstaller.Session` with an explicit-package mutable `PendingIntent`, `RECEIVER_NOT_EXPORTED` on API 33+, `abandonSession()` on error/cancel, and unconditional staging cleanup in `finally`.

### RC Pre-Release (`vX.Y.Z-rcN`) & Formal Release (`vX.Y.Z`) Workflow
- Rolling `prerelease` tags are retired; every pre-release uses a SemVer RC tag `vX.Y.Z-rcN` targeting the **next** version (never suffix an already-released version like `v0.5.9-1` because SemVer sorts `0.5.9-1 < 0.5.9`).
- **RC Pre-release (`vX.Y.Z-rcN`)**:
  - Strictly increment `android:versionCode` (+1 on each RC and +1 again on the final release for in-place `v0.5.9 → rc1 → rc2 → v0.5.10` upgrades).
  - Set `versionName="X.Y.Z-rcN"` in all 3 files: `app/AndroidManifest.xml`, `MirrorLogic.DEFAULT_USER_AGENT`, and `OronixActivity.FALLBACK_VERSION`.
  - Do NOT rename `## Unreleased`, add `## vX.Y.Z-rcN` to `CHANGELOG.md`, or update `updates-v1.json`; commit `chore: bump version to X.Y.Z-rcN`, tag `vX.Y.Z-rcN`, and push.
  - `.github/workflows/release.yml` marks the GitHub Release `--prerelease` (auto-grouped `feat`/`fix` commits since previous tag), skips `release-meta`, and posts `#oronix #prerelease` + Debug APK to the Telegram dev group.
- **Formal Release (`vX.Y.Z`)**:
  - Strictly increment `android:versionCode` and set `versionName="X.Y.Z"` in the same 3 files.
  - Promote `## Unreleased` in `CHANGELOG.md` to `## vX.Y.Z (YYYY-MM-DD)` in concise 2-level bilingual format (`- 概括内容` / `  - 细节`); optionally run `make sync-assets`.
  - Commit, tag `vX.Y.Z`, and push → `release.yml` validates tag vs `AndroidManifest.xml`, runs `make test` + `tools/test_gen_release_manifest.py`, signs release & debug APKs, generates `release-manifest.json` via `tools/gen-release-manifest.py`, and publishes GitHub Release (`Latest`).
  - `release.yml` then updates the orphan `release-meta` branch guarded by `--check-downgrade-against` (exit code 10 skips downgrade cleanly), notifies Telegram formal channel (`#oronix #release` + Release APK) & dev group (`#oronix #debug` + Debug APK), and writes an advisory offline asset freshness table in Step Summary.

## 3. Hard Invariants

- **Zero Accessibility & zero USB permissions (Gate 7)**: `app/AndroidManifest.xml` and built `build/oronix.apk` must declare ZERO `BIND_ACCESSIBILITY_SERVICE` / `AccessibilityService` and ZERO USB permissions — only `<queries>` for `today.honkai.oronix.keybridge` and `today.honkai.oronix.usbbridge`.
- **Cloud/device backup exclusions**: `app/res/xml/backup_rules.xml` and `app/res/xml/data_extraction_rules.xml` must exclude `oronix_secrets.xml`, `instances`, `shared_ssh`, and `ssh_keys`.
- **R8 & DEX contract gates**: `app/proguard-rules.pro` and `tools/verify-dex-contracts.py` must preserve every Manifest component (`<init>()V`), all 4 JNI anchors + native methods, and every C→Java `GetStaticMethodID` callback (`wl_cb.c`, `pabridge.c`, `gpbridge.c`).
- **Companion APK isolation**: `Era-Nova/oronix-keyboard` and `Era-Nova/oronix-usbbridge` enforce zero-network/permission/DEX gates, share Oronix's release signing certificate, and verify vendored contract sync via `make check-sync`.
- **2-level `CHANGELOG.md` discipline**: append ongoing changes under `## Unreleased` (`### 中文` / `### English`, `- 概括内容` / `  - 细节`) without rewriting past `## v*` entries or adding RC sections.
- Keep top-level `- ...` bullets short and user-readable: `release.yml` and `oronix-tg-webhook` strip indented sub-bullets so Telegram messages never truncate mid-sentence.

## 4. Why & Footguns

- **Lock-free snapshot coalescing in `UpdateHubStore`**: always invalidate via `SNAPSHOT_DIRTY` and publish via monotonic `SNAPSHOT_SEQ` off-thread so `MainActivity` / `ComponentsActivity` never stall on PackageManager or SHA-256 disk I/O.
- **All 3 version files must match the tag**: `.github/workflows/release.yml` aborts if `v*` tag mismatches `android:versionName` in `app/AndroidManifest.xml`, and forgetting `MirrorLogic.DEFAULT_USER_AGENT` or `OronixActivity.FALLBACK_VERSION` causes version drift.
- **Never bypass `--check-downgrade-against`**: re-running CI on an older stable tag makes `tools/gen-release-manifest.py` exit `10` so `release-meta` never rolls newer users backward.
- **Legacy `updates-v1.json` role**: `Era-Nova/oronix-packages/catalog/updates-v1.json` is needed only as a bridge for `<= v0.5.9` installs and `Managed Base` metadata.
- **Clean up failed `PackageInstaller` sessions**: always call `abandonSession()` on error/cancel and delete staged APK files in `finally` to avoid Android session-quota exhaustion.

## 5. Verification

```bash
# Schema v1 release-manifest generator, URL allowlist, CHANGELOG extractor & anti-downgrade tests
python3 -m unittest tools/test_gen_release_manifest.py -v

# Static architecture gates (incl. Gate 7 Manifest Accessibility hygiene) + Update/ComponentHub tests
make test-java
java -cp build/test-classes today.honkai.oronix.core.UpdateManifestLogicTest
java -cp build/test-classes today.honkai.oronix.core.ComponentHubLogicTest
```
