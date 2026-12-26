#!/usr/bin/env python3
"""Pure Python stdlib unit tests for tools/check-agents.py (Gate 8)."""

from __future__ import annotations

import importlib.util
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

TOOLS_DIR = os.path.dirname(os.path.abspath(__file__))
SCRIPT_PATH = os.path.join(TOOLS_DIR, "check-agents.py")


def _load_module():
    spec = importlib.util.spec_from_file_location("check_agents", SCRIPT_PATH)
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


MOD = _load_module()


class CheckAgentsTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self._build_valid_fixture()

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def _write(self, rel: str, content: str) -> Path:
        p = self.root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content, encoding="utf-8")
        return p

    def _build_valid_fixture(self) -> None:
        # Top-level dirs & files
        for d in (
            "app/java/today/honkai/oronix/core",
            "app/java/today/honkai/oronix/ui",
            "app/jni/wayland",
            "app/jni/gpu",
            "app/i18n/en",
            "app/test",
            "janux",
            "wm/oronix-wm-niri",
            "tools",
            "docs/zh-CN",
            ".github/workflows",
        ):
            (self.root / d).mkdir(parents=True, exist_ok=True)

        self._write("Makefile", "all:\n\t@true\n")
        self._write("CONTRIBUTING.md", "# Contributing\n")
        self._write("CHANGELOG.md", "# Changelog\n")
        self._write("tools/check-arch.sh", "#!/bin/sh\n")
        self._write("app/AndroidManifest.xml", "<manifest/>\n")
        self._write("app/jni/wayland/wl_jni.c", "/* wl */\n")

        self._write(
            "CLAUDE.md",
            "@AGENTS.md\n\n<!-- Single source of truth is AGENTS.md. -->\n",
        )
        self._write(
            "AGENTS.md",
            "# Guide\n\n"
            "Read `.agents/maps/<domain>.md` before editing. "
            "See `Makefile:1`, `CONTRIBUTING.md#L1-L2`, `CHANGELOG.md.`, "
            "`app/AndroidManifest.xml`, `app/jni/wayland/wl_jni.c:1`, "
            "`tools/check-arch.sh`, `docs/zh-CN/`, and `app/i18n/*`.\n\n"
            "Placeholder tokens ignored: `app/foo/{a,b}`, `app/foo/<bar>`, "
            "`docs/...`, `tools/check-arch.sh --help`.\n\n"
            "| Map | Scope |\n"
            "| :--- | :--- |\n"
            "| `.agents/maps/runtime.md` | `janux/`, `app/jni/`, `wm/` "
            + ("x" * 500)
            + " |\n"
            "| `.agents/maps/app.md` | `app/java/today/honkai/oronix/`, `app/i18n/`, `app/test/`, `tools/`, `.github/` |\n\n"
            "```bash\n"
            "# Fenced block exempt from line length, block length, and dead paths:\n"
            "# app/does/not/exist.java\n"
            + ("echo " + "a" * 520 + "\n") * 8
            + "```\n\n"
            "- Bullet 1\n"
            "- Bullet 2\n"
            "- Bullet 3\n"
            "- Bullet 4\n"
            "- Bullet 5\n"
            "- Bullet 6\n"
            "- Bullet 7\n"
            "- Bullet 8\n",
        )
        # runtime.md uses exact matches + parent containment (app/jni covers wayland & gpu)
        self._write(
            ".agents/maps/runtime.md",
            "<!-- owns: janux/, app/jni, wm -->\n"
            "<!-- tests: make test-janux, make test-jni -->\n\n"
            "# Runtime Map\n\n"
            "## Details\n\n"
            "Refers to `app/jni/wayland/wl_jni.c` and `.agents/maps/app.md`.\n",
        )
        # app.md claims Java packages explicitly + fixed dirs
        self._write(
            ".agents/maps/app.md",
            "# App Map\n"
            "<!-- owns: app/java/today/honkai/oronix/core, app/java/today/honkai/oronix/ui, "
            "app/i18n, app/test, tools, .github -->\n"
            "<!-- tests: make test-java -->\n\n"
            "## Details\n\n"
            "Refers to `CLAUDE.md` and `Makefile`.\n",
        )

    def test_valid_fixture_passes_module_and_cli(self) -> None:
        errors, summary = MOD.run_checks(self.root)
        self.assertEqual(errors, [])
        self.assertIn("2 domain maps OK", summary)

        proc = subprocess.run(
            [sys.executable, SCRIPT_PATH, "--root", str(self.root)],
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("2 domain maps OK", proc.stdout)

    def test_budget_agents_bytes_exceeded(self) -> None:
        base = (self.root / "AGENTS.md").read_text(encoding="utf-8")
        # Add short bullets in a table (skipped by Check B) to exceed 16,384 B while staying <= 220 lines
        filler = "\n".join("| " + ("a" * 350) + " |" for _ in range(50))
        self._write("AGENTS.md", base + "\n| Pad |\n| :--- |\n" + filler + "\n")
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("[A Budget] AGENTS.md is" in e and "16384 B" in e for e in errors), errors)

    def test_budget_agents_lines_exceeded(self) -> None:
        base = (self.root / "AGENTS.md").read_text(encoding="utf-8")
        self._write("AGENTS.md", base + ("\n- ok" * 220) + "\n")
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("[A Budget] AGENTS.md is" in e and "220 lines" in e for e in errors), errors)

    def test_budget_map_bytes_and_lines_exceeded(self) -> None:
        base = (self.root / ".agents/maps/runtime.md").read_text(encoding="utf-8")
        big_table = "\n| Pad |\n| :--- |\n" + "\n".join("| " + ("b" * 350) + " |" for _ in range(45)) + "\n"
        self._write(".agents/maps/runtime.md", base + big_table)
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("[A Budget] .agents/maps/runtime.md" in e and "14336 B" in e for e in errors), errors)

        self._write(".agents/maps/runtime.md", base + ("\n- ok" * 265) + "\n")
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("[A Budget] .agents/maps/runtime.md" in e and "260 lines" in e for e in errors), errors)

    def test_claude_md_missing_and_invalid(self) -> None:
        (self.root / "CLAUDE.md").unlink()
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("Missing CLAUDE.md" in e for e in errors), errors)

        self._write("CLAUDE.md", "# No import here\n")
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("CLAUDE.md must contain" in e for e in errors), errors)

    def test_prose_wall_single_line_480b_utf8_boundary(self) -> None:
        base = (self.root / ".agents/maps/app.md").read_text(encoding="utf-8")
        # 160 CJK chars = 480 UTF-8 bytes -> PASS
        self._write(".agents/maps/app.md", base + "\n" + ("汉" * 160) + "\n")
        errors, _ = MOD.run_checks(self.root)
        self.assertEqual(errors, [])

        # 161 CJK chars = 483 UTF-8 bytes -> FAIL
        self._write(".agents/maps/app.md", base + "\n" + ("汉" * 161) + "\n")
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("[B Prose]" in e and "line too long" in e and "483 B" in e for e in errors), errors)

    def test_prose_wall_paragraph_line_and_byte_limits(self) -> None:
        base = (self.root / ".agents/maps/app.md").read_text(encoding="utf-8")

        # 6 lines, short -> PASS
        self._write(".agents/maps/app.md", base + "\n" + "\n".join(f"Line {i}." for i in range(6)) + "\n")
        errors, _ = MOD.run_checks(self.root)
        self.assertEqual(errors, [])

        # 7 lines -> FAIL
        self._write(".agents/maps/app.md", base + "\n" + "\n".join(f"Line {i}." for i in range(7)) + "\n")
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("[B Prose]" in e and "7 lines" in e for e in errors), errors)

        # 3 lines totaling > 1,000 B (each <= 480 B) -> FAIL
        three_lines = "\n".join("x" * 350 for _ in range(3))
        self._write(".agents/maps/app.md", base + "\n" + three_lines + "\n")
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("[B Prose]" in e and "block too dense" in e for e in errors), errors)

    def test_prose_wall_bullet_continuations_vs_separate_bullets(self) -> None:
        base = (self.root / ".agents/maps/app.md").read_text(encoding="utf-8")

        # Separate numbered + dashed bullets (>6 total) -> PASS
        separate = "\n".join(f"{i}. Short item" for i in range(1, 10))
        self._write(".agents/maps/app.md", base + "\n" + separate + "\n")
        errors, _ = MOD.run_checks(self.root)
        self.assertEqual(errors, [])

        # Single bullet continuing for 7 lines -> FAIL
        wrapped_7 = "- First line\n" + "\n".join(f"  continuation {i}" for i in range(6))
        self._write(".agents/maps/app.md", base + "\n" + wrapped_7 + "\n")
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("[B Prose]" in e and "7 lines" in e for e in errors), errors)

        # Single bullet continuing for 3 lines > 1,000 B -> FAIL
        wrapped_bytes = "- " + ("y" * 350) + "\n  " + ("y" * 350) + "\n  " + ("y" * 350)
        self._write(".agents/maps/app.md", base + "\n" + wrapped_bytes + "\n")
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("[B Prose]" in e and "block too dense" in e for e in errors), errors)

    def test_dead_backtick_paths_detected(self) -> None:
        base = (self.root / ".agents/maps/app.md").read_text(encoding="utf-8")
        self._write(
            ".agents/maps/app.md",
            base + "\nBroken refs: `app/missing/Foo.java`, `tools/ghost.py:12`, `Makefile.nope`.\n",
        )
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("app/missing/Foo.java" in e for e in errors), errors)
        self.assertTrue(any("tools/ghost.py:12" in e for e in errors), errors)
        self.assertTrue(any("Makefile.nope" in e for e in errors), errors)

    def test_map_index_asymmetry_detected(self) -> None:
        # 1. Extra map on disk not indexed in AGENTS.md
        self._write(
            ".agents/maps/orphan-map.md",
            "<!-- owns: tools -->\n<!-- tests: make test -->\n\n# Extra\n",
        )
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("Unindexed map '.agents/maps/orphan-map.md'" in e for e in errors), errors)
        (self.root / ".agents/maps/orphan-map.md").unlink()

        # 2. Missing map referenced in AGENTS.md
        agents = (self.root / "AGENTS.md").read_text(encoding="utf-8")
        self._write("AGENTS.md", agents + "\nSee `.agents/maps/ghost.md`.\n")
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("references missing map '.agents/maps/ghost.md'" in e for e in errors), errors)

    def test_missing_map_header_comments_detected(self) -> None:
        self._write(
            ".agents/maps/runtime.md",
            "# Runtime Map\n\n## Details\n\nNo header comments.\n",
        )
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("missing non-empty `<!-- owns: ... -->`" in e for e in errors), errors)
        self.assertTrue(any("missing non-empty `<!-- tests: ... -->`" in e for e in errors), errors)

    def test_orphan_top_level_modules_and_invalid_owns(self) -> None:
        # Add an unclaimed Java subpackage and JNI dir
        (self.root / "app/java/today/honkai/oronix/newpkg").mkdir()
        (self.root / "app/jni/audio").mkdir()
        # Note: app/jni/audio IS claimed via parent `app/jni` in runtime.md!
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(
            any("Orphan top-level module 'app/java/today/honkai/oronix/newpkg'" in e for e in errors),
            errors,
        )
        self.assertFalse(any("app/jni/audio" in e for e in errors), errors)

        # Remove parent `app/jni`, claim only `app/jni/wayland` -> `app/jni/gpu` & `app/jni/audio` become orphans
        self._write(
            ".agents/maps/runtime.md",
            "<!-- owns: janux, app/jni/wayland, wm, app/does-not-exist, . -->\n"
            "<!-- tests: make test-janux -->\n\n# Runtime\n",
        )
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("Orphan top-level module 'app/jni/gpu'" in e for e in errors), errors)
        self.assertTrue(any("Orphan top-level module 'app/jni/audio'" in e for e in errors), errors)
        self.assertTrue(any("owns path 'app/does-not-exist' does not exist" in e for e in errors), errors)
        self.assertTrue(any("invalid owns path '.'" in e for e in errors), errors)

        # Remove `wm` from owns -> fixed required module orphan detected
        self._write(
            ".agents/maps/runtime.md",
            "<!-- owns: janux, app/jni -->\n<!-- tests: make test-janux -->\n\n# Runtime\n",
        )
        errors, _ = MOD.run_checks(self.root)
        self.assertTrue(any("Orphan top-level module 'wm'" in e for e in errors), errors)


if __name__ == "__main__":
    unittest.main()
