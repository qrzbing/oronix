#!/usr/bin/env python3
"""Verify compiled classes.dex preserves all Manifest & JNI runtime contracts.

Runs on both R8 (release) and D8 (debug) builds to prevent silent shrinking or
renaming regressions across AndroidManifest components and C->Java JNI bridges.
"""

import glob
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
COMPONENT_TAGS = {"application", "activity", "activity-alias", "service", "provider", "receiver"}
JNI_ANCHORS = {
    "today.honkai.oronix.WaylandServer",
    "today.honkai.oronix.PulseServer",
    "today.honkai.oronix.GamepadServer",
    "today.honkai.oronix.PtyBridge",
}


def parse_dex(dexdump_bin, dex_path):
    """Parse classes, methods, native methods, and type refs from dexdump output."""
    out = subprocess.check_output([dexdump_bin, dex_path]).decode("utf-8", "replace")
    methods_by_cls = {}
    native_methods = []
    cur_cls = None
    last_name = None
    last_type = None
    in_methods = False

    for line in out.splitlines():
        mc = re.match(r"^\s*Class descriptor\s*:\s*'L([^;]+);'", line)
        if mc:
            cur_cls = mc.group(1).replace("/", ".")
            methods_by_cls.setdefault(cur_cls, set())
            last_name = None
            last_type = None
            in_methods = False
            continue
        if not cur_cls:
            continue
        if re.match(r"^\s*(Direct|Virtual) methods\s*-", line):
            in_methods = True
            last_name = None
            last_type = None
            continue
        if re.match(r"^\s*(Static|Instance) fields\s*-", line):
            in_methods = False
            last_name = None
            last_type = None
            continue
        if not in_methods:
            continue
        mn = re.match(r"^\s*name\s*:\s*'([^']+)'", line)
        if mn:
            last_name = mn.group(1)
            last_type = None
            continue
        mt = re.match(r"^\s*type\s*:\s*'(\([^']*\)[^']*)'", line)
        if mt and last_name is not None:
            last_type = mt.group(1)
            methods_by_cls[cur_cls].add(last_name + last_type)
            continue
        ma = re.match(r"^\s*access\s*:\s*0x[0-9a-fA-F]+\s+\(([^)]+)\)", line)
        if ma and last_name is not None and last_type is not None:
            if "NATIVE" in ma.group(1):
                native_methods.append((cur_cls, last_name, last_type))
            last_name = None
            last_type = None

    return methods_by_cls, native_methods, out


def parse_manifest_components(manifest_path):
    root = ET.parse(manifest_path).getroot()
    pkg = root.attrib["package"]
    comps = []
    for elem in root.iter():
        tag = elem.tag.split("}", 1)[-1]
        if tag not in COMPONENT_TAGS:
            continue
        name = elem.attrib.get(ANDROID_NS + "name")
        if not name:
            continue
        if name.startswith("."):
            fqcn = pkg + name
        elif "." not in name:
            fqcn = pkg + "." + name
        else:
            fqcn = name
        comps.append((tag, fqcn))
    return comps


def parse_c_jni_callbacks():
    """Extract every C->Java static callback looked up via GetStaticMethodID."""
    callbacks = []

    with open("app/jni/wayland/wl_cb.c", "r", encoding="utf-8") as f:
        wl_src = f.read()
    for m in re.finditer(
        r'\{\s*&g_mid_[A-Za-z0-9_]+\s*,\s*"([A-Za-z0-9_]+)"\s*,\s*"(\([^"]+\)[^"]+)"\s*\}',
        wl_src,
    ):
        callbacks.append(("today.honkai.oronix.WaylandServer", m.group(1) + m.group(2)))

    static_mid_re = re.compile(
        r'GetStaticMethodID\s*\([^,]+,\s*[^,]+,\s*"([A-Za-z0-9_]+)"\s*,\s*"(\([^"]+\)[^"]+)"\s*\)'
    )
    for c_path, cls_name in (
        ("app/jni/audio/pabridge.c", "today.honkai.oronix.PulseServer"),
        ("app/jni/gamepad/gpbridge.c", "today.honkai.oronix.GamepadServer"),
    ):
        with open(c_path, "r", encoding="utf-8") as f:
            for m in static_mid_re.finditer(f.read()):
                callbacks.append((cls_name, m.group(1) + m.group(2)))

    known_mid_files = {
        os.path.normpath("app/jni/wayland/wl_cb.c"),
        os.path.normpath("app/jni/audio/pabridge.c"),
        os.path.normpath("app/jni/gamepad/gpbridge.c"),
    }
    any_mid_re = re.compile(
        r'Get(?:Static)?MethodID\s*\([^,]+,\s*[^,]+,\s*"([A-Za-z0-9_]+)"\s*,\s*"(\([^"]+\)[^"]+)"\s*\)'
    )
    for c_path in sorted(glob.glob("app/jni/**/*.c", recursive=True)):
        norm = os.path.normpath(c_path)
        if norm in known_mid_files:
            continue
        with open(c_path, "r", encoding="utf-8") as f:
            for m in any_mid_re.finditer(f.read()):
                raise RuntimeError(
                    f"Unregistered JNI callback lookup in {c_path}: {m.group(1)}{m.group(2)} "
                    "(register in app/proguard-rules.pro and tools/verify-dex-contracts.py)"
                )

    return callbacks


