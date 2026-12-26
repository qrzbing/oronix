#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JANUX_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

CC="${CC:-gcc}"
ARCH="$(uname -m)"
SUITE="${SUITE:-all}"
BUILD_DIR="${BUILD_DIR:-$REPO_ROOT/build/janux-test}"
BENCH_MODE=0
BENCH_ARGS=()

while [ $# -gt 0 ]; do
    case "$1" in
        --bench) BENCH_MODE=1; shift ;;
        --json|--markdown) BENCH_ARGS+=("$1"); shift ;;
        --suite=*) SUITE="${1#--suite=}"; shift ;;
        --suite) SUITE="$2"; shift 2 ;;
        -h|--help)
            cat <<'EOF'
Usage: janux/test/run.sh [--suite <name>] [--bench [--json|--markdown]]
Suites: fs, proc, sig, sysv, execmod, android, vinput, vusb, mount, robind, all (default)
Env:    CC, JANUX_BIN, JANUX_SRC, BUILD_DIR, SUITE
EOF
            exit 0
            ;;
        *) echo "ERROR: unknown option '$1'" >&2; exit 2 ;;
    esac
done

# Auto-probe JANUX_BIN, JANUX_SRC, and vinput protocol header dir
resolve_janux_bin() {
    if [ -n "${JANUX_BIN:-}" ]; then
        [ -f "$JANUX_BIN" ] && [ -x "$JANUX_BIN" ] && { echo "$JANUX_BIN"; return 0; }
        echo "ERROR: JANUX_BIN='$JANUX_BIN' is not an executable file" >&2; exit 1
    fi
    local cand
    for cand in \
        "$REPO_ROOT/build/janux" \
        "$JANUX_ROOT/janux" \
        "$JANUX_ROOT/build/janux"; do
        if [ -f "$cand" ] && [ -x "$cand" ]; then
            echo "$cand"; return 0
        fi
    done
    echo "ERROR: cannot locate janux binary (build with 'make janux' or set JANUX_BIN)" >&2
    exit 1
}

resolve_janux_src() {
    if [ -n "${JANUX_SRC:-}" ]; then
        [ -f "$JANUX_SRC" ] && { echo "$JANUX_SRC"; return 0; }
        echo "ERROR: JANUX_SRC='$JANUX_SRC' not found" >&2; exit 1
    fi
    local cand
    for cand in "$JANUX_ROOT/janux.c" "$REPO_ROOT/janux/janux.c"; do
        [ -f "$cand" ] && { echo "$cand"; return 0; }
    done
    echo "ERROR: cannot locate janux.c (set JANUX_SRC)" >&2
    exit 1
}

resolve_gp_proto_inc() {
    local cand
    for cand in \
        "$JANUX_ROOT/include" \
        "$REPO_ROOT/janux/include"; do
        [ -f "$cand/jx_vinput_proto.h" ] && { echo "$cand"; return 0; }
    done
    echo ""
}

JANUX_BIN="$(resolve_janux_bin)"
JANUX_SRC="$(resolve_janux_src)"
GP_PROTO_INC="$(resolve_gp_proto_inc)"

LD_HOST="$(readelf -l /bin/sh | sed -n 's/.*\[Requesting program interpreter: \(.*\)\].*/\1/p' | head -n 1)"
LD_NAME="$(basename "$LD_HOST")"
LIBC_HOST="$(ldd /bin/sh | awk '/libc\.so\.6/ {print $3; exit}')"
[ -n "$LD_HOST" ] && [ -r "$LD_HOST" ] || { echo "ERROR: cannot detect dynamic linker from /bin/sh" >&2; exit 1; }
[ -n "$LIBC_HOST" ] && [ -r "$LIBC_HOST" ] || { echo "ERROR: cannot detect libc.so.6 from /bin/sh" >&2; exit 1; }
GUEST_LD="/lib64/$LD_NAME"

mkdir -p "$BUILD_DIR"
STAMP_FILE="$BUILD_DIR/.build-stamp"
BUILD_SIG="${CC}|${ARCH}|${GUEST_LD}|${GP_PROTO_INC:-none}"
if [ ! -f "$STAMP_FILE" ] || [ "$(cat "$STAMP_FILE" 2>/dev/null || true)" != "$BUILD_SIG" ]; then
    printf '%s\n' "$BUILD_SIG" > "$STAMP_FILE"
fi

CFLAGS_COMMON=(-O2 -Wall -Wextra -Werror)
GUEST_LDFLAGS=(-Wl,--dynamic-linker="$GUEST_LD" -Wl,--disable-new-dtags -Wl,-rpath,/usr/lib)

needs_build() {
    local out="$1"; shift
    [ ! -x "$out" ] && return 0
    [ "$STAMP_FILE" -nt "$out" ] && return 0
    local dep
    for dep in "$@"; do
        [ -e "$dep" ] && [ "$dep" -nt "$out" ] && return 0
    done
    return 1
}

build_guest() {
    local name="$1" src="$2"; shift 2
    local out="$BUILD_DIR/$name"
    if needs_build "$out" "$src" "$SCRIPT_DIR/harness.h" "${GP_PROTO_INC:+$GP_PROTO_INC/jx_vinput_proto.h}" "${GP_PROTO_INC:+$GP_PROTO_INC/jx_vusb_proto.h}"; then
        "$CC" "${CFLAGS_COMMON[@]}" -I"$SCRIPT_DIR" "$@" "${GUEST_LDFLAGS[@]}" "$src" -o "$out"
    fi
}

build_host() {
    local name="$1" src="$2"; shift 2
    local out="$BUILD_DIR/$name"
    if needs_build "$out" "$src" "${GP_PROTO_INC:+$GP_PROTO_INC/jx_vinput_proto.h}" "${GP_PROTO_INC:+$GP_PROTO_INC/jx_vusb_proto.h}"; then
        "$CC" "${CFLAGS_COMMON[@]}" "$@" "$src" -o "$out"
    fi
}

ROOT="$(mktemp -d /tmp/janux-test.XXXXXX)"
BIND_HOST="$(mktemp -d /tmp/janux-bind.XXXXXX)"
BIND_SUB="$(mktemp -d /tmp/janux-bindsub.XXXXXX)"
VINPUT_DIR="$(mktemp -d /tmp/janux-vinput.XXXXXX)"
VINPUT_SRV_PID=""
VUSB_DIR="$(mktemp -d /tmp/janux-vusb.XXXXXX)"
VUSB_LONG_DIR=""
VUSB_SRV_PID=""
RO_BIND_HOST="$(mktemp -d /tmp/janux-robind.XXXXXX)"
RO_BIND_RW_SUB="$(mktemp -d /tmp/janux-robind-rw.XXXXXX)"
BIND_LINK="${BIND_HOST}-link"
ln -s "$BIND_HOST" "$BIND_LINK"
echo "hello-from-host" > "$BIND_HOST/hi.txt"
echo "hello-from-sub" > "$BIND_SUB/sub.txt"

cleanup() {
    [ -n "$VINPUT_SRV_PID" ] && kill "$VINPUT_SRV_PID" 2>/dev/null || true
    [ -n "$VUSB_SRV_PID" ] && kill "$VUSB_SRV_PID" 2>/dev/null || true
    chmod -R u+w "$ROOT/nix" "$ROOT/tmp" 2>/dev/null || true
    rm -rf "$ROOT" "$BIND_HOST" "$BIND_SUB" "$BIND_LINK" "$VINPUT_DIR" "$VUSB_DIR" ${VUSB_LONG_DIR:+"$VUSB_LONG_DIR"} "$RO_BIND_HOST" "$RO_BIND_RW_SUB"
}
trap cleanup EXIT

setup_rootfs() {
    mkdir -p "$ROOT/usr/bin" "$ROOT/usr/lib" "$ROOT/usr/share/d1/d2/d3/d4" "$ROOT/etc" "$ROOT/tmp" "$ROOT/dev/shm" "$ROOT/home/alice" "$ROOT/mnt/shared/sub"
    echo "deep-ok" > "$ROOT/usr/share/d1/d2/d3/d4/deep.txt"
    ln -s /usr/bin "$ROOT/bin"
    ln -s /usr/lib "$ROOT/lib"
    ln -s /usr/lib "$ROOT/lib64"
    cp -L "$LD_HOST" "$ROOT/usr/lib/$LD_NAME"
    cp -L "$LIBC_HOST" "$ROOT/usr/lib/libc.so.6"
    cat > "$ROOT/etc/os-release" <<'EOF'
NAME="Synthetic Oronix Test RootFS"
ID=oronix-test
EOF
    mkdir -p "$ROOT/nix/store/ro-pkg/share/icons" "$ROOT/nix/store/ro-pkg/share/empty" "$ROOT/nix/store/ro-pkg/share/bound" \
             "$ROOT/nix/store/ro-pkg2/share" "$ROOT/nix/store/rw-pkg"
    echo "ok" > "$ROOT/nix/store/ro-pkg/share/icons/ok.txt"
    echo "ok2" > "$ROOT/nix/store/ro-pkg2/share/ok2.txt"
    ln -s /etc "$ROOT/nix/store/ro-pkg/share/link_to_etc"
    chmod 0555 "$ROOT/nix/store/ro-pkg/share/empty" "$ROOT/nix/store/ro-pkg/share/icons" \
               "$ROOT/nix/store/ro-pkg/share/bound" "$ROOT/nix/store/ro-pkg/share" "$ROOT/nix/store/ro-pkg" \
               "$ROOT/nix/store/ro-pkg2/share" "$ROOT/nix/store/ro-pkg2"
}

assert_eq() {
    local want="$1" got="$2" label="$3"
    [ "$got" = "$want" ] || { echo "FAIL ($label): want '$want', got '$got'" >&2; exit 1; }
}

run_capture_stderr() {
    local errfile="$1"; shift
    local out rc=0
    out="$("$@" 2>"$errfile")" || rc=$?
    if [ "$rc" -ne 0 ]; then
        echo "FAIL (exit $rc): $*" >&2
        if [ -s "$errfile" ]; then
            echo "--- captured stderr ($errfile) ---" >&2
            cat "$errfile" >&2
            echo "--- end stderr ---" >&2
        fi
        return "$rc"
    fi
    printf '%s' "$out"
}

setup_rootfs

if [ "$BENCH_MODE" -eq 1 ]; then
    build_guest bench "$SCRIPT_DIR/bench.c"
    cp "$BUILD_DIR/bench" "$ROOT/usr/bin/bench"
    EM_RES="$(ORONIX_TEST_FORCE_EXECMOD_FALLBACK=1 "$JANUX_BIN" "$ROOT" /bin/bench --execmod-probe)"
    exec "$JANUX_BIN" "$ROOT" /bin/bench --execmod-result="$EM_RES" "${BENCH_ARGS[@]}"
fi

MANY_BINDS=()
for i in $(seq 1 126); do
    MANY_BINDS+=(-b "/nonexistent-bind-$i:/mnt/extra-$i")
done

suite_fs() {
    build_guest test_fs_path "$SCRIPT_DIR/test_fs_path.c"
    cp "$BUILD_DIR/test_fs_path" "$ROOT/usr/bin/test_fs_path"

    assert_eq "FS_PATH_OK" "$("$JANUX_BIN" "$ROOT" /bin/test_fs_path)" "fs/path core checks"
    assert_eq "NIX_BIND_OK" "$("$JANUX_BIN" -b "$BIND_SUB:/nix/store/ro-pkg/share/bound" "$ROOT" /bin/test_fs_path --nix-bind)" "per-entry nix_cache child-bind safety"
    assert_eq "NOFAKEROOT_FSTAT_OK" "$("$JANUX_BIN" --no-fake-root "$ROOT" /bin/test_fs_path --no-fake-root-fstat)" "--no-fake-root untrapped fstat"
    assert_eq "BIND_OK" "$("$JANUX_BIN" -b "$BIND_LINK:/mnt/shared" -b "$BIND_SUB:/mnt/shared/sub" "$ROOT" /bin/test_fs_path --bind)" "bind mounts"
    assert_eq "guest-ok" "$(cat "$BIND_HOST/from_guest.txt")" "bind write visible on host"
    assert_eq "BIND_OK" "$("$JANUX_BIN" "${MANY_BINDS[@]}" -b "$BIND_LINK:/mnt/shared" -b "$BIND_SUB:/mnt/shared/sub" "$ROOT" /bin/test_fs_path --bind)" "128 bind mounts"
    local rc129=0
    "$JANUX_BIN" "${MANY_BINDS[@]}" -b "/nonexistent-bind-127:/mnt/extra-127" \
        -b "$BIND_LINK:/mnt/shared" -b "$BIND_SUB:/mnt/shared/sub" \
        "$ROOT" /bin/test_fs_path --bind >/dev/null 2>&1 || rc129=$?
    [ "$rc129" -ne 0 ] || { echo "FAIL: 129th bind mount must fail" >&2; exit 1; }
}

