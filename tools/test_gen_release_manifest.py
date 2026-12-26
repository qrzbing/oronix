#!/usr/bin/env python3
"""Pure Python stdlib unit tests for tools/gen-release-manifest.py."""

from __future__ import annotations

import hashlib
import importlib.util
import json
import os
import re
import subprocess
import sys
import tempfile
import unittest

TOOLS_DIR = os.path.dirname(os.path.abspath(__file__))
SCRIPT_PATH = os.path.join(TOOLS_DIR, "gen-release-manifest.py")


def _load_module():
    spec = importlib.util.spec_from_file_location("gen_release_manifest", SCRIPT_PATH)
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


MOD = _load_module()


def _write_manifest_xml(path: str, pkg: str, ver_code: str, ver_name: str, extra_meta: str = "") -> None:
    xml = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android"\n'
        f'    package="{pkg}"\n'
        f'    android:versionCode="{ver_code}"\n'
        f'    android:versionName="{ver_name}">\n'
        "    <application>\n"
        f"{extra_meta}"
        "    </application>\n"
        "</manifest>\n"
    )
    with open(path, "w", encoding="utf-8") as f:
        f.write(xml)


class GenReleaseManifestTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = self.tmp.name
        self.manifest_path = os.path.join(self.root, "AndroidManifest.xml")
        self.apk_path = os.path.join(self.root, "oronix-v0.5.10.apk")
        self.apk_bytes = b"PK\x03\x04dummy-oronix-release-apk-payload" * 16
        with open(self.apk_path, "wb") as f:
            f.write(self.apk_bytes)
        self.expected_sha = hashlib.sha256(self.apk_bytes).hexdigest()
        _write_manifest_xml(self.manifest_path, "today.honkai.oronix", "29", "0.5.10")

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def _run_cli(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [sys.executable, SCRIPT_PATH, *args],
            capture_output=True,
            text=True,
            check=False,
        )

    def test_schema_compliance_and_hash(self) -> None:
        out_path = os.path.join(self.root, "build", "release-manifest.json")
        res = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", self.apk_path,
            "--tag", "v0.5.10",
            "--repo-url", "https://github.com/Era-Nova/oronix/",
            "--id", "oronix",
            "--output", out_path,
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        with open(out_path, "r", encoding="utf-8") as f:
            data = json.load(f)

        self.assertEqual(data["schemaVersion"], 1)
        self.assertRegex(data["generatedAt"], r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$")
        self.assertRegex(data["date"], r"^\d{4}-\d{2}-\d{2}$")
        self.assertEqual(data["date"], data["generatedAt"][:10])
        self.assertEqual(data["id"], "oronix")
        self.assertEqual(data["packageName"], "today.honkai.oronix")
        self.assertEqual(data["versionCode"], 29)
        self.assertEqual(data["versionName"], "0.5.10")
        self.assertEqual(data["sha256"], self.expected_sha)
        self.assertEqual(data["sizeBytes"], len(self.apk_bytes))
        self.assertEqual(
            data["apkUrl"],
            "https://github.com/Era-Nova/oronix/releases/download/v0.5.10/oronix-v0.5.10.apk",
        )
        self.assertEqual(
            data["releaseUrl"],
            "https://github.com/Era-Nova/oronix/releases/tag/v0.5.10",
        )
        self.assertEqual(data["minHostVersionCode"], 0)
        self.assertEqual(data["protocolVersion"], 0)
        self.assertEqual(data["summary"], {"en": "Oronix v0.5.10", "zh-CN": "Oronix v0.5.10"})
        self.assertLessEqual(os.path.getsize(out_path), MOD.MAX_SINGLE_MANIFEST_BYTES)

    def test_companion_metadata_extraction(self) -> None:
        usb_manifest = os.path.join(self.root, "UsbManifest.xml")
        usb_apk = os.path.join(self.root, "oronix-usbbridge-v1.0.0.apk")
        with open(usb_apk, "wb") as f:
            f.write(b"PK\x03\x04usbbridge")
        _write_manifest_xml(
            usb_manifest,
            "today.honkai.oronix.usbbridge",
            "1",
            "1.0.0",
            extra_meta=(
                '        <meta-data android:name="today.honkai.oronix.usbbridge.PROTOCOL_VERSION" '
                'android:value="1" />\n'
            ),
        )
        out_path = os.path.join(self.root, "usb-release.json")
        res = self._run_cli(
            "--manifest", usb_manifest,
            "--apk", usb_apk,
            "--tag", "v1.0.0",
            "--repo-url", "https://github.com/Era-Nova/oronix-usbbridge",
            "--id", "usbbridge",
            "--min-host-version-code", "28",
            "--protocol-meta-key", "today.honkai.oronix.usbbridge.PROTOCOL_VERSION",
            "--output", out_path,
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        with open(out_path, "r", encoding="utf-8") as f:
            data = json.load(f)
        self.assertEqual(data["id"], "usbbridge")
        self.assertEqual(data["packageName"], "today.honkai.oronix.usbbridge")
        self.assertEqual(data["minHostVersionCode"], 28)
        self.assertEqual(data["protocolVersion"], 1)
        self.assertEqual(data["summary"]["en"], "Oronix UsbBridge v1.0.0")

    def test_changelog_bilingual_extraction_and_fallback(self) -> None:
        cl_path = os.path.join(self.root, "CHANGELOG.md")
        with open(cl_path, "w", encoding="utf-8") as f:
            f.write(
                "# Changelog\n\n"
                "## v0.5.10 (2026-12-26)\n\n"
                "### 中文\n\n"
                "#### 新增功能\n"
                "- **支持原生 USB OTG 透传与 [热插拔](https://example.com)**：\n"
                "  - 详细子项不应进入摘要\n"
                "- 第二条不应覆盖第一条\n\n"
                "### English\n\n"
                "#### Added\n"
                "- **Add native `USB OTG` passthrough and hotplug**:\n"
                "  - Indented sub-bullet skipped\n"
                "- Second bullet ignored\n\n"
                "## v0.5.9 (2026-12-25)\n"
                "- Older release bullet\n"
            )

        out_path = os.path.join(self.root, "cl-out.json")
        res = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", self.apk_path,
            "--tag", "v0.5.10",
            "--repo-url", "https://github.com/Era-Nova/oronix",
            "--id", "oronix",
            "--changelog", cl_path,
            "--output", out_path,
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        with open(out_path, "r", encoding="utf-8") as f:
            data = json.load(f)
        self.assertEqual(data["summary"]["en"], "Add native USB OTG passthrough and hotplug")
        self.assertEqual(data["summary"]["zh-CN"], "支持原生 USB OTG 透传与 热插拔")

        # Monolingual section falls back cleanly for both languages
        _write_manifest_xml(self.manifest_path, "today.honkai.oronix", "27", "0.5.9")
        out_mono = os.path.join(self.root, "cl-mono.json")
        res_mono = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", self.apk_path,
            "--tag", "v0.5.9",
            "--repo-url", "https://github.com/Era-Nova/oronix",
            "--id", "oronix",
            "--changelog", cl_path,
            "--output", out_mono,
        )
        self.assertEqual(res_mono.returncode, 0, res_mono.stderr)
        with open(out_mono, "r", encoding="utf-8") as f:
            mono = json.load(f)
        self.assertEqual(mono["summary"], {"en": "Older release bullet", "zh-CN": "Older release bullet"})

        # Missing section (e.g. RC tag) falls back to "Oronix <tag>"
        _write_manifest_xml(self.manifest_path, "today.honkai.oronix", "28", "0.5.10-rc2")
        out_rc = os.path.join(self.root, "cl-rc.json")
        res_rc = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", self.apk_path,
            "--tag", "v0.5.10-rc2",
            "--repo-url", "https://github.com/Era-Nova/oronix",
            "--id", "oronix",
            "--changelog", cl_path,
            "--output", out_rc,
        )
        self.assertEqual(res_rc.returncode, 0, res_rc.stderr)
        with open(out_rc, "r", encoding="utf-8") as f:
            rc = json.load(f)
        self.assertEqual(rc["summary"], {"en": "Oronix v0.5.10-rc2", "zh-CN": "Oronix v0.5.10-rc2"})

    def test_explicit_summary_overrides_changelog(self) -> None:
        cl_path = os.path.join(self.root, "CHANGELOG.md")
        with open(cl_path, "w", encoding="utf-8") as f:
            f.write("## v0.5.10\n- From changelog\n")
        out_path = os.path.join(self.root, "explicit.json")
        res = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", self.apk_path,
            "--tag", "v0.5.10",
            "--repo-url", "https://github.com/Era-Nova/oronix",
            "--id", "oronix",
            "--changelog", cl_path,
            "--summary-en", "Explicit EN summary",
            "--summary-zh", "显式中文摘要",
            "--output", out_path,
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        with open(out_path, "r", encoding="utf-8") as f:
            data = json.load(f)
        self.assertEqual(data["summary"], {"en": "Explicit EN summary", "zh-CN": "显式中文摘要"})

    def test_downgrade_detection_and_exit_codes(self) -> None:
        existing_higher = os.path.join(self.root, "existing-higher.json")
        existing_equal = os.path.join(self.root, "existing-equal.json")
        existing_lower = os.path.join(self.root, "existing-lower.json")
        with open(existing_higher, "w", encoding="utf-8") as f:
            json.dump({"schemaVersion": 1, "versionCode": 30}, f)
        with open(existing_equal, "w", encoding="utf-8") as f:
            json.dump({"schemaVersion": 1, "versionCode": 29}, f)
        with open(existing_lower, "w", encoding="utf-8") as f:
            json.dump({"schemaVersion": 1, "versionCode": 28}, f)

        # Generate mode: existing 30 > new 29 -> exit 10 and do not write output
        out_skip = os.path.join(self.root, "skip.json")
        res_skip = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", self.apk_path,
            "--tag", "v0.5.10",
            "--repo-url", "https://github.com/Era-Nova/oronix",
            "--id", "oronix",
            "--output", out_skip,
            "--check-downgrade-against", existing_higher,
        )
        self.assertEqual(res_skip.returncode, 10)
        self.assertFalse(os.path.exists(out_skip))

        # Generate mode: existing 29 == new 29 -> exit 0 and writes output
        out_eq = os.path.join(self.root, "eq.json")
        res_eq = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", self.apk_path,
            "--tag", "v0.5.10",
            "--repo-url", "https://github.com/Era-Nova/oronix",
            "--id", "oronix",
            "--output", out_eq,
            "--check-downgrade-against", existing_equal,
        )
        self.assertEqual(res_eq.returncode, 0, res_eq.stderr)
        self.assertTrue(os.path.isfile(out_eq))

        # Check-only mode via --new-manifest: existing 30 > new 29 -> exit 10
        res_check_skip = self._run_cli(
            "--new-manifest", out_eq,
            "--check-downgrade-against", existing_higher,
        )
        self.assertEqual(res_check_skip.returncode, 10)

        # Check-only mode via --new-manifest: existing 28 <= new 29 -> exit 0
        res_check_ok = self._run_cli(
            "--new-manifest", out_eq,
            "--check-downgrade-against", existing_lower,
        )
        self.assertEqual(res_check_ok.returncode, 0, res_check_ok.stderr)

        # UTF-8 BOM-prefixed existing manifest with higher versionCode still triggers exit 10
        existing_bom = os.path.join(self.root, "existing-bom.json")
        with open(existing_bom, "wb") as f:
            f.write(b"\xef\xbb\xbf" + b'{"schemaVersion": 1, "versionCode": 31}')
        res_bom = self._run_cli(
            "--new-manifest", out_eq,
            "--check-downgrade-against", existing_bom,
        )
        self.assertEqual(res_bom.returncode, 10)

    def test_malformed_and_missing_existing_manifest_allows_proceed(self) -> None:
        cases = [
            ("missing.json", None),
            ("empty.json", ""),
            ("bad-json.json", "{not valid json"),
            ("array.json", "[1, 2, 3]"),
            ("missing-vc.json", '{"schemaVersion": 1}'),
            ("bool-vc.json", '{"schemaVersion": 1, "versionCode": true}'),
            ("str-vc.json", '{"schemaVersion": 1, "versionCode": "999"}'),
            ("zero-vc.json", '{"schemaVersion": 1, "versionCode": 0}'),
        ]
        for fname, content in cases:
            existing = os.path.join(self.root, fname)
            if content is not None:
                with open(existing, "w", encoding="utf-8") as f:
                    f.write(content)
            out_path = os.path.join(self.root, f"out-{fname}")
            res = self._run_cli(
                "--manifest", self.manifest_path,
                "--apk", self.apk_path,
                "--tag", "v0.5.10",
                "--repo-url", "https://github.com/Era-Nova/oronix",
                "--id", "oronix",
                "--output", out_path,
                "--check-downgrade-against", existing,
            )
            self.assertEqual(res.returncode, 0, f"case {fname} failed: {res.stderr}")
            self.assertTrue(os.path.isfile(out_path))

    def test_validation_errors(self) -> None:
        out_path = os.path.join(self.root, "bad.json")

        # 1. Untrusted repo URL rejected
        res = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", self.apk_path,
            "--tag", "v0.5.10",
            "--repo-url", "https://github.com/evil-org/oronix",
            "--id", "oronix",
            "--output", out_path,
        )
        self.assertEqual(res.returncode, 1)

        # 2. Package name mismatch vs --id rejected
        res = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", self.apk_path,
            "--tag", "v0.5.10",
            "--repo-url", "https://github.com/Era-Nova/oronix-keyboard",
            "--id", "keybridge",
            "--output", out_path,
        )
        self.assertEqual(res.returncode, 1)

        # 3. Unknown --id rejected
        res = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", self.apk_path,
            "--tag", "v0.5.10",
            "--repo-url", "https://github.com/Era-Nova/oronix",
            "--id", "unknown",
            "--output", out_path,
        )
        self.assertEqual(res.returncode, 1)

        # 4. Empty APK rejected
        empty_apk = os.path.join(self.root, "empty.apk")
        with open(empty_apk, "wb"):
            pass
        res = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", empty_apk,
            "--tag", "v0.5.10",
            "--repo-url", "https://github.com/Era-Nova/oronix",
            "--id", "oronix",
            "--output", out_path,
        )
        self.assertEqual(res.returncode, 1)

        # 5. Non-positive versionCode rejected
        bad_manifest = os.path.join(self.root, "BadManifest.xml")
        _write_manifest_xml(bad_manifest, "today.honkai.oronix", "0", "0.5.10")
        res = self._run_cli(
            "--manifest", bad_manifest,
            "--apk", self.apk_path,
            "--tag", "v0.5.10",
            "--repo-url", "https://github.com/Era-Nova/oronix",
            "--id", "oronix",
            "--output", out_path,
        )
        self.assertEqual(res.returncode, 1)

        # 6. Path traversal tag rejected
        res = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", self.apk_path,
            "--tag", "../evil",
            "--repo-url", "https://github.com/Era-Nova/oronix",
            "--id", "oronix",
            "--output", out_path,
        )
        self.assertEqual(res.returncode, 1)

        # 7. Invalid calendar date / timestamp rejected
        res = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", self.apk_path,
            "--tag", "v0.5.10",
            "--repo-url", "https://github.com/Era-Nova/oronix",
            "--id", "oronix",
            "--date", "2026-02-30",
            "--output", out_path,
        )
        self.assertEqual(res.returncode, 1)

        res = self._run_cli(
            "--manifest", self.manifest_path,
            "--apk", self.apk_path,
            "--tag", "v0.5.10",
            "--repo-url", "https://github.com/Era-Nova/oronix",
            "--id", "oronix",
            "--generated-at", "2026-13-40T99:00:00Z",
            "--output", out_path,
        )
        self.assertEqual(res.returncode, 1)


if __name__ == "__main__":
    unittest.main()