def parse_c_jni_exports():
    exports = set()
    for c_path in glob.glob("app/jni/**/*.c", recursive=True):
        with open(c_path, "r", encoding="utf-8") as f:
            for m in re.finditer(r"\b(Java_[A-Za-z0-9_]+)\s*\(", f.read()):
                exports.add(m.group(1))
    return exports


def jni_mangle(cls_name, method_name):
    def esc(s):
        return s.replace("_", "_1").replace(".", "_")

    return f"Java_{esc(cls_name)}_{esc(method_name)}"


def verify_app(dexdump_bin, dex_path):
    methods_by_cls, native_methods, _ = parse_dex(dexdump_bin, dex_path)
    errors = []

    comps = parse_manifest_components("app/AndroidManifest.xml")
    if len(comps) < 10:
        errors.append(f"Unexpectedly few manifest components parsed: {len(comps)}")
    for tag, fqcn in comps:
        if fqcn not in methods_by_cls:
            errors.append(f"Missing manifest <{tag}> class in DEX: {fqcn}")
        elif "<init>()V" not in methods_by_cls[fqcn]:
            errors.append(f"Missing default <init>()V on manifest <{tag}> class: {fqcn}")

    callbacks = parse_c_jni_callbacks()
    if len(callbacks) < 20:
        errors.append(f"Unexpectedly few C->Java JNI callbacks parsed: {len(callbacks)}")
    for cls_name, sig in callbacks:
        if sig not in methods_by_cls.get(cls_name, ()):
            errors.append(f"Missing C->Java JNI callback in DEX: {cls_name}.{sig}")

    c_exports = parse_c_jni_exports()
    if not native_methods:
        errors.append("No native methods found in DEX")
    for cls_name, method_name, method_type in native_methods:
        if cls_name not in JNI_ANCHORS:
            errors.append(f"Native method on unexpected/renamed class: {cls_name}.{method_name}{method_type}")
            continue
        sym = jni_mangle(cls_name, method_name)
        if sym not in c_exports:
            errors.append(f"Native method {cls_name}.{method_name}{method_type} has no C export {sym}")

    if errors:
        for err in errors:
            print(f"ERROR: {err}", file=sys.stderr)
        return 1
    print(
        f"DEX contracts verified (app): {len(comps)} manifest components, "
        f"{len(callbacks)} JNI callbacks, {len(native_methods)} native methods, "
        f"{len(methods_by_cls)} classes"
    )
    return 0


def verify_keybridge(dexdump_bin, dex_path):
    methods_by_cls, native_methods, raw_dump = parse_dex(dexdump_bin, dex_path)
    errors = []

    comps = parse_manifest_components("keybridge/AndroidManifest.xml")
    if len(comps) < 3:
        errors.append(f"Unexpectedly few keybridge manifest components parsed: {len(comps)}")
    for tag, fqcn in comps:
        if fqcn not in methods_by_cls:
            errors.append(f"Missing keybridge manifest <{tag}> class in DEX: {fqcn}")
        elif "<init>()V" not in methods_by_cls[fqcn]:
            errors.append(f"Missing default <init>()V on keybridge <{tag}> class: {fqcn}")

    if native_methods:
        errors.append(f"KeyBridge DEX must not declare native methods: {native_methods}")
    if "KeybindingLogic" in raw_dump:
        errors.append("KeyBridge DEX contains dangling KeybindingLogic reference")

    if errors:
        for err in errors:
            print(f"ERROR: {err}", file=sys.stderr)
        return 1
    print(
        f"DEX contracts verified (keybridge): {len(comps)} manifest components, "
        f"0 native methods, 0 KeybindingLogic refs, {len(methods_by_cls)} classes"
    )
    return 0


def main():
    if len(sys.argv) != 4 or sys.argv[1] not in ("app", "keybridge"):
        print(f"Usage: {sys.argv[0]} <app|keybridge> <dexdump> <classes.dex>", file=sys.stderr)
        return 2
    target, dexdump_bin, dex_path = sys.argv[1:4]
    if not os.path.isfile(dex_path):
        print(f"ERROR: DEX file not found: {dex_path}", file=sys.stderr)
        return 1
    if target == "app":
        return verify_app(dexdump_bin, dex_path)
    return verify_keybridge(dexdump_bin, dex_path)


if __name__ == "__main__":
    sys.exit(main())