suite_proc() {
    build_guest test_proc_cred "$SCRIPT_DIR/test_proc_cred.c"
    cp "$BUILD_DIR/test_proc_cred" "$ROOT/usr/bin/test_proc_cred"
    ln -sf /usr/bin/test_proc_cred "$ROOT/usr/bin/echo"

    assert_eq "PROC_CRED_OK" "$("$JANUX_BIN" "$ROOT" /bin/test_proc_cred)" "proc/cred core checks"
    assert_eq "UID=$(id -u)" "$("$JANUX_BIN" --no-fake-root "$ROOT" /bin/test_proc_cred --uid --check)" "--no-fake-root UID"
    assert_eq "HOME=/home/alice USER=alice LOGNAME=alice CWD=/home/alice UID=$(id -u)" \
        "$(USER=host LOGNAME=host HOME=/host "$JANUX_BIN" --no-fake-root --user alice "$ROOT" /bin/test_proc_cred --user-env)" \
        "--no-fake-root --user alice"
    local bad rc
    for bad in ../bad root 1bad "a:b" Alice; do
        rc=0
        "$JANUX_BIN" --no-fake-root --user "$bad" "$ROOT" /bin/test_proc_cred --user-env >/dev/null 2>&1 || rc=$?
        [ "$rc" -eq 2 ] || { echo "FAIL: expected exit 2 for --user '$bad', got $rc" >&2; exit 1; }
    done

    local host_auxv
    host_auxv="$("$LD_HOST" --library-path "$ROOT/usr/lib" "$ROOT/usr/bin/test_proc_cred" --auxv)"
    [ -n "$host_auxv" ] || { echo "FAIL: cannot read host auxv via $LD_HOST" >&2; exit 1; }
    assert_eq "$host_auxv" "$("$JANUX_BIN" "$ROOT" /bin/test_proc_cred --auxv)" "auxv forwarding"

    assert_eq "PROC_IDENTITY_OK" "$("$JANUX_BIN" "$ROOT" /bin/test_proc_cred --proc-identity arg1 arg2)" "proc identity"
    assert_eq "PROC_IDENTITY_OK" "$("$JANUX_BIN" "${MANY_BINDS[@]}" "$ROOT" /bin/test_proc_cred --proc-identity arg1 arg2)" "proc identity multi-page host argv"
    printf '#!/bin/test_proc_cred --init-sc\n' > "$ROOT/tmp/init_script.sh"
    chmod 0755 "$ROOT/tmp/init_script.sh"
    assert_eq "INIT_SCRIPT_OK" "$("$JANUX_BIN" "$ROOT" /tmp/init_script.sh hello)" "initial shebang script"

    # ORONIX_NO_SANDBOX auto --no-sandbox injection
    mkdir -p "$ROOT/opt/fake-chr"
    cp "$BUILD_DIR/test_proc_cred" "$ROOT/opt/fake-chr/chromium"
    cp "$BUILD_DIR/test_proc_cred" "$ROOT/opt/fake-chr/chrome-sandbox"
    cp "$BUILD_DIR/test_proc_cred" "$ROOT/opt/fake-chr/chrome_crashpad_handler"
    ln -sf /nix/store/fake-dangling-icudtl "$ROOT/opt/fake-chr/icudtl.dat"
    touch "$ROOT/opt/fake-chr/resources.pak" "$ROOT/opt/fake-chr/chrome_100_percent.pak"
    rm -f "$ROOT/opt/fake-chr/libcef.so"
    assert_eq "--print-args|https://a" "$(env -u ORONIX_NO_SANDBOX "$JANUX_BIN" "$ROOT" /opt/fake-chr/chromium --print-args https://a)" "no-sandbox disabled without env"
    assert_eq "--no-sandbox|--print-args|https://a" "$(ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "$ROOT" /opt/fake-chr/chromium --print-args https://a)" "no-sandbox injected on chromium"
    assert_eq "--print-args|--no-sandbox" "$(ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "$ROOT" /opt/fake-chr/chromium --print-args --no-sandbox)" "no-sandbox no duplicate"
    assert_eq "--type=renderer|--print-args" "$(ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "$ROOT" /opt/fake-chr/chromium --type=renderer --print-args)" "no-sandbox skip --type="
    assert_eq "--print-args" "$(ORONIX_NO_SANDBOX=1 ELECTRON_RUN_AS_NODE=1 "$JANUX_BIN" "$ROOT" /opt/fake-chr/chromium --print-args)" "no-sandbox skip ELECTRON_RUN_AS_NODE"
    assert_eq "--no-sandbox|--print-args" "$(ORONIX_NO_SANDBOX=1 ELECTRON_RUN_AS_NODE=0 "$JANUX_BIN" "$ROOT" /opt/fake-chr/chromium --print-args)" "no-sandbox inject RUN_AS_NODE=0"
    assert_eq "--print-args" "$(ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "$ROOT" /opt/fake-chr/chrome-sandbox --print-args)" "no-sandbox skip chrome-sandbox"
    assert_eq "--print-args" "$(ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "$ROOT" /opt/fake-chr/chrome_crashpad_handler --print-args)" "no-sandbox skip crashpad"
    assert_eq "--print-args" "$(ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "$ROOT" /bin/test_proc_cred --print-args)" "no-sandbox skip non-chromium"
    touch "$ROOT/opt/fake-chr/libcef.so"
    assert_eq "--print-args" "$(ORONIX_NO_SANDBOX=1 "$JANUX_BIN" "$ROOT" /opt/fake-chr/chromium --print-args)" "no-sandbox skip libcef.so"

    # User-space binfmt (pure C ELF32/ELF64 emitter, zero python3)
    "$JANUX_BIN" "$ROOT" /bin/test_proc_cred --emit-foreign /tmp/fake_i386 /tmp/fake_x86_64
    assert_eq "/tmp/fake_i386 foo bar" "$(ORONIX_BINFMT_I386=/bin/echo "$JANUX_BIN" "$ROOT" /tmp/fake_i386 foo bar)" "binfmt EM_386"
    assert_eq "/tmp/fake_i386 baz" "$(env -u ORONIX_BINFMT_I386 ORONIX_BINFMT_X86_64=/bin/echo "$JANUX_BIN" "$ROOT" /tmp/fake_i386 baz)" "binfmt EM_386 fallback"
    assert_eq "/tmp/fake_i386 stale" "$(ORONIX_BINFMT_I386=/nonexistent/box64 ORONIX_BINFMT_X86_64=/bin/echo "$JANUX_BIN" "$ROOT" /tmp/fake_i386 stale)" "binfmt EM_386 stale override"
    rc=0; ORONIX_BINFMT_I386=bin/echo env -u ORONIX_BINFMT_X86_64 "$JANUX_BIN" "$ROOT" /tmp/fake_i386 rel >/dev/null 2>&1 || rc=$?
    [ "$rc" -ne 0 ] || { echo "FAIL: relative ORONIX_BINFMT_I386 must fail" >&2; exit 1; }
    rc=0; ORONIX_BINFMT_DISABLE=1 ORONIX_BINFMT_I386=/bin/echo "$JANUX_BIN" "$ROOT" /tmp/fake_i386 foo >/dev/null 2>&1 || rc=$?
    [ "$rc" -ne 0 ] || { echo "FAIL: ORONIX_BINFMT_DISABLE=1 must reject EM_386" >&2; exit 1; }
    rc=0; ORONIX_BINFMT_I386=/tmp/fake_i386 "$JANUX_BIN" "$ROOT" /tmp/fake_i386 foo >/dev/null 2>&1 || rc=$?
    [ "$rc" -ne 0 ] || { echo "FAIL: self-referencing binfmt must fail without loop" >&2; exit 1; }
    if [ "$ARCH" = "aarch64" ] || [ "$ARCH" = "arm64" ]; then
        assert_eq "/tmp/fake_x86_64 x64arg" "$(ORONIX_BINFMT_X86_64=/bin/echo "$JANUX_BIN" "$ROOT" /tmp/fake_x86_64 x64arg)" "binfmt EM_X86_64 on aarch64"
        rc=0; ORONIX_BINFMT_DISABLE=1 ORONIX_BINFMT_X86_64=/bin/echo "$JANUX_BIN" "$ROOT" /tmp/fake_x86_64 x64arg >/dev/null 2>&1 || rc=$?
        [ "$rc" -ne 0 ] || { echo "FAIL: ORONIX_BINFMT_DISABLE=1 must reject EM_X86_64 on aarch64" >&2; exit 1; }
        rc=0; ORONIX_BINFMT_X86_64=/tmp/fake_x86_64 "$JANUX_BIN" "$ROOT" /tmp/fake_x86_64 x64arg >/dev/null 2>&1 || rc=$?
        [ "$rc" -ne 0 ] || { echo "FAIL: self-referencing EM_X86_64 binfmt must fail without loop" >&2; exit 1; }
    fi
}

