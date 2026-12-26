#!/usr/bin/env python3
"""Generate and validate per-repository release-manifest.json (schemaVersion 1).

Pure Python 3 standard-library tool shared by GitHub Actions release workflows.
Supports:
  - Generating release-manifest.json from AndroidManifest.xml + signed APK.
  - Extracting concise bilingual summaries from CHANGELOG.md (with clean fallback).
  - Anti-downgrade verification against an existing release-meta manifest
    (exit 0 = proceed, exit 10 = skip downgrade, exit 1 = validation/IO error).
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
import re
import sys
import tempfile
from urllib.parse import urlparse
import xml.etree.ElementTree as ET

SCHEMA_VERSION = 1
MAX_SINGLE_MANIFEST_BYTES = 32 * 1024
MAX_EXISTING_JSON_BYTES = 1024 * 1024
MAX_APK_BYTES = 64 * 1024 * 1024
MAX_URL_LEN = 2048
MAX_SUMMARY_LEN = 512
CHANGELOG_SUMMARY_MAX_LEN = 200
EXIT_DOWNGRADE = 10

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

CANONICAL_COMPONENTS = {
    "oronix": ("today.honkai.oronix", "Oronix"),
    "keybridge": ("today.honkai.oronix.keybridge", "Oronix KeyBridge"),
    "usbbridge": ("today.honkai.oronix.usbbridge", "Oronix UsbBridge"),
}

ALLOWED_GITHUB_PREFIXES = (
    "https://github.com/era-nova/",
    "https://github.com/qrzbing/",
)
ALLOWED_RAW_PREFIXES = (
    "https://raw.githubusercontent.com/era-nova/",
    "https://raw.githubusercontent.com/qrzbing/",
)

DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
GENERATED_AT_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$")
REPO_IDENT_RE = re.compile(r"^[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")


def is_safe_repo_ident(seg: str) -> bool:
    if not seg or seg in (".", "..") or ".." in seg:
        return False
    return bool(REPO_IDENT_RE.match(seg))


def validate_official_url(url: str, *, allow_raw_host: bool, min_sub_segments: int) -> bool:
    if not url or len(url) > MAX_URL_LEN:
        return False
    for ch in url:
        code = ord(ch)
        if code <= 0x20 or code >= 0x7F or ch in "@\\#\"'":
            return False

    lower = url.lower()
    path_start = -1
    expected_host = ""
    for prefix in ALLOWED_GITHUB_PREFIXES:
        if lower.startswith(prefix):
            path_start = len(prefix)
            expected_host = "github.com"
            break
    if path_start < 0 and allow_raw_host:
        for prefix in ALLOWED_RAW_PREFIXES:
            if lower.startswith(prefix):
                path_start = len(prefix)
                expected_host = "raw.githubusercontent.com"
                break
    if path_start < 0 or path_start >= len(url):
        return False

    parsed = urlparse(url)
    if parsed.scheme.lower() != "https":
        return False
    if parsed.username is not None or parsed.password is not None:
        return False
    if parsed.port is not None:
        return False
    if (parsed.hostname or "").lower() != expected_host:
        return False
    if parsed.fragment:
        return False

    rest = url[path_start:]
    sub_path = rest.split("?", 1)[0]
    if not sub_path or sub_path.startswith("/") or sub_path.endswith("/"):
        return False
    lower_sub = sub_path.lower()
    if any(tok in lower_sub for tok in ("%2e", "%2f", "%5c", "%00")):
        return False

    segs = sub_path.split("/")
    if len(segs) < min_sub_segments:
        return False
    if not is_safe_repo_ident(segs[0]):
        return False
    for seg in segs:
        if not seg or seg in (".", ".."):
            return False
    return True


def is_allowed_official_url(url: str) -> bool:
    return validate_official_url(url, allow_raw_host=True, min_sub_segments=2)


def is_allowed_release_url(url: str) -> bool:
    return validate_official_url(url, allow_raw_host=False, min_sub_segments=1)


def sanitize_single_line(raw: str, max_len: int) -> str:
    if not raw:
        return ""
    cleaned = "".join(ch for ch in raw.strip() if ord(ch) >= 0x20 and ord(ch) != 0x7F)
    return cleaned[:max_len].strip()


def clean_summary_text(raw: str, max_len: int = MAX_SUMMARY_LEN) -> str:
    if not raw:
        return ""
    s = raw.strip()
    # Strip markdown links [label](url) -> label
    s = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", s)
    # Strip inline bold / code formatting
    s = s.replace("**", "").replace("__", "").replace("`", "")
    # Collapse whitespace & drop control characters
    s = "".join(ch if (ord(ch) >= 0x20 and ord(ch) != 0x7F) else " " for ch in s)
    s = re.sub(r"\s+", " ", s).strip()
    # Strip trailing colons often left when sub-bullets follow
    s = re.sub(r"[：:]\s*$", "", s).strip()
    if len(s) > max_len:
        if max_len >= 2:
            s = s[: max_len - 1].rstrip() + "\u2026"
        else:
            s = s[:max_len]
    return s


def parse_android_manifest(manifest_path: str, protocol_meta_key: str = "") -> dict[str, object]:
    if not os.path.isfile(manifest_path):
        raise ValueError(f"AndroidManifest.xml not found: {manifest_path}")
    try:
        tree = ET.parse(manifest_path)
    except ET.ParseError as exc:
        raise ValueError(f"Failed to parse AndroidManifest.xml: {exc}") from exc

    root = tree.getroot()
    if root.tag != "manifest":
        raise ValueError(f"Unexpected root element in {manifest_path}: {root.tag}")

    package_name = (root.attrib.get("package") or "").strip()
    if not package_name:
        raise ValueError(f"Missing package attribute in {manifest_path}")

    vc_raw = (root.attrib.get(f"{ANDROID_NS}versionCode") or "").strip()
    if not re.fullmatch(r"\d+", vc_raw):
        raise ValueError(f"Invalid android:versionCode in {manifest_path}: {vc_raw!r}")
    version_code = int(vc_raw)
    if version_code <= 0:
        raise ValueError(f"android:versionCode must be > 0, got {version_code}")

    vn_raw = root.attrib.get(f"{ANDROID_NS}versionName") or ""
    if "\r" in vn_raw or "\n" in vn_raw:
        raise ValueError(f"android:versionName must be single-line: {vn_raw!r}")
    version_name = sanitize_single_line(vn_raw, 64)
    if not version_name:
        raise ValueError(f"Missing android:versionName in {manifest_path}")

    protocol_version = 0
    if protocol_meta_key:
        for elem in root.iter("meta-data"):
            if elem.attrib.get(f"{ANDROID_NS}name") == protocol_meta_key:
                val_raw = (elem.attrib.get(f"{ANDROID_NS}value") or "").strip()
                if not re.fullmatch(r"\d+", val_raw) or int(val_raw) <= 0:
                    raise ValueError(
                        f"Invalid protocol meta-data {protocol_meta_key}={val_raw!r}"
                    )
                protocol_version = int(val_raw)
                break

    return {
        "packageName": package_name,
        "versionCode": version_code,
        "versionName": version_name,
        "protocolVersion": protocol_version,
    }


def hash_and_size_apk(apk_path: str) -> tuple[str, int]:
    if not os.path.isfile(apk_path):
        raise ValueError(f"APK file not found: {apk_path}")
    h = hashlib.sha256()
    total = 0
    with open(apk_path, "rb") as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            h.update(chunk)
            total += len(chunk)
            if total > MAX_APK_BYTES:
                raise ValueError(f"APK exceeds maximum size ({MAX_APK_BYTES} bytes): {apk_path}")
    if total <= 0:
        raise ValueError(f"APK file is empty: {apk_path}")
    return h.hexdigest(), total


def extract_changelog_summaries(changelog_path: str, tag: str) -> tuple[str, str]:
    """Extracts the first concise top-level bullet for `tag` (EN and zh-CN if present)."""
    if not changelog_path or not os.path.isfile(changelog_path):
        return "", ""
    with open(changelog_path, "r", encoding="utf-8") as f:
        lines = f.read().splitlines()

    tag_no_v = tag[1:] if tag.startswith("v") else tag
    heading_re = re.compile(
        rf"^##\s+\[?v?{re.escape(tag_no_v)}\]?(?:\s|$|[(\u2013\u2014])"
    )

    collecting = False
    section_lines: list[str] = []
    for line in lines:
        if not collecting:
            if heading_re.match(line):
                collecting = True
        else:
            if re.match(r"^##\s+", line):
                break
            section_lines.append(line)

    if not section_lines:
        return "", ""

    buckets = {"en": "", "zh": "", "generic": ""}
    cur_bucket = "generic"
    in_fence = False

    for raw in section_lines:
        stripped = raw.strip()
        if re.match(r"^```", stripped):
            in_fence = not in_fence
            continue
        if in_fence:
            continue

        m_h3 = re.match(r"^###\s+(.+?)\s*$", raw)
        if m_h3:
            h3 = m_h3.group(1).strip().lower()
            if "中文" in h3 or h3 in ("zh", "zh-cn"):
                cur_bucket = "zh"
            elif "english" in h3 or h3 == "en":
                cur_bucket = "en"
            continue

        m_bullet = re.match(r"^(?:[-*+]|\d+\.)\s+(.+)$", raw)
        if m_bullet and not buckets[cur_bucket]:
            cleaned = clean_summary_text(m_bullet.group(1), CHANGELOG_SUMMARY_MAX_LEN)
            if cleaned:
                buckets[cur_bucket] = cleaned

    en_bullet = buckets["en"] or buckets["generic"]
    zh_bullet = buckets["zh"] or buckets["generic"]
    return en_bullet, zh_bullet


def resolve_summaries(
    comp_id: str,
    tag: str,
    *,
    summary_en: str = "",
    summary_zh: str = "",
    changelog_path: str = "",
) -> dict[str, str]:
    _, display_name = CANONICAL_COMPONENTS[comp_id]
    fallback = clean_summary_text(f"{display_name} {tag}", MAX_SUMMARY_LEN)

    cl_en, cl_zh = extract_changelog_summaries(changelog_path, tag) if changelog_path else ("", "")
    explicit_en = clean_summary_text(summary_en, MAX_SUMMARY_LEN) if summary_en else ""
    explicit_zh = clean_summary_text(summary_zh, MAX_SUMMARY_LEN) if summary_zh else ""

    en_final = explicit_en or cl_en or fallback
    zh_final = explicit_zh or cl_zh or explicit_en or fallback
    return {"en": en_final, "zh-CN": zh_final}


def check_downgrade(existing_path: str, new_version_code: int) -> tuple[bool, str]:
    """Returns (is_downgrade, message). Missing or malformed existing manifests allow proceeding."""
    if not existing_path or not os.path.isfile(existing_path):
        return False, f"no existing manifest at {existing_path}; proceeding"
    try:
        with open(existing_path, "rb") as f:
            raw = f.read(MAX_EXISTING_JSON_BYTES + 1)
        if len(raw) > MAX_EXISTING_JSON_BYTES:
            return False, f"existing manifest {existing_path} exceeds {MAX_EXISTING_JSON_BYTES} bytes; proceeding"
        data = json.loads(raw.decode("utf-8-sig"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        return False, f"existing manifest {existing_path} unreadable/malformed ({exc}); proceeding"

    if not isinstance(data, dict):
        return False, f"existing manifest {existing_path} is not a JSON object; proceeding"

    existing_vc = data.get("versionCode")
    if isinstance(existing_vc, bool) or not isinstance(existing_vc, int) or existing_vc <= 0:
        return False, f"existing manifest has invalid versionCode ({existing_vc!r}); proceeding"

    if existing_vc > new_version_code:
        return True, (
            f"existing release-meta versionCode ({existing_vc}) > "
            f"new versionCode ({new_version_code}); skipping downgrade"
        )
    return False, (
        f"existing release-meta versionCode ({existing_vc}) <= "
        f"new versionCode ({new_version_code}); proceeding"
    )


def build_manifest(
    *,
    manifest_path: str,
    apk_path: str,
    tag: str,
    repo_url: str,
    comp_id: str,
    summary_en: str = "",
    summary_zh: str = "",
    changelog_path: str = "",
    min_host_version_code: int = 0,
    protocol_meta_key: str = "",
    protocol_version_override: int | None = None,
    date_override: str = "",
    generated_at_override: str = "",
) -> dict[str, object]:
    if comp_id not in CANONICAL_COMPONENTS:
        raise ValueError(f"Unsupported component --id {comp_id!r} (expected one of {sorted(CANONICAL_COMPONENTS)})")

    expected_pkg, _ = CANONICAL_COMPONENTS[comp_id]
    clean_tag = tag.strip() if tag else ""
    if not clean_tag or any(c.isspace() or c in "/\\?#@" for c in clean_tag) or clean_tag in (".", ".."):
        raise ValueError(f"Invalid --tag value: {tag!r}")

    clean_repo = repo_url.strip().rstrip("/") if repo_url else ""
    if not is_allowed_release_url(clean_repo):
        raise ValueError(f"Disallowed --repo-url: {repo_url!r}")

    if min_host_version_code < 0:
        raise ValueError(f"--min-host-version-code must be >= 0, got {min_host_version_code}")

    parsed = parse_android_manifest(manifest_path, protocol_meta_key=protocol_meta_key)
    if parsed["packageName"] != expected_pkg:
        raise ValueError(
            f"AndroidManifest.xml package {parsed['packageName']!r} does not match expected {expected_pkg!r} for id {comp_id!r}"
        )

    protocol_version = (
        protocol_version_override
        if protocol_version_override is not None
        else int(parsed["protocolVersion"])
    )
    if protocol_version < 0:
        raise ValueError(f"protocolVersion must be >= 0, got {protocol_version}")

    sha256_hex, size_bytes = hash_and_size_apk(apk_path)
    if not SHA256_RE.match(sha256_hex):
        raise ValueError(f"Computed invalid SHA-256: {sha256_hex!r}")

    apk_name = os.path.basename(apk_path)
    apk_url = f"{clean_repo}/releases/download/{clean_tag}/{apk_name}"
    release_url = f"{clean_repo}/releases/tag/{clean_tag}"
    if not is_allowed_official_url(apk_url):
        raise ValueError(f"Constructed apkUrl failed official URL validation: {apk_url!r}")
    if not is_allowed_release_url(release_url):
        raise ValueError(f"Constructed releaseUrl failed official URL validation: {release_url!r}")

    now_utc = datetime.now(timezone.utc)
    generated_at = generated_at_override.strip() if generated_at_override else now_utc.strftime("%Y-%m-%dT%H:%M:%SZ")
    if not GENERATED_AT_RE.match(generated_at):
        raise ValueError(f"Invalid generatedAt UTC ISO-8601 timestamp: {generated_at!r}")
    try:
        datetime.strptime(generated_at, "%Y-%m-%dT%H:%M:%SZ")
    except ValueError as exc:
        raise ValueError(f"Invalid generatedAt calendar timestamp: {generated_at!r}") from exc

    date_str = date_override.strip() if date_override else generated_at[:10]
    if not DATE_RE.match(date_str):
        raise ValueError(f"Invalid date (expected YYYY-MM-DD): {date_str!r}")
    try:
        datetime.strptime(date_str, "%Y-%m-%d")
    except ValueError as exc:
        raise ValueError(f"Invalid calendar date: {date_str!r}") from exc

    summary = resolve_summaries(
        comp_id,
        clean_tag,
        summary_en=summary_en,
        summary_zh=summary_zh,
        changelog_path=changelog_path,
    )
    if not summary["en"] or not summary["zh-CN"]:
        raise ValueError("Summary must contain non-empty en and zh-CN strings")

    payload: dict[str, object] = {
        "schemaVersion": SCHEMA_VERSION,
        "generatedAt": generated_at,
        "id": comp_id,
        "packageName": expected_pkg,
        "versionCode": int(parsed["versionCode"]),
        "versionName": str(parsed["versionName"]),
        "sha256": sha256_hex,
        "sizeBytes": size_bytes,
        "apkUrl": apk_url,
        "releaseUrl": release_url,
        "minHostVersionCode": int(min_host_version_code),
        "protocolVersion": int(protocol_version),
        "date": date_str,
        "summary": summary,
    }

    encoded = (json.dumps(payload, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    if len(encoded) > MAX_SINGLE_MANIFEST_BYTES:
        raise ValueError(
            f"Generated manifest ({len(encoded)} bytes) exceeds MAX_SINGLE_MANIFEST_BYTES ({MAX_SINGLE_MANIFEST_BYTES})"
        )
    return payload


def write_json_atomic(output_path: str, payload: dict[str, object]) -> None:
    text = json.dumps(payload, ensure_ascii=False, indent=2) + "\n"
    raw = text.encode("utf-8")
    if len(raw) > MAX_SINGLE_MANIFEST_BYTES:
        raise ValueError(
            f"Generated manifest ({len(raw)} bytes) exceeds MAX_SINGLE_MANIFEST_BYTES ({MAX_SINGLE_MANIFEST_BYTES})"
        )
    parent = os.path.dirname(os.path.abspath(output_path))
    os.makedirs(parent, exist_ok=True)
    fd, tmp_path = tempfile.mkstemp(prefix=".release-manifest.", suffix=".tmp", dir=parent)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(raw)
        os.chmod(tmp_path, 0o644)
        os.replace(tmp_path, output_path)
    except Exception:
        try:
            os.unlink(tmp_path)
        except OSError:
            pass
        raise


def read_new_manifest_version_code(path: str) -> int:
    if not os.path.isfile(path):
        raise ValueError(f"New manifest file not found: {path}")
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ValueError(f"Failed to read new manifest {path}: {exc}") from exc
    if not isinstance(data, dict):
        raise ValueError(f"New manifest {path} must be a JSON object")
    vc = data.get("versionCode")
    if isinstance(vc, bool) or not isinstance(vc, int) or vc <= 0:
        raise ValueError(f"New manifest {path} has invalid versionCode: {vc!r}")
    return vc


def build_arg_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        description="Generate and validate per-repository release-manifest.json (schemaVersion 1)."
    )
    p.add_argument("--manifest", help="Path to AndroidManifest.xml")
    p.add_argument("--apk", help="Path to signed release APK file")
    p.add_argument("--tag", help="Release git tag (e.g. v0.5.10)")
    p.add_argument("--repo-url", help="Official GitHub repository URL (e.g. https://github.com/Era-Nova/oronix)")
    p.add_argument("--id", dest="comp_id", help="Canonical component ID (oronix, keybridge, usbbridge)")
    p.add_argument("--output", help="Output path for release-manifest.json")
    p.add_argument("--summary-en", default="", help="Optional English summary override")
    p.add_argument("--summary-zh", default="", help="Optional Simplified Chinese summary override")
    p.add_argument("--changelog", default="", help="Optional CHANGELOG.md path for extracting top-level summary bullet")
    p.add_argument("--min-host-version-code", type=int, default=0, help="Minimum required host versionCode (default: 0)")
    p.add_argument("--protocol-meta-key", default="", help="Optional <meta-data> key for protocolVersion")
    p.add_argument("--protocol-version", type=int, default=None, help="Optional explicit protocolVersion override")
    p.add_argument("--date", default="", help="Optional UTC YYYY-MM-DD override")
    p.add_argument("--generated-at", default="", help="Optional UTC YYYY-MM-DDTHH:MM:SSZ override")
    p.add_argument(
        "--new-manifest",
        default="",
        help="Check-only mode: path to already-generated release-manifest.json to compare with --check-downgrade-against",
    )
    p.add_argument(
        "--check-downgrade-against",
        default="",
        help="Path to existing release-meta/release-manifest.json; exits 10 if existing versionCode > new versionCode",
    )
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    try:
        # Check-only mode via --new-manifest + --check-downgrade-against
        if args.new_manifest and not args.output:
            if not args.check_downgrade_against:
                raise ValueError("--new-manifest requires --check-downgrade-against")
            new_vc = read_new_manifest_version_code(args.new_manifest)
            is_down, msg = check_downgrade(args.check_downgrade_against, new_vc)
            if is_down:
                print(f"WARNING: {msg}", file=sys.stderr)
                return EXIT_DOWNGRADE
            print(msg)
            return 0

        # Check-only mode via --manifest + --check-downgrade-against (no --output / --apk)
        if args.check_downgrade_against and args.manifest and not args.output and not args.apk:
            parsed = parse_android_manifest(args.manifest)
            is_down, msg = check_downgrade(args.check_downgrade_against, int(parsed["versionCode"]))
            if is_down:
                print(f"WARNING: {msg}", file=sys.stderr)
                return EXIT_DOWNGRADE
            print(msg)
            return 0

        # Generation mode
        missing = [
            flag
            for flag, val in (
                ("--manifest", args.manifest),
                ("--apk", args.apk),
                ("--tag", args.tag),
                ("--repo-url", args.repo_url),
                ("--id", args.comp_id),
                ("--output", args.output),
            )
            if not val
        ]
        if missing:
            raise ValueError(f"Missing required argument(s): {', '.join(missing)}")

        payload = build_manifest(
            manifest_path=args.manifest,
            apk_path=args.apk,
            tag=args.tag,
            repo_url=args.repo_url,
            comp_id=args.comp_id,
            summary_en=args.summary_en,
            summary_zh=args.summary_zh,
            changelog_path=args.changelog,
            min_host_version_code=args.min_host_version_code,
            protocol_meta_key=args.protocol_meta_key,
            protocol_version_override=args.protocol_version,
            date_override=args.date,
            generated_at_override=args.generated_at,
        )

        if args.check_downgrade_against:
            is_down, msg = check_downgrade(args.check_downgrade_against, int(payload["versionCode"]))
            if is_down:
                print(f"WARNING: {msg}", file=sys.stderr)
                return EXIT_DOWNGRADE
            print(msg)

        write_json_atomic(args.output, payload)
        print(
            f"Generated {args.output} (id={payload['id']}, versionCode={payload['versionCode']}, "
            f"versionName={payload['versionName']}, sizeBytes={payload['sizeBytes']})"
        )
        return 0
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
