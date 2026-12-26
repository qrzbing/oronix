#!/usr/bin/env python3
"""Static doc-rot gate for AGENTS.md, CLAUDE.md, and .agents/maps/*.md (Gate 8).

Enforces 4 high-signal checks with zero third-party dependencies:
  A. Budget          -- AGENTS.md <= 16,384 B / 220 lines; each map <= 14,336 B / 260 lines;
                        CLAUDE.md exists and includes @AGENTS.md.
  B. Anti-Prose-Wall -- Outside fenced code blocks and Markdown tables:
                        no line > 480 UTF-8 B; no prose/bullet block > 1,000 B or > 6 lines.
  C. Path & Index    -- Backticked repo paths exist on disk; AGENTS.md .agents/maps/*.md refs
                        match disk 1:1; every map has <!-- owns: ... --> & <!-- tests: ... -->.
  D. Module Ownership-- Every owns entry exists; all top-level Java/JNI/repo modules are claimed.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

AGENTS_MAX_BYTES = 16_384
AGENTS_MAX_LINES = 220
MAP_MAX_BYTES = 14_336
MAP_MAX_LINES = 260
MAX_LINE_BYTES = 480
MAX_BLOCK_BYTES = 1_000
MAX_BLOCK_LINES = 6

PATH_DIR_PREFIXES = (
    "app/",
    "janux/",
    "tools/",
    "wm/",
    "docs/",
    ".agents/",
    ".github/",
)
PATH_ROOT_FILES = (
    "Makefile",
    "CLAUDE.md",
    "CONTRIBUTING.md",
    "CHANGELOG.md",
)
FIXED_REQUIRED_MODULES = (
    "janux",
    "wm",
    "tools",
    "app/i18n",
    "app/test",
    ".github",
)

FENCE_OPEN_RE = re.compile(r"^(`{3,}|~{3,})(.*)$")
HEADING_RE = re.compile(r"^#{1,6}(?:\s|$)")
HR_RE = re.compile(r"^([-*_])(?:\s*\1){2,}\s*$")
LIST_ITEM_RE = re.compile(r"^(?:[-*+]\s+|\d+[.)]\s+)")
INLINE_CODE_RE = re.compile(r"(?<!`)(`+)(?!`)(.+?)(?<!`)\1(?!`)")
MAP_REF_RE = re.compile(
    r"(?<![A-Za-z0-9_./-])\.agents/maps/([A-Za-z0-9_.-]+\.md)(?![A-Za-z0-9_.-])"
)
OWNS_RE = re.compile(r"<!--\s*owns:\s*(.*?)\s*-->", re.DOTALL)
TESTS_RE = re.compile(r"<!--\s*tests:\s*(.*?)\s*-->", re.DOTALL)
LINE_HASH_SUFFIX_RE = re.compile(r"#L\d+(?:-L?\d+)?$")
LINE_COLON_SUFFIX_RE = re.compile(r":\d+(?:[-:]\d+)?$")


def _is_fence_open(stripped: str) -> tuple[str, int] | None:
    m = FENCE_OPEN_RE.match(stripped)
    if not m:
        return None
    marker, rest = m.group(1), m.group(2)
    ch = marker[0]
    if ch == "`" and "`" in rest:
        return None
    return ch, len(marker)


def _is_fence_close(stripped: str, ch: str, length: int) -> bool:
    return bool(re.match(rf"^{re.escape(ch)}{{{length},}}\s*$", stripped))


def _iter_non_fenced_lines(text: str):
    """Yield (lineno, line) for lines outside fenced code blocks."""
    in_fence = False
    fence_ch = ""
    fence_len = 0
    for lineno, line in enumerate(text.splitlines(), 1):
        stripped = line.lstrip()
        if in_fence:
            if _is_fence_close(stripped, fence_ch, fence_len):
                in_fence = False
            continue
        opened = _is_fence_open(stripped)
        if opened is not None:
            fence_ch, fence_len = opened
            in_fence = True
            continue
        yield lineno, line


def check_prose_wall(rel_path: str, text: str) -> list[str]:
    """Check B: enforce single-line (<=480 B) and prose/bullet block (<=1,000 B / 6 lines) caps."""
    errors: list[str] = []
    in_fence = False
    fence_ch = ""
    fence_len = 0
    in_comment = False
    block_start = 0
    block_lines: list[str] = []

    def flush_block() -> None:
        nonlocal block_start, block_lines
        if not block_lines:
            return
        n_lines = len(block_lines)
        n_bytes = len("\n".join(block_lines).encode("utf-8"))
        if n_lines > MAX_BLOCK_LINES or n_bytes > MAX_BLOCK_BYTES:
            errors.append(
                f"[B Prose] {rel_path}:{block_start}: block too dense "
                f"({n_lines} lines, {n_bytes} B; max {MAX_BLOCK_LINES} lines / {MAX_BLOCK_BYTES} B) "
                "-- split into shorter bullets or a table"
            )
        block_start = 0
        block_lines = []

    for lineno, line in enumerate(text.splitlines(), 1):
        stripped = line.lstrip()
        if in_fence:
            if _is_fence_close(stripped, fence_ch, fence_len):
                in_fence = False
            continue
        opened = _is_fence_open(stripped)
        if opened is not None:
            flush_block()
            fence_ch, fence_len = opened
            in_fence = True
            continue
        if stripped.startswith("|"):
            flush_block()
            continue

        line_bytes = len(line.encode("utf-8"))
        if line_bytes > MAX_LINE_BYTES:
            errors.append(
                f"[B Prose] {rel_path}:{lineno}: line too long "
                f"({line_bytes} B > {MAX_LINE_BYTES} B) -- wrap or split into bullets"
            )

        if in_comment:
            flush_block()
            if "-->" in stripped:
                in_comment = False
            continue
        if stripped.startswith("<!--"):
            flush_block()
            if "-->" not in stripped:
                in_comment = True
            continue

        if not stripped or HEADING_RE.match(stripped) or HR_RE.match(stripped):
            flush_block()
            continue

        if LIST_ITEM_RE.match(stripped):
            flush_block()
            block_start = lineno
            block_lines = [line]
            continue

        if not block_lines:
            block_start = lineno
        block_lines.append(line)

    flush_block()
    return errors


def normalize_path_token(raw: str) -> str | None:
    """Return normalized repo-relative path candidate or None if token is not a concrete path."""
    if not raw or any(ch.isspace() for ch in raw):
        return None
    if "*" in raw or "{" in raw or "<" in raw or "..." in raw:
        return None
    cand = raw.rstrip(".,;)")
    cand = LINE_HASH_SUFFIX_RE.sub("", cand)
    cand = LINE_COLON_SUFFIX_RE.sub("", cand)
    cand = cand.rstrip(".,;:)")
    if not cand:
        return None
    if cand.startswith(PATH_DIR_PREFIXES):
        return cand
    if any(cand.startswith(f) for f in PATH_ROOT_FILES):
        return cand
    return None


def _path_exists_in_root(root: Path, rel_cand: str) -> bool:
    p = Path(rel_cand)
    if p.is_absolute() or ".." in p.parts:
        return False
    return (root / p).exists()


def check_backtick_paths(root: Path, rel_path: str, text: str) -> list[str]:
    """Check C (liveness): validate concrete backticked repo paths outside fenced blocks."""
    errors: list[str] = []
    for lineno, line in _iter_non_fenced_lines(text):
        for m in INLINE_CODE_RE.finditer(line):
            raw = m.group(2)
            cand = normalize_path_token(raw)
            if cand is None:
                continue
            if not _path_exists_in_root(root, cand):
                errors.append(
                    f"[C Liveness] {rel_path}:{lineno}: dead path `{raw}` "
                    f"(not found at '{cand}') -- fix or remove reference"
                )
    return errors


def _extract_map_header(text: str) -> str:
    header_lines: list[str] = []
    for _lineno, line in _iter_non_fenced_lines(text):
        if re.match(r"^##\s", line.lstrip()):
            break
        header_lines.append(line)
    return "\n".join(header_lines)


def _discover_required_modules(root: Path) -> list[str]:
    modules: list[str] = []
    java_root = root / "app" / "java" / "today" / "honkai" / "oronix"
    if java_root.is_dir():
        for entry in sorted(java_root.iterdir()):
            if entry.is_dir() and not entry.name.startswith("."):
                modules.append(f"app/java/today/honkai/oronix/{entry.name}")
    jni_root = root / "app" / "jni"
    if jni_root.is_dir():
        for entry in sorted(jni_root.iterdir()):
            if entry.is_dir() and not entry.name.startswith("."):
                modules.append(f"app/jni/{entry.name}")
    for fixed in FIXED_REQUIRED_MODULES:
        modules.append(fixed)
    return modules


def _is_module_claimed(root: Path, mod: str, owned_paths: set[str]) -> bool:
    if mod in owned_paths:
        return True
    for owned in owned_paths:
        if mod.startswith(owned + "/") and (root / owned).is_dir():
            return True
    return False


def run_checks(root: Path) -> tuple[list[str], str]:
    """Run Checks A, B, C, and D against root. Returns (errors, summary)."""
    errors: list[str] = []
    root = root.resolve()

    agents_path = root / "AGENTS.md"
    claude_path = root / "CLAUDE.md"
    maps_dir = root / ".agents" / "maps"
    map_files = (
        sorted(p for p in maps_dir.glob("*.md") if p.is_file())
        if maps_dir.is_dir()
        else []
    )

    agents_text: str | None = None
    agents_bytes = 0
    agents_lines = 0

    # --- Check A: Budget ---
    if not agents_path.is_file():
        errors.append("[A Budget] Missing AGENTS.md at repository root")
    else:
        raw = agents_path.read_bytes()
        agents_bytes = len(raw)
        agents_text = raw.decode("utf-8")
        agents_lines = len(agents_text.splitlines())
        if agents_bytes > AGENTS_MAX_BYTES:
            errors.append(
                f"[A Budget] AGENTS.md is {agents_bytes} B > {AGENTS_MAX_BYTES} B "
                "-- move subsystem details into .agents/maps/<domain>.md"
            )
        if agents_lines > AGENTS_MAX_LINES:
            errors.append(
                f"[A Budget] AGENTS.md is {agents_lines} lines > {AGENTS_MAX_LINES} lines "
                "-- condense or move details into .agents/maps/<domain>.md"
            )

    if not claude_path.is_file():
        errors.append("[A Budget] Missing CLAUDE.md (must include '@AGENTS.md')")
    else:
        claude_text = claude_path.read_text(encoding="utf-8")
        if not any(line.strip() == "@AGENTS.md" for line in claude_text.splitlines()):
            errors.append("[A Budget] CLAUDE.md must contain a line with '@AGENTS.md'")

    map_texts: dict[str, str] = {}
    for mp in map_files:
        rel = f".agents/maps/{mp.name}"
        raw = mp.read_bytes()
        sz = len(raw)
        txt = raw.decode("utf-8")
        lc = len(txt.splitlines())
        map_texts[rel] = txt
        if sz > MAP_MAX_BYTES:
            errors.append(
                f"[A Budget] {rel} is {sz} B > {MAP_MAX_BYTES} B -- trim prose or split map"
            )
        if lc > MAP_MAX_LINES:
            errors.append(
                f"[A Budget] {rel} is {lc} lines > {MAP_MAX_LINES} lines -- condense bullets"
            )

    # --- Check B: Anti-Prose-Wall ---
    if agents_text is not None:
        errors.extend(check_prose_wall("AGENTS.md", agents_text))
    for rel, txt in map_texts.items():
        errors.extend(check_prose_wall(rel, txt))

    # --- Check C: Path & 1:1 Index Liveness ---
    if agents_text is not None:
        errors.extend(check_backtick_paths(root, "AGENTS.md", agents_text))
    for rel, txt in map_texts.items():
        errors.extend(check_backtick_paths(root, rel, txt))

    disk_maps = set(map_texts.keys())
    if not disk_maps:
        errors.append(
            "[C Liveness] No domain maps found under .agents/maps/*.md"
        )

    if agents_text is not None:
        ref_maps: set[str] = set()
        for _lineno, line in _iter_non_fenced_lines(agents_text):
            for m in MAP_REF_RE.finditer(line):
                ref_maps.add(f".agents/maps/{m.group(1)}")
        for missing in sorted(ref_maps - disk_maps):
            errors.append(
                f"[C Liveness] AGENTS.md references missing map '{missing}' "
                "-- create the file or remove it from the routing table"
            )
        for unindexed in sorted(disk_maps - ref_maps):
            errors.append(
                f"[C Liveness] Unindexed map '{unindexed}' on disk "
                "-- add it to AGENTS.md Domain Maps table"
            )

    # --- Check C (headers) + Check D (Ownership) ---
    owned_paths: set[str] = set()
    for rel, txt in map_texts.items():
        header = _extract_map_header(txt)
        owns_matches = list(OWNS_RE.finditer(header))
        tests_matches = list(TESTS_RE.finditer(header))

        if not owns_matches or not any(m.group(1).strip() for m in owns_matches):
            errors.append(
                f"[C Liveness] {rel}: missing non-empty `<!-- owns: ... -->` header comment"
            )
        else:
            valid_in_map = 0
            for m in owns_matches:
                for raw_item in m.group(1).split(","):
                    item = raw_item.strip()
                    if not item:
                        continue
                    while item.startswith("./"):
                        item = item[2:]
                    item = item.rstrip("/")
                    p = Path(item)
                    if not item or item == "." or p.is_absolute() or ".." in p.parts:
                        errors.append(
                            f"[D Ownership] {rel}: invalid owns path '{raw_item.strip()}'"
                        )
                        continue
                    if not (root / p).exists():
                        errors.append(
                            f"[D Ownership] {rel}: owns path '{item}' does not exist"
                        )
                        continue
                    owned_paths.add(item)
                    valid_in_map += 1
            if valid_in_map == 0:
                errors.append(
                    f"[D Ownership] {rel}: `<!-- owns: ... -->` has no valid paths"
                )

        if not tests_matches or not any(m.group(1).strip() for m in tests_matches):
            errors.append(
                f"[C Liveness] {rel}: missing non-empty `<!-- tests: ... -->` header comment"
            )

    for mod in _discover_required_modules(root):
        if not _is_module_claimed(root, mod, owned_paths):
            errors.append(
                f"[D Ownership] Orphan top-level module '{mod}' "
                "-- claim it in `<!-- owns: ... -->` of a .agents/maps/*.md file"
            )

    summary = (
        f"AGENTS.md {agents_bytes:,} B / {agents_lines} lines + "
        f"{len(map_files)} domain maps OK"
    )
    return errors, summary


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Verify AGENTS.md, CLAUDE.md, and .agents/maps/*.md (Gate 8)."
    )
    parser.add_argument(
        "--root",
        default=None,
        help="Repository root directory (defaults to parent directory of tools/).",
    )
    args = parser.parse_args(argv)
    root = (
        Path(args.root)
        if args.root is not None
        else Path(__file__).resolve().parent.parent
    )

    errors, summary = run_checks(root)
    if errors:
        for err in errors:
            print(err, file=sys.stderr)
        return 1
    print(summary)
    return 0


if __name__ == "__main__":
    sys.exit(main())