suite_sig() {
    build_guest test_sig_seccomp "$SCRIPT_DIR/test_sig_seccomp.c"
    cp "$BUILD_DIR/test_sig_seccomp" "$ROOT/usr/bin/test_sig_seccomp"

    assert_eq "SIG_SECCOMP_OK" "$("$JANUX_BIN" "$ROOT" /bin/test_sig_seccomp)" "sig/seccomp core checks"
    assert_eq "PTRACE_ALLOW_OK" "$(ORONIX_ALLOW_PTRACE_ATTACH=1 "$JANUX_BIN" "$ROOT" /bin/test_sig_seccomp --ptrace-allow)" "ORONIX_ALLOW_PTRACE_ATTACH=1 initial env"
    assert_eq "VINPUT_BPF_BYPASS_OK" "$("$JANUX_BIN" "$ROOT" /bin/test_sig_seccomp --vinput-bpf-bypass)" "vinput BPF bypass (runtime disabled)"

    local novinput_bin="$BUILD_DIR/janux_novinput"
    local src_dir; src_dir="$(dirname "$JANUX_SRC")"
    local arch_flags=()
    if [ "$ARCH" = "aarch64" ] || [ "$ARCH" = "arm64" ]; then
        arch_flags=(-mno-outline-atomics -mbranch-protection=none)
    fi
    if needs_build "$novinput_bin" "$JANUX_SRC" "$src_dir"/include/*.h "$src_dir"/src/*.c; then
        "$CC" "${CFLAGS_COMMON[@]}" -DJANUX_ENABLE_VINPUT=0 -fvisibility=hidden -ffreestanding -nostdlib \
            -fno-stack-protector -fno-asynchronous-unwind-tables -fPIE \
            -I"$src_dir/include" "${arch_flags[@]}" \
            -static-pie -Wl,--no-dynamic-linker -o "$novinput_bin" "$JANUX_SRC"
    fi
    if readelf -r "$novinput_bin" | grep -qE 'R_(X86_64|AARCH64)_'; then
        echo "FAIL: relocations in JANUX_ENABLE_VINPUT=0 build" >&2; exit 1
    fi
    if readelf -l "$novinput_bin" | grep -q 'INTERP'; then
        echo "FAIL: PT_INTERP in JANUX_ENABLE_VINPUT=0 build" >&2; exit 1
    fi
    assert_eq "VINPUT_BPF_BYPASS_OK" "$("$novinput_bin" "$ROOT" /bin/test_sig_seccomp --vinput-bpf-bypass)" "JANUX_ENABLE_VINPUT=0 build bypass"
}

suite_sysv() {
    build_guest test_sysv "$SCRIPT_DIR/test_sysv.c"
    cp "$BUILD_DIR/test_sysv" "$ROOT/usr/bin/test_sysv"

    assert_eq "SYSV_OK" "$("$JANUX_BIN" "$ROOT" /bin/test_sysv)" "SysV shm/sem + 1024-slot reclaim"
    rm -rf "$ROOT/dev/shm/.sysv"
    mkdir -p "$ROOT/dev/shm/.sysv"
    dd if=/dev/zero of="$ROOT/dev/shm/.sysv/state" bs=4096 count=1 status=none
    assert_eq "SYSV_V1_UPGRADE_OK" "$("$JANUX_BIN" "$ROOT" /bin/test_sysv --sysv-v1-upgrade)" "SysV .sysv/state v1->v2 upgrade"
}

suite_execmod() {
    build_guest test_execmod_elf "$SCRIPT_DIR/test_execmod_elf.c"
    cp "$BUILD_DIR/test_execmod_elf" "$ROOT/usr/bin/test_execmod_elf"

    assert_eq "EXECMOD_ELF_OK" "$("$JANUX_BIN" "$ROOT" /bin/test_execmod_elf)" "normal mprotect + ET_EXEC VA + bad PT_INTERP"
    assert_eq "EXECMOD_FALLBACK_OK" "$(ORONIX_TEST_FORCE_EXECMOD_FALLBACK=1 "$JANUX_BIN" "$ROOT" /bin/test_execmod_elf --execmod-fallback)" "forced execmod fallback"

    # End-to-end zinkkopper LD_PRELOAD restoration tests (valid dummy DSOs + static ELF + ld-musl interp + JANUX_ENABLE_BINFMT=0)
    local arch_flags=()
    if [ "$ARCH" = "aarch64" ] || [ "$ARCH" = "arm64" ]; then
        arch_flags=(-mno-outline-atomics -mbranch-protection=none)
    fi
    local dso_zink="$BUILD_DIR/libdummy_zink.so"
    local dso_other="$BUILD_DIR/libdummy_other.so"
    local static_probe="$BUILD_DIR/static_env_probe"
    local musl_guest="$BUILD_DIR/test_execmod_elf_musl"
    if needs_build "$dso_zink" "$SCRIPT_DIR/test_execmod_elf.c"; then
        "$CC" "${CFLAGS_COMMON[@]}" -DDUMMY_ZINK_DSO -shared -fPIC -nostdlib -fno-stack-protector \
            "${arch_flags[@]}" "$SCRIPT_DIR/test_execmod_elf.c" -o "$dso_zink"
    fi
    if needs_build "$dso_other" "$SCRIPT_DIR/test_execmod_elf.c"; then
        "$CC" "${CFLAGS_COMMON[@]}" -DDUMMY_OTHER_DSO -shared -fPIC -nostdlib -fno-stack-protector \
            "${arch_flags[@]}" "$SCRIPT_DIR/test_execmod_elf.c" -o "$dso_other"
    fi
    if needs_build "$static_probe" "$SCRIPT_DIR/test_execmod_elf.c"; then
        "$CC" "${CFLAGS_COMMON[@]}" -DSTATIC_ENV_PROBE -fvisibility=hidden -ffreestanding -nostdlib \
            -fno-stack-protector -fno-asynchronous-unwind-tables -fPIE "${arch_flags[@]}" \
            -static-pie -Wl,--no-dynamic-linker "$SCRIPT_DIR/test_execmod_elf.c" -o "$static_probe"
    fi
    if readelf -l "$static_probe" | grep -q 'INTERP'; then
        echo "FAIL: static_env_probe must not have PT_INTERP" >&2; exit 1
    fi
    if needs_build "$musl_guest" "$SCRIPT_DIR/test_execmod_elf.c" "$SCRIPT_DIR/harness.h"; then
        "$CC" "${CFLAGS_COMMON[@]}" -I"$SCRIPT_DIR" \
            -Wl,--dynamic-linker=/lib64/ld-musl-test.so.1 -Wl,--disable-new-dtags -Wl,-rpath,/usr/lib \
            "$SCRIPT_DIR/test_execmod_elf.c" -o "$musl_guest"
    fi

    mkdir -p "$ROOT/run/user/0"
    cp "$dso_zink" "$ROOT/run/user/0/libzinkkopper.so"
    cp "$dso_other" "$ROOT/run/user/0/libother_dummy.so"
    cp "$static_probe" "$ROOT/usr/bin/static_env_probe"
    cp -L "$LD_HOST" "$ROOT/usr/lib/ld-musl-test.so.1"
    cp "$musl_guest" "$ROOT/usr/bin/test_execmod_elf_musl"

    assert_eq "ZINK_PRELOAD_OK" \
        "$("$JANUX_BIN" "$ROOT" /bin/test_execmod_elf --zink-preload)" \
        "zinkkopper LD_PRELOAD restore matrix (fake-root)"
    assert_eq "ZINK_PRELOAD_OK" \
        "$("$JANUX_BIN" --no-fake-root "$ROOT" /bin/test_execmod_elf --zink-preload)" \
        "zinkkopper LD_PRELOAD restore matrix (no-fake-root)"

    # Direct initial-exec restoration check (c_main strips host LD_*, exec_guest_image restores shim)
    assert_eq "PRELOAD=/run/user/0/libzinkkopper.so|ZINK=0x5a1c|OTHER=0x0|FIRST=2" \
        "$(env -u ORONIX_DISABLE_ZINK_SHIM -u VK_DRIVER_FILES -u VK_ICD_FILENAMES \
            WAYLAND_DISPLAY=wayland-0 MESA_LOADER_DRIVER_OVERRIDE=zink \
            "$JANUX_BIN" "$ROOT" /bin/test_execmod_elf --zink-child)" \
        "zinkkopper LD_PRELOAD restore on initial exec"

    # Case H3: unreadable shim file (non-root host only)
    if [ "$(id -u)" -ne 0 ]; then
        chmod 000 "$ROOT/run/user/0/libzinkkopper.so"
        assert_eq "ZINK_PRELOAD_UNREADABLE_OK" \
            "$("$JANUX_BIN" --no-fake-root "$ROOT" /bin/test_execmod_elf --zink-preload-unreadable)" \
            "zinkkopper LD_PRELOAD skipped on unreadable shim"
        chmod 644 "$ROOT/run/user/0/libzinkkopper.so"
    fi

    # Compile-time JANUX_ENABLE_BINFMT=0 must still restore LD_PRELOAD with 0 relocs & 0 PT_INTERP
    local nobinfmt_bin="$BUILD_DIR/janux_nobinfmt"
    local src_dir; src_dir="$(dirname "$JANUX_SRC")"
    if needs_build "$nobinfmt_bin" "$JANUX_SRC" "$src_dir"/include/*.h "$src_dir"/src/*.c; then
        "$CC" "${CFLAGS_COMMON[@]}" -DJANUX_ENABLE_BINFMT=0 -fvisibility=hidden -ffreestanding -nostdlib \
            -fno-stack-protector -fno-asynchronous-unwind-tables -fPIE \
            -I"$src_dir/include" "${arch_flags[@]}" \
            -static-pie -Wl,--no-dynamic-linker -o "$nobinfmt_bin" "$JANUX_SRC"
    fi
    if readelf -r "$nobinfmt_bin" | grep -qE 'R_(X86_64|AARCH64)_'; then
        echo "FAIL: relocations in JANUX_ENABLE_BINFMT=0 build" >&2; exit 1
    fi
    if readelf -l "$nobinfmt_bin" | grep -q 'INTERP'; then
        echo "FAIL: PT_INTERP in JANUX_ENABLE_BINFMT=0 build" >&2; exit 1
    fi
    assert_eq "ZINK_PRELOAD_OK" \
        "$("$nobinfmt_bin" "$ROOT" /bin/test_execmod_elf --zink-preload)" \
        "zinkkopper LD_PRELOAD restore with JANUX_ENABLE_BINFMT=0"

    # Clean up zink test fixtures so later suites see an untouched rootfs
    rm -rf "$ROOT/run/user/0"
    rm -f "$ROOT/usr/bin/static_env_probe" "$ROOT/usr/bin/test_execmod_elf_musl" "$ROOT/usr/lib/ld-musl-test.so.1"
}

find_host_lsof() {
    if [ -n "${LSOF_BIN:-}" ] && [ -x "$LSOF_BIN" ]; then
        echo "$LSOF_BIN"; return 0
    fi
    if command -v lsof >/dev/null 2>&1; then
        command -v lsof; return 0
    fi
    local cand
    cand="$(ls -d /nix/store/*-lsof-*/bin/lsof 2>/dev/null | head -n 1 || true)"
    if [ -n "$cand" ] && [ -x "$cand" ]; then
        echo "$cand"; return 0
    fi
    echo ""
}

suite_android() {
    build_guest test_android_sim "$SCRIPT_DIR/test_android_sim.c"
    build_host wrap_android_eacces "$SCRIPT_DIR/wrap_android_eacces.c"
    cp "$BUILD_DIR/test_android_sim" "$ROOT/usr/bin/test_android_sim"

    assert_eq "ANDROID_BASELINE_OK" "$("$JANUX_BIN" "$ROOT" /bin/test_android_sim)" "baseline netlink"

    touch "$ROOT/tmp/deny_file" && chmod 000 "$ROOT/tmp/deny_file"
    mkdir -p "$ROOT/tmp/deny_dir" && chmod 000 "$ROOT/tmp/deny_dir"
    local pout
    pout="$("$BUILD_DIR/wrap_android_eacces" --proc-mount "$ROOT/tmp/deny_file" "$ROOT/tmp/deny_dir" \
        "$JANUX_BIN" "$ROOT" /bin/test_android_sim --proc-fallback)"
    chmod 700 "$ROOT/tmp/deny_dir" "$ROOT/tmp/deny_file"
    [ "$pout" = "PROC_FALLBACK_OK" ] || [ "$pout" = "SKIP" ] || { echo "FAIL (proc fallback): got '$pout'" >&2; exit 1; }

    assert_eq "LINKAT_FALLBACK_OK" \
        "$("$BUILD_DIR/wrap_android_eacces" --deny-linkat "$JANUX_BIN" "$ROOT" /bin/test_android_sim --linkat-fallback)" \
        "SELinux linkat EACCES -> copy_file_range fallback"
    assert_eq "LINKAT_FALLBACK_OK" \
        "$("$BUILD_DIR/wrap_android_eacces" --deny-linkat-cfr-enosys "$JANUX_BIN" "$ROOT" /bin/test_android_sim --linkat-fallback-cfr-enosys)" \
        "SELinux linkat EACCES + copy_file_range ENOSYS -> read/write fallback"
    assert_eq "LINKAT_FALLBACK_OK" \
        "$("$BUILD_DIR/wrap_android_eacces" --deny-linkat-cfr-exdev "$JANUX_BIN" "$ROOT" /bin/test_android_sim --linkat-fallback-cfr-exdev)" \
        "SELinux linkat EACCES + copy_file_range EXDEV -> read/write fallback"
    local cfr_err="$ROOT/tmp/cfr_trap.stderr"
    assert_eq "LINKAT_FALLBACK_OK" \
        "$(run_capture_stderr "$cfr_err" "$BUILD_DIR/wrap_android_eacces" --deny-linkat-cfr-trap \
            "$JANUX_BIN" "$ROOT" /bin/test_android_sim --linkat-fallback)" \
        "SELinux linkat EACCES + Zygote copy_file_range SECCOMP_RET_TRAP -> silent read/write fallback"
    assert_eq "" "$(cat "$cfr_err")" "Zygote copy_file_range SECCOMP_RET_TRAP stderr must be empty"
    assert_eq "LINKAT_CFR_EIO_OK" \
        "$("$BUILD_DIR/wrap_android_eacces" --deny-linkat-cfr-eio "$JANUX_BIN" "$ROOT" /bin/test_android_sim --linkat-cfr-eio)" \
        "SELinux linkat EACCES + copy_file_range EIO -> abort & unlink dst (0B skips copy)"
    assert_eq "TCGETS2_FALLBACK_OK" \
        "$("$BUILD_DIR/wrap_android_eacces" --deny-tcgets2 "$JANUX_BIN" "$ROOT" /bin/test_android_sim --tcgets2-fallback)" \
        "SELinux TCGETS2 EACCES -> TCGETS fallback"
    assert_eq "NETLINK_FALLBACK_OK" \
        "$("$BUILD_DIR/wrap_android_eacces" --deny-netlink-all "$JANUX_BIN" "$ROOT" /bin/test_android_sim --netlink-fallback)" \
        "SELinux NETLINK_ROUTE bind+RTM_GETLINK EACCES fallback"
    assert_eq "NETLINK_GETLINK32_OK" \
        "$("$BUILD_DIR/wrap_android_eacces" --deny-netlink-getlink32 "$JANUX_BIN" "$ROOT" /bin/test_android_sim --netlink-getlink32)" \
        "SELinux NETLINK_ROUTE 32B RTM_GETLINK + host RTM_GETADDR fallback"

    local rout rerr
    rerr="$ROOT/tmp/robust.stderr"
    rout="$("$BUILD_DIR/wrap_android_eacces" --trap-robust-list \
        "$JANUX_BIN" "$ROOT" /bin/test_android_sim --robust-list-fallback 2>"$rerr")"
    assert_eq "ROBUST_LIST_FALLBACK_OK" "$rout" \
        "Zygote SECCOMP_RET_TRAP set_robust_list/get_robust_list fallback"
    assert_eq "" "$(cat "$rerr")" \
        "Zygote robust_list fallback stderr must be empty"

    assert_eq "PROC_NET_TCP_OK" \
        "$("$BUILD_DIR/wrap_android_eacces" --deny-proc-net-tcp "$JANUX_BIN" "$ROOT" /bin/test_android_sim --proc-net-tcp)" \
        "SELinux /proc/net/tcp[6] fallback (fake-root)"
    assert_eq "PROC_NET_TCP_OK" \
        "$("$BUILD_DIR/wrap_android_eacces" --deny-proc-net-tcp "$JANUX_BIN" --no-fake-root "$ROOT" /bin/test_android_sim --proc-net-tcp)" \
        "SELinux /proc/net/tcp[6] fallback (no-fake-root)"

    local merr="$ROOT/tmp/memfd.stderr"
    assert_eq "MEMFD_DUP_RO_OK" \
        "$(run_capture_stderr "$merr" "$BUILD_DIR/wrap_android_eacces" --deny-proc-fd-memfd \
            "$JANUX_BIN" "$ROOT" /bin/test_android_sim --memfd-dup-ro)" \
        "SELinux /proc/self/fd/<memfd> scoped DupReadOnly fallback (fake-root)"
    assert_eq "" "$(cat "$merr")" "memfd DupReadOnly fallback stderr must be empty (fake-root)"
    assert_eq "MEMFD_DUP_RO_OK" \
        "$(run_capture_stderr "$merr" "$BUILD_DIR/wrap_android_eacces" --deny-proc-fd-memfd \
            "$JANUX_BIN" --no-fake-root "$ROOT" /bin/test_android_sim --memfd-dup-ro)" \
        "SELinux /proc/self/fd/<memfd> scoped DupReadOnly fallback (no-fake-root)"
    assert_eq "" "$(cat "$merr")" "memfd DupReadOnly fallback stderr must be empty (no-fake-root)"
    assert_eq "MEMFD_NOSYS_FALLBACK_OK" \
        "$(run_capture_stderr "$merr" "$BUILD_DIR/wrap_android_eacces" --deny-proc-fd-memfd --deny-seal-future-write \
            "$JANUX_BIN" "$ROOT" /bin/test_android_sim --memfd-nosys-fallback)" \
        "SELinux /proc/self/fd/<memfd> + no F_SEAL_FUTURE_WRITE Conditional-2B ENOSYS fallback"
    assert_eq "" "$(cat "$merr")" "memfd Conditional-2B ENOSYS fallback stderr must be empty"

    local a10err="$ROOT/tmp/a10_seccomp.stderr"
    assert_eq "ANDROID10_SECCOMP_TRAP_OK" \
        "$(run_capture_stderr "$a10err" "$BUILD_DIR/wrap_android_eacces" --android10-seccomp-trap \
            "$JANUX_BIN" "$ROOT" /bin/test_android_sim --android10-seccomp-trap)" \
        "Android 10 parent SECCOMP_RET_TRAP on statx/pidfd_open/close_range (fake-root)"
    assert_eq "" "$(cat "$a10err")" "Android 10 parent SECCOMP_RET_TRAP stderr must be empty (fake-root)"
    assert_eq "ANDROID10_SECCOMP_TRAP_OK" \
        "$(run_capture_stderr "$a10err" "$BUILD_DIR/wrap_android_eacces" --android10-seccomp-trap \
            "$JANUX_BIN" --no-fake-root "$ROOT" /bin/test_android_sim --android10-seccomp-trap)" \
        "Android 10 parent SECCOMP_RET_TRAP on statx/pidfd_open/close_range (no-fake-root)"
    assert_eq "" "$(cat "$a10err")" "Android 10 parent SECCOMP_RET_TRAP stderr must be empty (no-fake-root)"

    assert_eq "STATX_ENOSYS_BPF_OK" \
        "$(run_capture_stderr "$a10err" "$BUILD_DIR/wrap_android_eacces" --deny-statx-enosys \
            "$JANUX_BIN" "$ROOT" /bin/test_android_sim --statx-enosys-bpf)" \
        "Kernel/parent statx ENOSYS -> zero-trap fast BPF RET_ERRNO|ENOSYS (fake-root)"
    assert_eq "" "$(cat "$a10err")" "statx fast-ENOSYS BPF stderr must be empty (fake-root)"
    assert_eq "STATX_ENOSYS_BPF_OK" \
        "$(run_capture_stderr "$a10err" "$BUILD_DIR/wrap_android_eacces" --deny-statx-enosys \
            "$JANUX_BIN" --no-fake-root "$ROOT" /bin/test_android_sim --statx-enosys-bpf)" \
        "Kernel/parent statx ENOSYS -> zero-trap fast BPF RET_ERRNO|ENOSYS (no-fake-root)"
    assert_eq "" "$(cat "$a10err")" "statx fast-ENOSYS BPF stderr must be empty (no-fake-root)"

    assert_eq "TRAP_UNKNOWN_NR_OK" \
        "$(run_capture_stderr "$a10err" "$BUILD_DIR/wrap_android_eacces" --trap-unknown-nr \
            "$JANUX_BIN" "$ROOT" /bin/test_android_sim --trap-unknown-nr)" \
        "Unexpected parent-trapped syscall still returns ENOSYS with diagnostic stderr"
    assert_eq "janux: blocked by parent seccomp nr=999" "$(cat "$a10err")" \
        "Unexpected parent-trapped syscall stderr diagnostic preserved"

    local lsof_host
    lsof_host="$(find_host_lsof)"
    if [ -n "$lsof_host" ]; then
        local lsof_binds=()
        local lsof_seen=""
        local raw x d
        for raw in $(ldd "$lsof_host" 2>/dev/null | grep -o '/nix/store/[^ )]*' | sort -u) "$lsof_host"; do
            for x in "$raw" "$(readlink -f "$raw")"; do
                case "$x" in
                    /nix/store/*)
                        d="$(echo "$x" | sed 's|^\(/nix/store/[^/]*\).*|\1|')"
                        case " $lsof_seen " in
                            *" $d "*) ;;
                            *)
                                lsof_seen="$lsof_seen $d"
                                mkdir -p "$ROOT$d"
                                lsof_binds+=(-b "$d:$d")
                                ;;
                        esac
                        ;;
                esac
            done
        done
        local lsof_guest="$lsof_host"
        if [ "${lsof_host#/nix/store/}" = "$lsof_host" ]; then
            cp -L "$lsof_host" "$ROOT/usr/bin/lsof"
            lsof_guest="/usr/bin/lsof"
            for raw in $(ldd "$lsof_host" 2>/dev/null | awk '/=> \// {print $3}'); do
                [ -r "$raw" ] && cp -Ln "$raw" "$ROOT/usr/lib/" 2>/dev/null || true
            done
        fi
        assert_eq "PROC_NET_LSOF_OK" \
            "$("$BUILD_DIR/wrap_android_eacces" --deny-proc-net-tcp "$JANUX_BIN" "${lsof_binds[@]}" "$ROOT" /bin/test_android_sim --proc-net-lsof "$lsof_guest")" \
            "real lsof over synthetic /proc/net/tcp under SELinux EACCES (fake-root)"
        assert_eq "PROC_NET_LSOF_OK" \
            "$("$BUILD_DIR/wrap_android_eacces" --deny-proc-net-tcp "$JANUX_BIN" --no-fake-root "${lsof_binds[@]}" "$ROOT" /bin/test_android_sim --proc-net-lsof "$lsof_guest")" \
            "real lsof over synthetic /proc/net/tcp under SELinux EACCES (no-fake-root)"
    else
        printf '[INFO] android: real lsof not found on host; skipping real-lsof subtests\n'
    fi
}

run_vinput_mode() {
    local mode="$1"; shift
    rm -rf "$VINPUT_DIR"
    mkdir -p "$VINPUT_DIR/dev" "$VINPUT_DIR/sys-dev-char"
    ln -s "../../devices/virtual/input/input0/event0" "$VINPUT_DIR/sys-dev-char/13:64"
    "$BUILD_DIR/vinput_mock_srv" "$VINPUT_DIR" &
    VINPUT_SRV_PID=$!
    for _ in $(seq 1 100); do
        [ -f "$VINPUT_DIR/ready" ] && break
        sleep 0.01
    done
    [ -f "$VINPUT_DIR/ready" ] || { echo "FAIL: vinput mock server not ready ($mode)" >&2; exit 1; }
    local vout uout
    vout="$("$JANUX_BIN" "$@" -b "$VINPUT_DIR/dev:/dev/input" -b "$VINPUT_DIR/dev/hidraw0:/dev/hidraw0" -b "$VINPUT_DIR/sys-dev-char:/sys/dev/char" "$ROOT" /bin/vinput_guest_test)"
    uout="$("$BUILD_DIR/uevent_eacces_wrap" "$JANUX_BIN" "$@" -b "$VINPUT_DIR/dev:/dev/input" "$ROOT" /bin/vinput_guest_test --uevent-only)"
    kill "$VINPUT_SRV_PID" 2>/dev/null || true
    wait "$VINPUT_SRV_PID" 2>/dev/null || true
    VINPUT_SRV_PID=""
    assert_eq "VINPUT_ALL_OK" "$vout" "vinput 10-point ($mode)"
    assert_eq "UEVENT_FALLBACK_OK" "$uout" "uevent fallback ($mode)"
}

suite_vinput() {
    [ -n "$GP_PROTO_INC" ] || { echo "ERROR: cannot find jx_vinput_proto.h for vinput tests" >&2; exit 1; }
    build_host vinput_mock_srv "$SCRIPT_DIR/test_vinput/vinput_mock_srv.c" -I"$GP_PROTO_INC"
    build_host uevent_eacces_wrap "$SCRIPT_DIR/test_vinput/uevent_eacces_wrap.c"
    build_guest vinput_guest_test "$SCRIPT_DIR/test_vinput/vinput_guest_test.c" -I"$GP_PROTO_INC"
    cp "$BUILD_DIR/vinput_guest_test" "$ROOT/usr/bin/vinput_guest_test"

    run_vinput_mode "fake-root"
    run_vinput_mode "no-fake-root" --no-fake-root
    assert_eq "UEVENT_DENIED_OK" "$("$BUILD_DIR/uevent_eacces_wrap" "$JANUX_BIN" "$ROOT" /bin/vinput_guest_test --uevent-denied-no-vinput)" "uevent denied without vinput"
    assert_eq "UEVENT_DENIED_OK" "$("$BUILD_DIR/uevent_eacces_wrap" "$JANUX_BIN" -b "$BIND_HOST:/dev/input" "$ROOT" /bin/vinput_guest_test --uevent-denied-no-vinput)" "non-/dev bind without ctl keeps vinput disabled"
}

run_vusb_mode() {
    local mode="$1"; shift
    rm -rf "$VUSB_DIR"
    mkdir -p "$VUSB_DIR/dev" "$VUSB_DIR/sys-dev-usb/1-2" "$VUSB_DIR/sys-usb-devices" "$VUSB_DIR/sys-dev-char"
    ln -s "../../../devices/virtual/usb/1-2" "$VUSB_DIR/sys-usb-devices/1-2"
    ln -s "../../../../bus/usb" "$VUSB_DIR/sys-dev-usb/1-2/subsystem"
    ln -s "../../bus/usb/devices/1-1" "$VUSB_DIR/sys-dev-char/189:0"
    ln -s "../../bus/usb/devices/1-2" "$VUSB_DIR/sys-dev-char/189:1"
    ln -s "../../bus/usb/devices/3-5" "$VUSB_DIR/sys-dev-char/189:260"
    ln -s "../../bus/usb/devices/127-128" "$VUSB_DIR/sys-dev-char/189:16255"
    # Invalid names in virtual bind that MUST NOT match vusb_is_sys_dev_char_entry()
    ln -s "../../bus/usb/devices/bad-leadzero" "$VUSB_DIR/sys-dev-char/189:01"
    ln -s "../../bus/usb/devices/bad-overflow" "$VUSB_DIR/sys-dev-char/189:16256"

    "$BUILD_DIR/t_vusb_srv" --mock-server "$VUSB_DIR" &
    VUSB_SRV_PID=$!
    for _ in $(seq 1 100); do
        [ -f "$VUSB_DIR/ready" ] && break
        sleep 0.01
    done
    [ -f "$VUSB_DIR/ready" ] || { echo "FAIL: vusb mock server not ready ($mode)" >&2; exit 1; }

    local vout uout ulive ufb_rej ufb_noctl
    vout="$("$JANUX_BIN" "$@" \
        -b "$VUSB_DIR/dev:/dev/bus/usb" \
        -b "$VUSB_DIR/sys-dev-usb:/sys/devices/virtual/usb" \
        -b "$VUSB_DIR/sys-usb-devices:/sys/bus/usb/devices" \
        -b "$VUSB_DIR/sys-dev-char:/sys/dev/char" \
        "$ROOT" /bin/t_vusb)"
    uout="$("$BUILD_DIR/uevent_eacces_wrap" "$JANUX_BIN" "$@" -b "$VUSB_DIR/dev:/dev/bus/usb" "$ROOT" /bin/t_vusb --uevent-only)"
    ulive="$("$BUILD_DIR/uevent_eacces_wrap" "$JANUX_BIN" "$@" -b "$VUSB_DIR/dev:/dev/bus/usb" "$ROOT" /bin/t_vusb --uevent-live)"
    : > "$VUSB_DIR/reject_uevent"
    ufb_rej="$("$BUILD_DIR/uevent_eacces_wrap" "$JANUX_BIN" "$@" -b "$VUSB_DIR/dev:/dev/bus/usb" "$ROOT" /bin/t_vusb --uevent-fallback)"
    rm -f "$VUSB_DIR/reject_uevent"
    kill "$VUSB_SRV_PID" 2>/dev/null || true
    wait "$VUSB_SRV_PID" 2>/dev/null || true
    VUSB_SRV_PID=""
    rm -f "$VUSB_DIR/ctl"
    ufb_noctl="$("$BUILD_DIR/uevent_eacces_wrap" "$JANUX_BIN" "$@" -b "$VUSB_DIR/dev:/dev/bus/usb" "$ROOT" /bin/t_vusb --uevent-fallback)"
    assert_eq "VUSB_ALL_OK" "$vout" "vusb full suite ($mode)"
    assert_eq "VUSB_UEVENT_OK" "$uout" "vusb uevent fallback without vinput ($mode)"
    assert_eq "VUSB_UEVENT_LIVE_OK" "$ulive" "vusb live hotplug uevent push ($mode)"
    assert_eq "VUSB_UEVENT_FALLBACK_OK" "$ufb_rej" "vusb uevent idle fallback on server reject ($mode)"
    assert_eq "VUSB_UEVENT_FALLBACK_OK" "$ufb_noctl" "vusb uevent idle fallback when ctl absent ($mode)"
}

suite_vusb() {
    [ -n "$GP_PROTO_INC" ] || { echo "ERROR: cannot find jx_vusb_proto.h for vusb tests" >&2; exit 1; }
    build_host t_vusb_srv "$SCRIPT_DIR/t_vusb.c" -I"$GP_PROTO_INC" -I"$SCRIPT_DIR"
    build_host uevent_eacces_wrap "$SCRIPT_DIR/test_vinput/uevent_eacces_wrap.c"
    build_guest t_vusb "$SCRIPT_DIR/t_vusb.c" -I"$GP_PROTO_INC"
    cp "$BUILD_DIR/t_vusb" "$ROOT/usr/bin/t_vusb"

    run_vusb_mode "fake-root"
    run_vusb_mode "no-fake-root" --no-fake-root

    # Long (>108 byte) host socket directory path exercises O_PATH + /proc/self/fd/<dfd>/ctl
    VUSB_LONG_DIR="$(mktemp -d /tmp/janux-vusb-long.XXXXXX)"
    local deep_dir="$VUSB_LONG_DIR/aaaaaaaaaaaaaaaaaaaaaaaaaaaa/bbbbbbbbbbbbbbbbbbbbbbbbbbbb/cccccccccccccccccccccccccccc/dddddddddddddddddddd"
    mkdir -p "$deep_dir/dev"
    [ "${#deep_dir}" -gt 110 ] || { echo "FAIL: deep_dir too short (${#deep_dir})" >&2; exit 1; }
    "$BUILD_DIR/t_vusb_srv" --mock-server "$deep_dir" &
    VUSB_SRV_PID=$!
    for _ in $(seq 1 100); do
        [ -f "$deep_dir/ready" ] && break
        sleep 0.01
    done
    [ -f "$deep_dir/ready" ] || { echo "FAIL: vusb long-path mock server not ready" >&2; exit 1; }
    local lout
    lout="$("$JANUX_BIN" -b "$deep_dir/dev:/dev/bus/usb" "$ROOT" /bin/t_vusb --long-path)"
    kill "$VUSB_SRV_PID" 2>/dev/null || true
    wait "$VUSB_SRV_PID" 2>/dev/null || true
    VUSB_SRV_PID=""
    assert_eq "VUSB_LONG_OK" "$lout" "vusb >=108B host ctl path fallback"

    # Inertness when /dev/bus/usb is NOT bound or bound without /dev suffix & without <parent>/ctl
    local inert_dir="$VUSB_DIR/plain_usb"
    rm -rf "$VUSB_DIR"
    mkdir -p "$inert_dir/001"
    : > "$inert_dir/001/002"
    assert_eq "VUSB_INERT_NOBIND_OK" \
        "$("$BUILD_DIR/uevent_eacces_wrap" "$JANUX_BIN" "$ROOT" /bin/t_vusb --inert-no-bind)" \
        "vusb inert without /dev/bus/usb bind"
    assert_eq "VUSB_INERT_OK" \
        "$("$BUILD_DIR/uevent_eacces_wrap" "$JANUX_BIN" -b "$inert_dir:/dev/bus/usb" "$ROOT" /bin/t_vusb --inert-no-ctl)" \
        "vusb inert with non-/dev bind lacking ctl"

    # Compile-time JANUX_ENABLE_VUSB=0 gate produces 0 relocs, 0 PT_INTERP, and stays inert
    local novusb_bin="$BUILD_DIR/janux_novusb"
    local src_dir; src_dir="$(dirname "$JANUX_SRC")"
    local arch_flags=()
    if [ "$ARCH" = "aarch64" ] || [ "$ARCH" = "arm64" ]; then
        arch_flags=(-mno-outline-atomics -mbranch-protection=none)
    fi
    if needs_build "$novusb_bin" "$JANUX_SRC" "$src_dir"/include/*.h "$src_dir"/src/*.c; then
        "$CC" "${CFLAGS_COMMON[@]}" -DJANUX_ENABLE_VUSB=0 -fvisibility=hidden -ffreestanding -nostdlib \
            -fno-stack-protector -fno-asynchronous-unwind-tables -fPIE \
            -I"$src_dir/include" "${arch_flags[@]}" \
            -static-pie -Wl,--no-dynamic-linker -o "$novusb_bin" "$JANUX_SRC"
    fi
    if readelf -r "$novusb_bin" | grep -qE 'R_(X86_64|AARCH64)_'; then
        echo "FAIL: relocations in JANUX_ENABLE_VUSB=0 build" >&2; exit 1
    fi
    if readelf -l "$novusb_bin" | grep -q 'INTERP'; then
        echo "FAIL: PT_INTERP in JANUX_ENABLE_VUSB=0 build" >&2; exit 1
    fi
    assert_eq "VUSB_INERT_OK" \
        "$("$BUILD_DIR/uevent_eacces_wrap" "$novusb_bin" -b "$inert_dir:/dev/bus/usb" "$ROOT" /bin/t_vusb --inert-no-ctl)" \
        "JANUX_ENABLE_VUSB=0 build inert"
}

find_host_bwrap() {
    if [ -n "${BWRAP_BIN:-}" ] && [ -x "$BWRAP_BIN" ]; then
        echo "$BWRAP_BIN"; return 0
    fi
    if command -v bwrap >/dev/null 2>&1; then
        command -v bwrap; return 0
    fi
    local cand
    cand="$(ls -d /nix/store/*-bubblewrap-*/bin/bwrap 2>/dev/null | head -n 1 || true)"
    if [ -n "$cand" ] && [ -x "$cand" ]; then
        echo "$cand"; return 0
    fi
    echo ""
}

suite_mount() {
    build_guest test_mount "$SCRIPT_DIR/test_mount.c"
    build_host wrap_android_eacces "$SCRIPT_DIR/wrap_android_eacces.c"
    cp "$BUILD_DIR/test_mount" "$ROOT/usr/bin/test_mount"

    # 1. Pure C unit/API tests (always run, zero external deps)
    assert_eq "MOUNT_UNIT_OK" "$("$JANUX_BIN" "$ROOT" /bin/test_mount)" "dynamic mount unit tests (fake-root)"
    assert_eq "MOUNT_UNIT_OK" "$("$JANUX_BIN" --no-fake-root "$ROOT" /bin/test_mount)" "dynamic mount unit tests (no-fake-root)"

    # 2. Android Zygote/SELinux simulation on unit tests (no host mount/unshare/pivot_root/PR_CAPBSET_DROP)
    touch "$ROOT/tmp/deny_overflow" && chmod 000 "$ROOT/tmp/deny_overflow"
    local uerr="$ROOT/tmp/mount_unit.stderr"
    local uout
    uout="$(run_capture_stderr "$uerr" "$BUILD_DIR/wrap_android_eacces" --android-sandbox "$ROOT/tmp/deny_overflow" \
        "$JANUX_BIN" --no-fake-root "$ROOT" /bin/test_mount)"
    assert_eq "MOUNT_UNIT_OK" "$uout" "dynamic mount unit tests under Android Zygote/SELinux simulation"
    assert_eq "" "$(cat "$uerr")" "Android Zygote simulation unit stderr must be empty"

    # 2b. SIOCGIFINDEX AF_UNIX EACCES -> AF_INET retry fallback + full Android vnetns SELinux unit checks
    assert_eq "SIOCGIFINDEX_RETRY_OK" \
        "$("$BUILD_DIR/wrap_android_eacces" --deny-siocgifindex-highfd \
            "$JANUX_BIN" --no-fake-root "$ROOT" /bin/test_mount --siocgifindex-retry)" \
        "SIOCGIFINDEX AF_UNIX EACCES -> AF_INET retry fallback"
    local verr="$ROOT/tmp/vnetns_android.stderr"
    local vout
    vout="$(run_capture_stderr "$verr" "$BUILD_DIR/wrap_android_eacces" --android-sandbox-vnetns "$ROOT/tmp/deny_overflow" \
        "$JANUX_BIN" --no-fake-root "$ROOT" /bin/test_mount --vnetns-android-unit)"
    assert_eq "VNETNS_ANDROID_UNIT_OK" "$vout" "vnetns unit tests under Android Zygote+SELinux simulation"
    assert_eq "" "$(cat "$verr")" "Android vnetns unit stderr must be empty"

    # 2c. --ro-root + -w <guest_path> write protection (fake-root, non-root --user alice, vinput placeholder, CLI validation, DYN_MOUNT=0)
    local ro_host="$BUILD_DIR/ro_root_binds"
    rm -rf "$ro_host" "$ROOT/home/alice" "$ROOT/work" "$ROOT/ro_nix_bind" "$ROOT/mnt/shared" \
           "$ROOT/tmp/wlink_target" "$ROOT/var/wlink" "$ROOT/var/root_link" \
           "$ROOT/etc/link_to_tmp" "$ROOT/tmp/esc_etc"
    mkdir -p "$ro_host/ssh" "$ro_host/mnt" "$ro_host/work/src" "$ro_host/work/out" "$ro_host/ro_nix" "$ro_host/rt" \
             "$ROOT/var/tmp" "$ROOT/dev/shm" "$ROOT/run/user/0" \
             "$ROOT/home/alice/.ssh" "$ROOT/mnt/shared" "$ROOT/work" "$ROOT/ro_nix_bind" \
             "$ROOT/tmp/wlink_target"
    ln -s /tmp/wlink_target "$ROOT/var/wlink"
    ln -s / "$ROOT/var/root_link"
    ln -s /tmp/via_etc_ok.txt "$ROOT/etc/link_to_tmp"
    ln -s /etc/os-release "$ROOT/tmp/esc_etc"

    local ro_common_args=(
        --ro-root
        -w /tmp -w /var/tmp -w /run/user/0 -w /home/alice -w /mnt -w /work/out -w /var/wlink -w /var/root_link
        -b "$ro_host/rt:/run/user/0"
        -b "$ro_host/ssh:/home/alice/.ssh"
        -b "$ro_host/mnt:/mnt/shared"
        -b "$ro_host/work:/work"
        -b "$ro_host/ro_nix:/ro_nix_bind"
    )
    assert_eq "RO_ROOT_OK" \
        "$("$JANUX_BIN" "${ro_common_args[@]}" "$ROOT" /bin/test_mount --ro-root-check)" \
        "--ro-root write protection (fake-root)"
    assert_eq "ssh-ok" "$(cat "$ro_host/ssh/id_test")" "--ro-root child bind /home/alice/.ssh writes to host bind"
    assert_eq "mnt-ok" "$(cat "$ro_host/mnt/doc.txt")" "--ro-root child bind /mnt/shared writes to host bind"
    assert_eq "sub-ok" "$(cat "$ro_host/work/out/sub_ok.txt")" "--ro-root subpath -w /work/out writes to host bind"
    rm -f "$ro_host/ssh/id_test" "$ro_host/mnt/doc.txt" "$ro_host/work/out/sub_ok.txt"

    assert_eq "RO_ROOT_OK" \
        "$("$JANUX_BIN" --no-fake-root --user alice "${ro_common_args[@]}" "$ROOT" /bin/test_mount --ro-root-check)" \
        "--ro-root write protection (--no-fake-root --user alice)"
    assert_eq "ssh-ok" "$(cat "$ro_host/ssh/id_test")" "--ro-root non-root child bind /home/alice/.ssh"
    assert_eq "sub-ok" "$(cat "$ro_host/work/out/sub_ok.txt")" "--ro-root non-root subpath -w /work/out"

    # --ro-root with live vinput mock server verifies O_RDWR + access(W_OK) on RO /dev/input/event0
    if [ "${JANUX_ENABLE_VINPUT:-1}" != "0" ] && LC_ALL=C grep -aq 'oxvd:' "$JANUX_BIN" && [ -n "$GP_PROTO_INC" ]; then
        build_host vinput_mock_srv "$SCRIPT_DIR/test_vinput/vinput_mock_srv.c" -I"$GP_PROTO_INC"
        rm -rf "$VINPUT_DIR"
        mkdir -p "$VINPUT_DIR/dev" "$VINPUT_DIR/sys-dev-char"
        ln -s "../../devices/virtual/input/input0/event0" "$VINPUT_DIR/sys-dev-char/13:64"
        "$BUILD_DIR/vinput_mock_srv" "$VINPUT_DIR" &
        VINPUT_SRV_PID=$!
        for _ in $(seq 1 100); do
            [ -f "$VINPUT_DIR/ready" ] && break
            sleep 0.01
        done
        [ -f "$VINPUT_DIR/ready" ] || { echo "FAIL: vinput mock server not ready (ro-root)" >&2; exit 1; }
        local rvi_out
        rvi_out="$("$JANUX_BIN" --no-fake-root --user alice "${ro_common_args[@]}" \
            -b "$VINPUT_DIR/dev:/dev/input" -b "$VINPUT_DIR/sys-dev-char:/sys/dev/char" \
            "$ROOT" /bin/test_mount --ro-root-check --with-vinput)"
        kill "$VINPUT_SRV_PID" 2>/dev/null || true
        wait "$VINPUT_SRV_PID" 2>/dev/null || true
        VINPUT_SRV_PID=""
        assert_eq "RO_ROOT_OK" "$rvi_out" "--ro-root + vinput char placeholder O_RDWR"
    fi

    # Invalid -w paths must exit 2
    local bad_w rc
    for bad_w in "/" "///" "" "rel/path" "/tmp/../etc" "/tmp/." "/a/./b"; do
        rc=0
        "$JANUX_BIN" --ro-root -w "$bad_w" "$ROOT" /bin/test_mount >/dev/null 2>&1 || rc=$?
        assert_eq "2" "$rc" "invalid -w '$bad_w' exits 2"
    done
    rc=0
    "$JANUX_BIN" --ro-root -w >/dev/null 2>&1 || rc=$?
    assert_eq "2" "$rc" "missing -w argument exits 2"

    # Compile-time JANUX_ENABLE_DYN_MOUNT=0 rejects --ro-root and -w cleanly with exit 2 (0 relocs, 0 PT_INTERP)
    local nodmnt_bin="$BUILD_DIR/janux_nodmnt"
    local src_dir; src_dir="$(dirname "$JANUX_SRC")"
    local arch_flags=()
    if [ "$ARCH" = "aarch64" ] || [ "$ARCH" = "arm64" ]; then
        arch_flags=(-mno-outline-atomics -mbranch-protection=none)
    fi
    if needs_build "$nodmnt_bin" "$JANUX_SRC" "$src_dir"/include/*.h "$src_dir"/src/*.c; then
        "$CC" "${CFLAGS_COMMON[@]}" -DJANUX_ENABLE_DYN_MOUNT=0 -fvisibility=hidden -ffreestanding -nostdlib \
            -fno-stack-protector -fno-asynchronous-unwind-tables -fPIE \
            -I"$src_dir/include" "${arch_flags[@]}" \
            -static-pie -Wl,--no-dynamic-linker -o "$nodmnt_bin" "$JANUX_SRC"
    fi
    if readelf -r "$nodmnt_bin" | grep -qE 'R_(X86_64|AARCH64)_'; then
        echo "FAIL: relocations in JANUX_ENABLE_DYN_MOUNT=0 build" >&2; exit 1
    fi
    if readelf -l "$nodmnt_bin" | grep -q 'INTERP'; then
        echo "FAIL: PT_INTERP in JANUX_ENABLE_DYN_MOUNT=0 build" >&2; exit 1
    fi
    rc=0
    "$nodmnt_bin" --ro-root "$ROOT" /bin/test_mount >/dev/null 2>&1 || rc=$?
    assert_eq "2" "$rc" "JANUX_ENABLE_DYN_MOUNT=0 rejects --ro-root with exit 2"
    rc=0
    "$nodmnt_bin" -w /tmp "$ROOT" /bin/test_mount >/dev/null 2>&1 || rc=$?
    assert_eq "2" "$rc" "JANUX_ENABLE_DYN_MOUNT=0 rejects -w with exit 2"

    rm -f "$ROOT/var/wlink" "$ROOT/var/root_link" "$ROOT/etc/link_to_tmp" "$ROOT/tmp/esc_etc"

    # 3. Real bubblewrap (bwrap) & buildFHSEnv-fidelity end-to-end tests
    local bwrap_host
    bwrap_host="$(find_host_bwrap)"
    if [ -z "$bwrap_host" ]; then
        printf '[INFO] mount: real bwrap not found on host; skipping real-bwrap subtests\n'
        chmod 700 "$ROOT/tmp/deny_overflow"
        return 0
    fi

    # Prepare buildFHSEnv test fixtures inside $ROOT/nix/store/ro-pkg/etc & $ROOT/etc
    chmod u+w "$ROOT/nix/store/ro-pkg"
    mkdir -p "$ROOT/nix/store/ro-pkg/etc"
    echo "portmapper 100000 portmap sunrpc" > "$ROOT/nix/store/ro-pkg/etc/rpc"
    chmod 0555 "$ROOT/nix/store/ro-pkg/etc" "$ROOT/nix/store/ro-pkg"
    echo "/usr/lib" > "$ROOT/etc/ld.so.conf"

    # Stage bwrap + its shared library closure into $ROOT/nix/store via per-store-path -b binds
    local bwrap_binds=()
    local bwrap_seen=""
    local raw x d
    for raw in $(ldd "$bwrap_host" 2>/dev/null | grep -o '/nix/store/[^ )]*' | sort -u) "$bwrap_host"; do
        for x in "$raw" "$(readlink -f "$raw")"; do
            case "$x" in
                /nix/store/*)
                    d="$(echo "$x" | sed 's|^\(/nix/store/[^/]*\).*|\1|')"
                    case " $bwrap_seen " in
                        *" $d "*) ;;
                        *)
                            bwrap_seen="$bwrap_seen $d"
                            mkdir -p "$ROOT$d"
                            bwrap_binds+=(-b "$d:$d")
                            ;;
                    esac
                    ;;
            esac
        done
    done
    local bwrap_guest="$bwrap_host"
    if [ "${bwrap_host#/nix/store/}" = "$bwrap_host" ]; then
        cp -L "$bwrap_host" "$ROOT/usr/bin/bwrap"
        bwrap_guest="/usr/bin/bwrap"
        for raw in $(ldd "$bwrap_host" 2>/dev/null | awk '/=> \// {print $3}'); do
            [ -r "$raw" ] && cp -Ln "$raw" "$ROOT/usr/lib/" 2>/dev/null || true
        done
    fi

    # Test 3a: Real bwrap basic (--ro-bind, --dev, --proc, --tmpfs, --symlink, --bind) in fake-root, no-fake-root, and --ro-root
    local bw_basic_args=(
        --ro-bind /etc /etc --dev /dev --proc /proc --tmpfs /tmp
        --ro-bind /usr /usr --symlink /usr/bin /bin --symlink /usr/lib /lib --symlink /usr/lib /lib64
        --bind /nix /nix -- /bin/test_mount --bwrap-basic
    )
    assert_eq "BWRAP_BASIC_OK" \
        "$("$JANUX_BIN" "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" "${bw_basic_args[@]}")" \
        "real bwrap basic (fake-root)"
    assert_eq "BWRAP_BASIC_OK" \
        "$("$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" "${bw_basic_args[@]}")" \
        "real bwrap basic (no-fake-root)"
    assert_eq "BWRAP_BASIC_OK" \
        "$("$JANUX_BIN" --no-fake-root --user alice --ro-root -w /tmp -w /home/alice "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" "${bw_basic_args[@]}")" \
        "real bwrap nested inside --ro-root"

    # Test 3b: Real nixpkgs buildFHSEnv-equivalent invocation (tmpfs inside /nix/store/ro-pkg/etc + symlink + file ro-bind + remount-ro)
    assert_eq "BWRAP_FHS_OK" \
        "$("$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
            --dev-bind /dev /dev --proc /proc --bind /nix /nix --tmpfs /tmp \
            --tmpfs /nix/store/ro-pkg/etc \
            --tmpfs /etc \
            --symlink /etc/ld.so.conf /nix/store/ro-pkg/etc/ld.so.conf \
            --symlink /etc/ld.so.cache /nix/store/ro-pkg/etc/ld.so.cache \
            --ro-bind /etc/os-release /etc/os-release \
            --ro-bind /etc/ld.so.conf /etc/ld.so.conf \
            --ro-bind /nix/store/ro-pkg/etc/rpc /nix/store/ro-pkg/etc/rpc \
            --remount-ro /nix/store/ro-pkg/etc \
            --ro-bind /usr /usr --symlink /usr/bin /bin --symlink /usr/lib /lib --symlink /usr/lib /lib64 \
            --die-with-parent -- /bin/test_mount --bwrap-fhs)" \
        "real bwrap buildFHSEnv-fidelity"

    # Test 3c: Nested bwrap inside bwrap
    assert_eq "BWRAP_BASIC_OK" \
        "$("$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
            --ro-bind /etc /etc --dev /dev --proc /proc --tmpfs /tmp \
            --ro-bind /usr /usr --symlink /usr/bin /bin --symlink /usr/lib /lib --symlink /usr/lib /lib64 \
            --bind /nix /nix -- "$bwrap_guest" "${bw_basic_args[@]}")" \
        "real nested bwrap inside bwrap"

    # Test 3d: Real bwrap --unshare-pid (+ --unshare-user --unshare-uts --hostname --unshare-ipc --unshare-cgroup --die-with-parent)
    assert_eq "BWRAP_BASIC_OK" \
        "$("$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
            --unshare-pid --unshare-user --unshare-uts --hostname jx-box --unshare-ipc --unshare-cgroup --die-with-parent \
            "${bw_basic_args[@]}")" \
        "real bwrap --unshare-pid + all virtual namespaces"

    # Test 3e: Real bwrap under simulated Android Zygote seccomp + SELinux (overflow{u,g}id EACCES + trapped mount/unshare/pivot_root/mount_setattr/PR_CAPBSET_DROP)
    local aerr="$ROOT/tmp/bwrap_android.stderr"
    local aout
    aout="$(run_capture_stderr "$aerr" "$BUILD_DIR/wrap_android_eacces" --android-sandbox "$ROOT/tmp/deny_overflow" \
        "$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
        --unshare-pid --unshare-user --unshare-uts --hostname android-box --unshare-ipc --unshare-cgroup --die-with-parent \
        "${bw_basic_args[@]}")"
    assert_eq "BWRAP_BASIC_OK" "$aout" "real bwrap under Android Zygote/SELinux simulation"
    assert_eq "" "$(cat "$aerr")" "Android Zygote bwrap stderr must be empty"

    # Test 3f: Real bwrap --unshare-net and --unshare-all (fake-root & no-fake-root)
    assert_eq "BWRAP_BASIC_OK" \
        "$("$JANUX_BIN" "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
            --unshare-net "${bw_basic_args[@]}")" \
        "real bwrap --unshare-net (fake-root)"
    assert_eq "BWRAP_BASIC_OK" \
        "$("$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
            --unshare-net "${bw_basic_args[@]}")" \
        "real bwrap --unshare-net (no-fake-root)"
    assert_eq "BWRAP_BASIC_OK" \
        "$("$JANUX_BIN" "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
            --unshare-all "${bw_basic_args[@]}")" \
        "real bwrap --unshare-all (fake-root)"
    assert_eq "BWRAP_BASIC_OK" \
        "$("$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
            --unshare-all "${bw_basic_args[@]}")" \
        "real bwrap --unshare-all (no-fake-root)"

    # Test 3f1: Real bwrap --unshare-all --seccomp <fd> (glycin-style seccomp BPF filter fd)
    "$JANUX_BIN" "$ROOT" /bin/test_mount --emit-seccomp /tmp/glycin.bpf
    local bw_sc_args=(
        --unshare-all --seccomp 3
        --ro-bind /etc /etc --dev /dev --proc /proc --tmpfs /tmp
        --ro-bind /usr /usr --symlink /usr/bin /bin --symlink /usr/lib /lib --symlink /usr/lib /lib64
        --bind /nix /nix -- /bin/test_mount --bwrap-seccomp
    )
    assert_eq "BWRAP_SECCOMP_OK" \
        "$("$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
            "${bw_sc_args[@]}" 3<"$ROOT/tmp/glycin.bpf")" \
        "real bwrap --unshare-all --seccomp <fd> (glycin-style)"

    # Test 3f1b: Real bwrap --unshare-all (and --seccomp <fd>) under full Android Zygote + SELinux vnetns simulation
    # (trapped mount/unshare/pivot_root/PR_CAPBSET_DROP + EACCES on SIOCGIFINDEX/bind(nl)/sendto(nl))
    local vaerr="$ROOT/tmp/bwrap_android_vnetns.stderr"
    local vaout
    vaout="$(run_capture_stderr "$vaerr" "$BUILD_DIR/wrap_android_eacces" --android-sandbox-vnetns "$ROOT/tmp/deny_overflow" \
        "$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
        --unshare-all --die-with-parent "${bw_basic_args[@]}")"
    assert_eq "BWRAP_BASIC_OK" "$vaout" "real bwrap --unshare-all under Android Zygote+SELinux vnetns simulation"
    assert_eq "" "$(cat "$vaerr")" "Android Zygote+SELinux bwrap --unshare-all stderr must be empty"
    vaout="$(run_capture_stderr "$vaerr" "$BUILD_DIR/wrap_android_eacces" --android-sandbox-vnetns "$ROOT/tmp/deny_overflow" \
        "$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
        "${bw_sc_args[@]}" 3<"$ROOT/tmp/glycin.bpf")"
    assert_eq "BWRAP_SECCOMP_OK" "$vaout" "real bwrap --unshare-all --seccomp under Android Zygote+SELinux vnetns simulation"
    assert_eq "" "$(cat "$vaerr")" "Android Zygote+SELinux bwrap --unshare-all --seccomp stderr must be empty"

    # Test 3f1c: if_nametoindex("lo") / if_nameindex() / getifaddrs() inside real bwrap --unshare-all
    local bw_net_prefix=(
        --unshare-all --ro-bind /etc /etc --dev /dev --proc /proc --tmpfs /tmp
        --ro-bind /usr /usr --symlink /usr/bin /bin --symlink /usr/lib /lib --symlink /usr/lib /lib64
        --bind /nix /nix --
    )
    assert_eq "BWRAP_VNETNS_NET_OK" \
        "$("$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
            "${bw_net_prefix[@]}" /bin/test_mount --bwrap-vnetns-net)" \
        "if_nametoindex/if_nameindex/getifaddrs inside real bwrap --unshare-all"
    assert_eq "BWRAP_VNETNS_NET_OK" \
        "$("$BUILD_DIR/wrap_android_eacces" --deny-netlink-getlink32 \
            "$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
            "${bw_net_prefix[@]}" /bin/test_mount --bwrap-vnetns-net)" \
        "if_nametoindex/if_nameindex/getifaddrs inside real bwrap --unshare-all under SELinux RTM_GETLINK denial"
    vaout="$(run_capture_stderr "$vaerr" "$BUILD_DIR/wrap_android_eacces" --android-sandbox-vnetns "$ROOT/tmp/deny_overflow" \
        "$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
        "${bw_net_prefix[@]}" /bin/test_mount --bwrap-vnetns-net-android)"
    assert_eq "BWRAP_VNETNS_NET_ANDROID_OK" "$vaout" \
        "if_nametoindex/if_nameindex inside real bwrap --unshare-all under Android Zygote+SELinux vnetns simulation"
    assert_eq "" "$(cat "$vaerr")" "Android Zygote+SELinux bwrap --unshare-all net stderr must be empty"

    # Test 3f2: Real bwrap symlink jail escape attempts inside --tmpfs /etc
    assert_eq "BWRAP_JAIL_OK" \
        "$("$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
            --tmpfs /etc --tmpfs /tmp --dev /dev --proc /proc \
            --ro-bind /usr /usr --symlink /usr/bin /bin --symlink /usr/lib /lib --symlink /usr/lib /lib64 \
            --bind /nix /nix -- /bin/test_mount --bwrap-jail)" \
        "real bwrap symlink jail escape attempts"

    # Test 3g: vinput /dev/input + selective /sys/dev/char preserved across bwrap --dev-bind /dev /dev --ro-bind /sys /sys
    if [ "${JANUX_ENABLE_VINPUT:-1}" != "0" ] && LC_ALL=C grep -aq 'oxvd:' "$JANUX_BIN"; then
        rm -rf "$VINPUT_DIR"
        mkdir -p "$VINPUT_DIR/dev" "$VINPUT_DIR/sys-dev-char"
        touch "$VINPUT_DIR/dev/event0" "$VINPUT_DIR/ctl"
        ln -s "../../devices/virtual/input/input0/event0" "$VINPUT_DIR/sys-dev-char/13:64"
        assert_eq "VINPUT_DYN_OK" \
            "$("$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" \
                -b "$VINPUT_DIR/dev:/dev/input" -b "$VINPUT_DIR/sys-dev-char:/sys/dev/char" \
                "$ROOT" "$bwrap_guest" \
                --dev-bind /dev /dev --ro-bind /sys /sys --proc /proc --tmpfs /tmp \
                --ro-bind /usr /usr --symlink /usr/bin /bin --symlink /usr/lib /lib --symlink /usr/lib /lib64 \
                --bind /nix /nix -- /bin/test_mount --vinput-dyn)" \
            "vinput preserved across bwrap --dev-bind /dev /dev --ro-bind /sys /sys"
    fi

    # Test 3h: Real bwrap OverlayFS (--tmp-overlay, --overlay, --ro-overlay, + Android vnetns simulation)
    if ! "$bwrap_host" --help 2>&1 | grep -q -- '--tmp-overlay'; then
        printf '[INFO] mount: host bwrap lacks --tmp-overlay; skipping bwrap overlay subtests\n'
        chmod 700 "$ROOT/tmp/deny_overflow"
        return 0
    fi
    rm -rf "$ROOT/tmp/ovl_bw"
    mkdir -p "$ROOT/tmp/ovl_bw/lo1/sub" "$ROOT/tmp/ovl_bw/lo1/lodir" "$ROOT/tmp/ovl_bw/lo2/sub" \
             "$ROOT/tmp/ovl_bw/rw_up" "$ROOT/tmp/ovl_bw/rw_wk"
    printf 'lo1-wins' > "$ROOT/tmp/ovl_bw/lo1/shared.txt"
    printf 'from-lo1' > "$ROOT/tmp/ovl_bw/lo1/only1.txt"
    printf 'old-lo1'  > "$ROOT/tmp/ovl_bw/lo1/sub/old.txt"
    printf 'lodir-f'  > "$ROOT/tmp/ovl_bw/lo1/lodir/x.txt"
    printf 'lo2-lose' > "$ROOT/tmp/ovl_bw/lo2/shared.txt"
    printf 'from-lo2' > "$ROOT/tmp/ovl_bw/lo2/only2.txt"
    printf 'old-lo2'  > "$ROOT/tmp/ovl_bw/lo2/sub/old.txt"

    local bw_ovl_base=(
        --ro-bind /etc /etc --dev /dev --proc /proc --tmpfs /tmp
        --ro-bind /usr /usr --symlink /usr/bin /bin --symlink /usr/lib /lib --symlink /usr/lib /lib64
        --bind /nix /nix
    )
    assert_eq "BWRAP_TMP_OVERLAY_OK" \
        "$("$JANUX_BIN" "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" "${bw_ovl_base[@]}" \
            --overlay-src /tmp/ovl_bw/lo2 --overlay-src /tmp/ovl_bw/lo1 --tmp-overlay /mnt \
            -- /bin/test_mount --bwrap-tmp-overlay)" \
        "real bwrap --tmp-overlay (fake-root)"
    assert_eq "BWRAP_TMP_OVERLAY_OK" \
        "$("$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" "${bw_ovl_base[@]}" \
            --overlay-src /tmp/ovl_bw/lo2 --overlay-src /tmp/ovl_bw/lo1 --tmp-overlay /mnt \
            -- /bin/test_mount --bwrap-tmp-overlay)" \
        "real bwrap --tmp-overlay (no-fake-root)"

    assert_eq "BWRAP_RW_OVERLAY_OK" \
        "$("$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" "${bw_ovl_base[@]}" \
            --overlay-src /tmp/ovl_bw/lo2 --overlay-src /tmp/ovl_bw/lo1 \
            --overlay /tmp/ovl_bw/rw_up /tmp/ovl_bw/rw_wk /mnt \
            -- /bin/test_mount --bwrap-rw-overlay)" \
        "real bwrap --overlay (persistent rw upperdir)"
    # Verify host upperdir persistence, untouched lowers, and zero .wh/.jx pollution in rw_up
    assert_eq "persisted-in-upper" "$(cat "$ROOT/tmp/ovl_bw/rw_up/from_bwrap.txt")" "rw overlay persists new file in host upperdir"
    assert_eq "edited-shared" "$(cat "$ROOT/tmp/ovl_bw/rw_up/shared.txt")" "rw overlay copies-up edited file into host upperdir"
    assert_eq "after-opq" "$(cat "$ROOT/tmp/ovl_bw/rw_up/sub/after.txt")" "rw overlay persists file in recreated opaque dir"
    assert_eq "lo1-wins" "$(cat "$ROOT/tmp/ovl_bw/lo1/shared.txt")" "rw overlay leaves lo1/shared.txt untouched"
    assert_eq "from-lo1" "$(cat "$ROOT/tmp/ovl_bw/lo1/only1.txt")" "rw overlay leaves unlinked lo1/only1.txt untouched"
    assert_eq "from-lo2" "$(cat "$ROOT/tmp/ovl_bw/lo2/only2.txt")" "rw overlay leaves lo2/only2.txt untouched"
    assert_eq "" "$(find "$ROOT/tmp/ovl_bw/rw_up" \( -name '.wh*' -o -name '.jx_*' \))" "rw overlay upperdir has zero .wh/.jx pollution"

    assert_eq "BWRAP_RO_OVERLAY_OK" \
        "$("$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" "${bw_ovl_base[@]}" \
            --overlay-src /tmp/ovl_bw/lo2 --overlay-src /tmp/ovl_bw/lo1 --ro-overlay /mnt \
            -- /bin/test_mount --bwrap-ro-overlay)" \
        "real bwrap --ro-overlay"

    local ovl_aerr="$ROOT/tmp/bwrap_ovl_android.stderr"
    local ovl_aout
    ovl_aout="$(run_capture_stderr "$ovl_aerr" "$BUILD_DIR/wrap_android_eacces" --android-sandbox-vnetns "$ROOT/tmp/deny_overflow" \
        "$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
        --unshare-all "${bw_ovl_base[@]}" \
        --overlay-src /tmp/ovl_bw/lo2 --overlay-src /tmp/ovl_bw/lo1 --tmp-overlay /mnt \
        -- /bin/test_mount --bwrap-tmp-overlay)"
    assert_eq "BWRAP_TMP_OVERLAY_OK" "$ovl_aout" "real bwrap --unshare-all --tmp-overlay under Android Zygote+SELinux vnetns simulation"
    assert_eq "" "$(cat "$ovl_aerr")" "Android Zygote+SELinux bwrap --tmp-overlay stderr must be empty"

    # Test 3i: Combined scenario: real bwrap --unshare-all --tmp-overlay + synthetic /proc/net/tcp + Breakpad ptrace guard
    assert_eq "BWRAP_OVERLAY_STEAM_COMBO_OK" \
        "$("$BUILD_DIR/wrap_android_eacces" --deny-proc-net-tcp \
            "$JANUX_BIN" --no-fake-root "${bwrap_binds[@]}" "$ROOT" "$bwrap_guest" \
            --unshare-all "${bw_ovl_base[@]}" \
            --overlay-src /tmp/ovl_bw/lo2 --overlay-src /tmp/ovl_bw/lo1 --tmp-overlay /mnt \
            -- /bin/test_mount --bwrap-overlay-steam-combo)" \
        "combined bwrap --unshare-all --tmp-overlay + /proc/net/tcp EACCES + ptrace guard"

    chmod 700 "$ROOT/tmp/deny_overflow"
}

suite_robind() {
    build_guest t_ro_bind "$SCRIPT_DIR/t_ro_bind.c"
    cp "$BUILD_DIR/t_ro_bind" "$ROOT/usr/bin/t_ro_bind"

    # Prepare host RO fixture and nested RW directory
    rm -rf "$RO_BIND_HOST" "$RO_BIND_RW_SUB"
    mkdir -p "$RO_BIND_HOST/subdir" "$RO_BIND_HOST/a/b/c/d" "$RO_BIND_HOST/rw" "$RO_BIND_RW_SUB"
    printf 'ro-payload-12345\n' > "$RO_BIND_HOST/hello.txt"
    printf 'nested-ro\n' > "$RO_BIND_HOST/subdir/nested.txt"
    printf 'deep-ro\n' > "$RO_BIND_HOST/a/b/c/d/deep.txt"
    printf 'EXEC' > "$RO_BIND_HOST/exec.bin"
    truncate -s 4096 "$RO_BIND_HOST/exec.bin"
    chmod 0755 "$RO_BIND_HOST/exec.bin"
    ln -s "hello.txt" "$RO_BIND_HOST/link_to_hello"
    ln -s "/tmp/ro_sym_target.txt" "$RO_BIND_HOST/link_to_rw"
    ln -s "/tmp/ro_sym_created.txt" "$RO_BIND_HOST/link_to_rw_new"
    ln -s "/run/test-ro/does_not_exist" "$RO_BIND_HOST/dangle_ro"
    printf 'rw-initial\n' > "$RO_BIND_RW_SUB/rw_init.txt"
    mkdir -p "$ROOT/run/test-ro/rw" "$ROOT/run/test-rw" "$ROOT/ro1"

    local snap_before
    snap_before="$(cd "$RO_BIND_HOST" && find . -mindepth 1 | sort)"
    local mtime_before mode_before
    mtime_before="$(stat -c '%Y' "$RO_BIND_HOST/hello.txt")"
    mode_before="$(stat -c '%a' "$RO_BIND_HOST/hello.txt")"

    # 1. Invalid trailing options after second colon MUST fail cleanly
    local badopt rc
    for badopt in \
        "$RO_BIND_HOST:/run/test-ro:badopt" \
        "$RO_BIND_HOST:/run/test-ro:" \
        "$RO_BIND_HOST:/run/test-ro:RO" \
        "$RO_BIND_HOST:/run/test-ro:ro:extra" \
        "$RO_BIND_HOST:/:ro" \
        "$RO_BIND_HOST::ro"; do
        rc=0
        "$JANUX_BIN" -b "$badopt" "$ROOT" /bin/t_ro_bind >/dev/null 2>&1 || rc=$?
        [ "$rc" -ne 0 ] || { echo "FAIL: expected non-zero exit for -b '$badopt'" >&2; exit 1; }
    done

    # 2. Explicit :rw option works and is writable
    assert_eq "EXPLICIT_RW_OK" \
        "$("$JANUX_BIN" -b "$RO_BIND_RW_SUB:/run/test-rw:rw" "$ROOT" /bin/t_ro_bind --explicit-rw)" \
        "explicit -b host:guest:rw"
    assert_eq "rw-ok" "$(cat "$RO_BIND_RW_SUB/explicit_rw.txt")" "explicit :rw write visible on host"

    # 3. Static mode (fake-root & no-fake-root) + nested writable bind + depth-1 RO bind (+ trailing slash)
    assert_eq "RO_BIND_STATIC_OK" \
        "$(TEST_RO_HOST_PATH="$RO_BIND_HOST" "$JANUX_BIN" \
            -b "$RO_BIND_HOST:/run/test-ro/:ro" \
            -b "$RO_BIND_RW_SUB:/run/test-ro/rw" \
            -b "$RO_BIND_HOST:/ro1:ro" \
            "$ROOT" /bin/t_ro_bind)" \
        "static :ro bind + nested rw (fake-root)"
    assert_eq "nested-rw-static" "$(cat "$RO_BIND_RW_SUB/from_nested_rw.txt")" "nested rw write visible on host (static)"

    assert_eq "RO_BIND_STATIC_OK" \
        "$(TEST_RO_HOST_PATH="$RO_BIND_HOST" "$JANUX_BIN" --no-fake-root \
            -b "$RO_BIND_RW_SUB:/run/test-ro/rw:rw" \
            -b "$RO_BIND_HOST:/run/test-ro:ro" \
            -b "$RO_BIND_HOST:/ro1:ro" \
            "$ROOT" /bin/t_ro_bind)" \
        "static :ro bind + nested rw reversed arg order (no-fake-root)"

    # 4. Dynamic mount namespace transition (unshare(CLONE_NEWNS)) preserves :ro and nested :rw
    if [ "${JANUX_ENABLE_DYN_MOUNT:-1}" != "0" ] && LC_ALL=C grep -aq 'jx-idmap' "$JANUX_BIN"; then
        assert_eq "RO_BIND_DYN_OK" \
            "$(TEST_RO_HOST_PATH="$RO_BIND_HOST" "$JANUX_BIN" \
                -b "$RO_BIND_HOST:/run/test-ro:ro" \
                -b "$RO_BIND_RW_SUB:/run/test-ro/rw" \
                -b "$RO_BIND_HOST:/ro1:ro" \
                "$ROOT" /bin/t_ro_bind --dyn-ns)" \
            "dynamic CLONE_NEWNS preserves CLI :ro bind (fake-root)"
        assert_eq "nested-rw-dyn" "$(cat "$RO_BIND_RW_SUB/from_nested_rw.txt")" "nested rw write visible on host (dyn)"

        assert_eq "RO_BIND_DYN_OK" \
            "$(TEST_RO_HOST_PATH="$RO_BIND_HOST" "$JANUX_BIN" --no-fake-root \
                -b "$RO_BIND_HOST:/run/test-ro:ro" \
                -b "$RO_BIND_RW_SUB:/run/test-ro/rw:rw" \
                -b "$RO_BIND_HOST:/ro1:ro" \
                "$ROOT" /bin/t_ro_bind --dyn-ns)" \
            "dynamic CLONE_NEWNS preserves CLI :ro bind (no-fake-root)"

        # 4b. Combined --ro-root + -w + -b host:guest:ro (including conflicting -w /run, -w /run/test-ro, -w /run/test-ro/subdir)
        mkdir -p "$ROOT/home/alice"
        assert_eq "RO_ROOT_COMBO_OK" \
            "$(TEST_RO_HOST_PATH="$RO_BIND_HOST" "$JANUX_BIN" \
                --ro-root -w /tmp -w /run -w /run/test-ro -w /run/test-ro/subdir -w /run/test-ro/rw \
                -b "$RO_BIND_HOST:/run/test-ro:ro" \
                -b "$RO_BIND_RW_SUB:/run/test-ro/rw:rw" \
                -b "$RO_BIND_HOST:/ro1:ro" \
                "$ROOT" /bin/t_ro_bind --ro-root-combo)" \
            "combined --ro-root + -w + :ro bind (fake-root)"
        assert_eq "RO_ROOT_COMBO_OK" \
            "$(TEST_RO_HOST_PATH="$RO_BIND_HOST" "$JANUX_BIN" --no-fake-root --user alice \
                --ro-root -w /tmp -w /home/alice -w /run -w /run/test-ro -w /run/test-ro/subdir -w /run/test-ro/rw \
                -b "$RO_BIND_HOST:/run/test-ro:ro" \
                -b "$RO_BIND_RW_SUB:/run/test-ro/rw:rw" \
                -b "$RO_BIND_HOST:/ro1:ro" \
                "$ROOT" /bin/t_ro_bind --ro-root-combo)" \
            "combined --ro-root + -w + :ro bind (no-fake-root --user alice)"
    fi

    # 5. Compile-time JANUX_ENABLE_DYN_MOUNT=0 build still enforces static :ro binds cleanly
    local nodynmnt_bin="$BUILD_DIR/janux_nodynmnt"
    local src_dir; src_dir="$(dirname "$JANUX_SRC")"
    local arch_flags=()
    if [ "$ARCH" = "aarch64" ] || [ "$ARCH" = "arm64" ]; then
        arch_flags=(-mno-outline-atomics -mbranch-protection=none)
    fi
    if needs_build "$nodynmnt_bin" "$JANUX_SRC" "$src_dir"/include/*.h "$src_dir"/src/*.c; then
        "$CC" "${CFLAGS_COMMON[@]}" -DJANUX_ENABLE_DYN_MOUNT=0 -fvisibility=hidden -ffreestanding -nostdlib \
            -fno-stack-protector -fno-asynchronous-unwind-tables -fPIE \
            -I"$src_dir/include" "${arch_flags[@]}" \
            -static-pie -Wl,--no-dynamic-linker -o "$nodynmnt_bin" "$JANUX_SRC"
    fi
    if readelf -r "$nodynmnt_bin" | grep -qE 'R_(X86_64|AARCH64)_'; then
        echo "FAIL: relocations in JANUX_ENABLE_DYN_MOUNT=0 build" >&2; exit 1
    fi
    if readelf -l "$nodynmnt_bin" | grep -q 'INTERP'; then
        echo "FAIL: PT_INTERP in JANUX_ENABLE_DYN_MOUNT=0 build" >&2; exit 1
    fi
    assert_eq "RO_BIND_STATIC_OK" \
        "$(TEST_RO_HOST_PATH="$RO_BIND_HOST" "$nodynmnt_bin" \
            -b "$RO_BIND_HOST:/run/test-ro:ro" \
            -b "$RO_BIND_RW_SUB:/run/test-ro/rw" \
            -b "$RO_BIND_HOST:/ro1:ro" \
            "$ROOT" /bin/t_ro_bind)" \
        "JANUX_ENABLE_DYN_MOUNT=0 static :ro bind enforcement"

    # 6. Verify host RO directory and files are completely untouched (contents, tree, mtime, mode)
    assert_eq "ro-payload-12345" "$(cat "$RO_BIND_HOST/hello.txt")" "host hello.txt untouched"
    assert_eq "nested-ro" "$(cat "$RO_BIND_HOST/subdir/nested.txt")" "host subdir/nested.txt untouched"
    assert_eq "deep-ro" "$(cat "$RO_BIND_HOST/a/b/c/d/deep.txt")" "host deep.txt untouched"
    assert_eq "$mtime_before" "$(stat -c '%Y' "$RO_BIND_HOST/hello.txt")" "host hello.txt mtime untouched"
    assert_eq "$mode_before" "$(stat -c '%a' "$RO_BIND_HOST/hello.txt")" "host hello.txt mode untouched"
    assert_eq "$snap_before" "$(cd "$RO_BIND_HOST" && find . -mindepth 1 | sort)" "host RO tree untouched"
}

run_suite() {
    local name="$1" t0 t1 dt
    if [ "$name" = "vinput" ] && { [ "${JANUX_ENABLE_VINPUT:-1}" = "0" ] || ! LC_ALL=C grep -aq 'oxvd:' "$JANUX_BIN"; }; then
        printf '[SKIP] %-8s (JANUX_ENABLE_VINPUT=0)\n' "$name"
        SKIPPED+=("$name")
        return 0
    fi
    if [ "$name" = "vusb" ] && { [ "${JANUX_ENABLE_VUSB:-1}" = "0" ] || ! LC_ALL=C grep -aq '/dev/bus/usb' "$JANUX_BIN"; }; then
        printf '[SKIP] %-8s (JANUX_ENABLE_VUSB=0)\n' "$name"
        SKIPPED+=("$name")
        return 0
    fi
    if [ "$name" = "mount" ] && { [ "${JANUX_ENABLE_DYN_MOUNT:-1}" = "0" ] || ! LC_ALL=C grep -aq 'jx-idmap' "$JANUX_BIN"; }; then
        printf '[SKIP] %-8s (JANUX_ENABLE_DYN_MOUNT=0)\n' "$name"
        SKIPPED+=("$name")
        return 0
    fi
    t0="$(date +%s%3N 2>/dev/null || echo 0)"
    "suite_${name}"
    t1="$(date +%s%3N 2>/dev/null || echo 0)"
    dt="$((t1 - t0))"
    printf '[PASS] %-8s (%dms)\n' "$name" "$dt"
    PASSED+=("$name")
}

ALL_SUITES=(fs proc sig sysv execmod android vinput vusb mount robind)
PASSED=()
SKIPPED=()

echo "=== janux test suite (arch=$ARCH, cc=$CC, bin=$JANUX_BIN) ==="
if [ "$SUITE" = "all" ]; then
    for s in "${ALL_SUITES[@]}"; do
        run_suite "$s"
    done
else
    case "$SUITE" in
        fs|proc|sig|sysv|execmod|android|vinput|vusb|mount|robind) run_suite "$SUITE" ;;
        *) echo "ERROR: unknown SUITE='$SUITE' (valid: all, ${ALL_SUITES[*]})" >&2; exit 2 ;;
    esac
fi

echo "=== SUMMARY: passed=${#PASSED[@]} (${PASSED[*]:-none}), skipped=${#SKIPPED[@]} (${SKIPPED[*]:-none}) ==="
