#!/usr/bin/env bash
#
# Reproducible host-driven ADB benchmark harness for Oronix (janux) vs
# native chroot, tawcroot (linkstore), and Termux proot (--link2symlink)
# across git, npm, pnpm, bun, pip, and uv on rooted Android (arm64-v8a).
#
# Usage:
#   ./tools/bench-pkg-managers/run-android-bench.sh [options]
#
# Options:
#   --bin-dir DIR         Directory containing prebuilt arm64 binaries:
#                         libjanux-base.so, libjanux-cfr.so, libtawcroot.so,
#                         linkat_eacces_wrap, proot-termux/
#                         (default: /tmp/oronix-pkgbench/bin)
#   --out-dir DIR         Host output directory for raw NDJSON & metadata
#                         (default: /tmp/oronix-pkgbench/out)
#   --policy POLICY       cpufreq policy to lock (default: policy6)
#   --freq-khz KHZ        Target locked frequency in kHz (default: 3072000)
#   --taskset-mask HEX    CPU affinity hex mask (default: c0 for CPU 6+7)
#   --npm-registry URL    npm registry for fixture warm-up
#                         (default: https://registry.npmmirror.com)
#   --pypi-index URL      PyPI simple index for wheel download
#                         (default: https://pypi.tuna.tsinghua.edu.cn/simple)
#   --keep-remote         Keep /data/local/tmp/oronix-pkgbench on device
#
# Safety guarantees:
#   - Never modifies /data/data/today.honkai.oronix/files/instances/nix.
#   - Only fetches standard Nix store paths with `--max-jobs 0 --no-link` and
#     restores u0_a409 ownership + SELinux context on new store entries & DB.
#   - Restores cpufreq governor/min/max + msm_performance and unmounts all
#     chroot bind mounts via EXIT/INT/TERM traps.
#   - Uses 64-bit awk arithmetic for nanosecond deltas (Android mksh $((...))
#     is 32-bit signed and overflows above 2.147 seconds).

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BIN_DIR="/tmp/oronix-pkgbench/bin"
OUT_DIR="/tmp/oronix-pkgbench/out"
POLICY="policy6"
FREQ_KHZ="3072000"
TASKSET_MASK="c0"
NPM_REGISTRY="https://registry.npmmirror.com"
PYPI_INDEX="https://pypi.tuna.tsinghua.edu.cn/simple"
KEEP_REMOTE=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --bin-dir) BIN_DIR="$2"; shift 2 ;;
    --out-dir) OUT_DIR="$2"; shift 2 ;;
    --policy) POLICY="$2"; shift 2 ;;
    --freq-khz) FREQ_KHZ="$2"; shift 2 ;;
    --taskset-mask) TASKSET_MASK="$2"; shift 2 ;;
    --npm-registry) NPM_REGISTRY="$2"; shift 2 ;;
    --pypi-index) PYPI_INDEX="$2"; shift 2 ;;
    --keep-remote) KEEP_REMOTE=1; shift ;;
    -h|--help) sed -n '2,33p' "$0"; exit 0 ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
done

for req in libjanux-base.so libjanux-cfr.so libtawcroot.so linkat_eacces_wrap proot-termux/bin/proot; do
  if [[ ! -e "$BIN_DIR/$req" ]]; then
    echo "Missing required binary: $BIN_DIR/$req" >&2
    exit 1
  fi
done

mkdir -p "$OUT_DIR"
adb get-state >/dev/null

echo "=== [1/6] Pushing verified arm64 binaries to device ==="
tar -C "$BIN_DIR" -cf - \
  libjanux-base.so libjanux-cfr.so libtawcroot.so linkat_eacces_wrap proot-termux \
  | adb shell "su -c '
    set -eu
    mkdir -p /data/local/tmp/oronix-pkgbench/bin /data/local/tmp/oronix-pkgbench/tmp /data/local/tmp/oronix-pkgbench/results
    tar -C /data/local/tmp/oronix-pkgbench/bin -xf -
    chmod 755 /data/local/tmp/oronix-pkgbench/bin/libjanux-base.so \
              /data/local/tmp/oronix-pkgbench/bin/libjanux-cfr.so \
              /data/local/tmp/oronix-pkgbench/bin/libtawcroot.so \
              /data/local/tmp/oronix-pkgbench/bin/linkat_eacces_wrap \
              /data/local/tmp/oronix-pkgbench/bin/proot-termux/bin/proot \
              /data/local/tmp/oronix-pkgbench/bin/proot-termux/libexec/proot/loader \
              /data/local/tmp/oronix-pkgbench/bin/proot-termux/libexec/proot/loader32
  '"

echo "=== [2/6] Cloning isolated Stage-0 rootfs skeleton & provisioning Nix tools ==="
adb shell "su -c 'sh -s'" <<'SHEOF'
set -eu
SRC=/data/data/today.honkai.oronix/files/instances/nix
NIX_DIR=/data/data/today.honkai.oronix/files/nix
BASE=/data/local/tmp/oronix-pkgbench
DST=$BASE/rootfs
NP=/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source

rm -rf "$DST"
mkdir -p "$DST"
for d in bin sbin lib usr etc var; do
  cp -a "$SRC/$d" "$DST/$d"
done
rm -rf "$DST/etc/oronix"
mkdir -p "$DST/dev" "$DST/proc" "$DST/sys" "$DST/nix" "$DST/run" "$DST/tmp" \
         "$DST/root/.local/state/oronix" "$DST/benchwork/fixtures-master/js" \
         "$DST/benchwork/fixtures-master/py"
chmod 1777 "$DST/tmp"
ln -s /nix/var/nix/gcroots/oronix/nix/runtime "$DST/root/.local/state/oronix/runtime"
chown -R 0:0 "$DST"

# Provision missing tools with --max-jobs 0 --no-link and preserve Oronix app ownership/SELinux
NIX_UID=$(stat -c %u "$NIX_DIR")
NIX_GID=$(stat -c %g "$NIX_DIR")
NIX_CTX=$(stat -c %C "$NIX_DIR")
ls -1 "$NIX_DIR/store" > "$BASE/tmp/store_before.txt"

fix_nix_perms() {
  ls -1 "$NIX_DIR/store" > "$BASE/tmp/store_after.txt"
  awk 'NR==FNR{a[$0]=1;next} !($0 in a)' "$BASE/tmp/store_before.txt" "$BASE/tmp/store_after.txt" | while read -r entry; do
    [ -e "$NIX_DIR/store/$entry" ] || continue
    chown -h -R "$NIX_UID:$NIX_GID" "$NIX_DIR/store/$entry" 2>/dev/null || chown -R "$NIX_UID:$NIX_GID" "$NIX_DIR/store/$entry"
    chcon -h -R "$NIX_CTX" "$NIX_DIR/store/$entry" 2>/dev/null || chcon -R "$NIX_CTX" "$NIX_DIR/store/$entry"
  done
  chown -R "$NIX_UID:$NIX_GID" "$NIX_DIR/var/nix/db"
  chcon -R "$NIX_CTX" "$NIX_DIR/var/nix/db"
}
trap fix_nix_perms EXIT

"$BASE/bin/libjanux-cfr.so" -b "$NIX_DIR:/nix" "$DST" \
  /usr/bin/env HOME=/root SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt \
               NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt NIX_REMOTE= \
  /usr/bin/nix build --max-jobs 0 --no-link --print-out-paths \
    "path:$NP#git" "path:$NP#nodejs" "path:$NP#pnpm" "path:$NP#bun" \
    "path:$NP#python313" "path:$NP#python313Packages.pip" "path:$NP#uv" \
    "path:$NP#coreutils" "path:$NP#bash" "path:$NP#gnutar" "path:$NP#gzip" \
  > "$BASE/tmp/tool_paths.txt"
SHEOF

# Push pinned fixture manifests from repository
adb shell "su -c 'cat > /data/local/tmp/oronix-pkgbench/rootfs/benchwork/fixtures-master/js/package.json'" \
  < "$SCRIPT_DIR/fixtures/package.json"
adb shell "su -c 'cat > /data/local/tmp/oronix-pkgbench/rootfs/benchwork/fixtures-master/py/requirements-locked.txt'" \
  < "$SCRIPT_DIR/fixtures/requirements-locked.txt"

echo "=== [3/6] Running 5-runtime linkat EACCES self-test & warming offline fixtures ==="
adb shell "su -c 'NPM_REGISTRY=\"$NPM_REGISTRY\" PYPI_INDEX=\"$PYPI_INDEX\" sh -s'" <<'SHEOF'
set -eu
BASE=/data/local/tmp/oronix-pkgbench
ROOTFS=$BASE/rootfs
BIN=$BASE/bin
PROOT=$BIN/proot-termux
NIX_DIR=/data/data/today.honkai.oronix/files/nix

# Resolve real store bin dirs (using nodejs-slim/npm directly avoids tawcroot bind-abs-symlink quirk)
BENCH_PATH="/nix/store/a19nll1xma72xfjjpnkn6637hykl7w55-git-2.56.1/bin:/nix/store/57k2lihql0w94ij8prj9aw1hf2jihnwx-nodejs-slim-24.22.3/bin:/nix/store/4a0wkll0avmmc9cj7ff8lh482iy4wxz6-nodejs-slim-24.22.3-npm/bin:/nix/store/iw64aqkdhmrz806z28prlvxp70x8gfjw-pnpm-12.9.0/bin:/nix/store/8bwa6c9lllmzbqggjnmwfjvq3fs73y61-bun-1.4.5/bin:/nix/store/z8midf62v7d8qkh01gfsr0bvvvx1yfjf-python3-3.13.18/bin:/nix/store/593wgn1g7hyh4bv9s0jqfk7apk5s84jb-python3.13-pip-26.2.2/bin:/nix/store/jwlzc7kj20s564kc9pbs5gx2wwypna5l-uv-0.13.13/bin:/nix/store/ywi10s7z3fa20vwhfcf0a5sp5z9a18vv-coreutils-9.12/bin:/nix/store/wxr1n8i5v5sk40jmmqryf9p7vn4aw3r3-bash-interactive-5.3p20/bin:/nix/store/n07xcfyb0y8iijgl2kh8vrswgnmcxyal-gnutar-1.35/bin:/nix/store/yg35494asbyi71zis8frkc1kb5qyyib2-gzip-1.15/bin:/usr/bin:/bin"
BASH=/nix/store/wxr1n8i5v5sk40jmmqryf9p7vn4aw3r3-bash-interactive-5.3p20/bin/bash

unmount_chroot() {
  for mp in "$ROOTFS/nix" "$ROOTFS/dev" "$ROOTFS/sys" "$ROOTFS/proc"; do
    if grep -q " $mp " /proc/mounts 2>/dev/null; then
      umount "$mp" 2>/dev/null || umount -l "$mp" 2>/dev/null || true
    fi
  done
}
trap unmount_chroot EXIT

# 5-runtime linkat verification self-test
SELF_CMD='
  set -e
  d=/benchwork/selftest_$1
  rm -rf "$d" && mkdir -p "$d"
  printf "oronix-linkat-verify\n" > "$d/a"
  ln "$d/a" "$d/b"
  cmp -s "$d/a" "$d/b"
  echo "$1: a=$(stat -c "%i:%h" "$d/a") b=$(stat -c "%i:%h" "$d/b")"
'

mount -t proc proc "$ROOTFS/proc"
mount -o bind /sys "$ROOTFS/sys"
mount -o bind /dev "$ROOTFS/dev"
mount -o bind "$NIX_DIR" "$ROOTFS/nix"
chroot "$ROOTFS" /usr/bin/env -i HOME=/root PATH="$BENCH_PATH" "$BASH" -c "$SELF_CMD" _ native_chroot
unmount_chroot

"$BIN/linkat_eacces_wrap" -- "$BIN/libjanux-base.so" -b "$NIX_DIR:/nix" "$ROOTFS" \
  /usr/bin/env -i HOME=/root PATH="$BENCH_PATH" "$BASH" -c "$SELF_CMD" _ janux_base

"$BIN/linkat_eacces_wrap" -- "$BIN/libjanux-cfr.so" -b "$NIX_DIR:/nix" "$ROOTFS" \
  /usr/bin/env -i HOME=/root PATH="$BENCH_PATH" "$BASH" -c "$SELF_CMD" _ janux_cfr

rm -rf "$BASE/tawcroot"
(cd "$ROOTFS" && "$BIN/linkat_eacces_wrap" -- "$BIN/libtawcroot.so" -r "$ROOTFS" -b /dev:/dev -b /proc:/proc -b /sys:/sys -b "$NIX_DIR:/nix:ro" -- \
  /usr/bin/env -i HOME=/root PATH="$BENCH_PATH" "$BASH" -c "$SELF_CMD" _ tawcroot)
test -d "$BASE/tawcroot/link"

LD_LIBRARY_PATH="$PROOT/lib" PROOT_LOADER="$PROOT/libexec/proot/loader" \
PROOT_LOADER_32="$PROOT/libexec/proot/loader32" PROOT_TMP_DIR="$BASE/tmp" \
  "$PROOT/bin/proot" --kill-on-exit --link2symlink -r "$ROOTFS" -b /dev -b /proc -b /sys -b "$NIX_DIR:/nix" -w / \
  /usr/bin/env -i HOME=/root PATH="$BENCH_PATH" "$BASH" -c "$SELF_CMD" _ proot_l2s
test -n "$(find "$ROOTFS/benchwork/selftest_proot_l2s" -name '.l2s.*')"
rm -rf "$ROOTFS/benchwork/selftest_"* "$BASE/tawcroot"

# Warm offline caches and construct deterministic Git fixture
mkdir -p "$ROOTFS/benchwork/fixtures-master/caches/npm" \
         "$ROOTFS/benchwork/fixtures-master/caches/pnpm" \
         "$ROOTFS/benchwork/fixtures-master/caches/pnpm-meta" \
         "$ROOTFS/benchwork/fixtures-master/caches/bun" \
         "$ROOTFS/benchwork/fixtures-master/caches/py-wheels" \
         "$ROOTFS/benchwork/fixtures-master/caches/uv" \
         "$ROOTFS/benchwork/fixtures-master/git"

cat > "$ROOTFS/tmp/warm_fixtures.sh" <<'G_EOF'
set -eu
cd /tmp

# npm
rm -rf /tmp/w_npm && mkdir -p /tmp/w_npm
cp /benchwork/fixtures-master/js/package.json /tmp/w_npm/
(cd /tmp/w_npm && npm install --ignore-scripts --no-audit --no-fund --registry="$NPM_REGISTRY" --cache=/benchwork/fixtures-master/caches/npm >/dev/null)
cp /tmp/w_npm/package-lock.json /benchwork/fixtures-master/js/package-lock.json

# pnpm
rm -rf /tmp/w_pnpm && mkdir -p /tmp/w_pnpm
cp /benchwork/fixtures-master/js/package.json /tmp/w_pnpm/
(cd /tmp/w_pnpm && HOME=/benchwork/fixtures-master/caches/pnpm-meta XDG_CACHE_HOME=/benchwork/fixtures-master/caches/pnpm-meta/cache XDG_STATE_HOME=/benchwork/fixtures-master/caches/pnpm-meta/state \
  pnpm install --ignore-scripts --registry="$NPM_REGISTRY" --store-dir=/benchwork/fixtures-master/caches/pnpm >/dev/null)
cp /tmp/w_pnpm/pnpm-lock.yaml /benchwork/fixtures-master/js/pnpm-lock.yaml
rm -rf /tmp/w_pnpm

# bun
rm -rf /tmp/w_bun && mkdir -p /tmp/w_bun
cp /benchwork/fixtures-master/js/package.json /tmp/w_bun/
printf '[install]\nregistry = "%s"\n' "$NPM_REGISTRY" > /tmp/w_bun/bunfig.toml
(cd /tmp/w_bun && bun install --ignore-scripts --cache-dir=/benchwork/fixtures-master/caches/bun >/dev/null 2>&1)
cp /tmp/w_bun/bun.lock /tmp/w_bun/bunfig.toml /benchwork/fixtures-master/js/
rm -rf /tmp/w_bun

# Python wheelhouse + uv unpacked cache
pip download --index-url "$PYPI_INDEX" --only-binary=:all: --no-deps \
  -r /benchwork/fixtures-master/py/requirements-locked.txt \
  -d /benchwork/fixtures-master/caches/py-wheels >/dev/null
rm -rf /tmp/w_uv_venv
uv venv --no-python-downloads --python "$(which python3)" /tmp/w_uv_venv >/dev/null 2>&1
uv pip install --python /tmp/w_uv_venv/bin/python --no-index \
  --find-links /benchwork/fixtures-master/caches/py-wheels \
  --cache-dir /benchwork/fixtures-master/caches/uv \
  --no-deps -q -r /benchwork/fixtures-master/py/requirements-locked.txt
rm -rf /tmp/w_uv_venv

# Deterministic 3,500-file Git fixture (500-file diff vA <-> vB, packed bare repo)
rm -rf /tmp/w_git && mkdir -p /tmp/w_git/repo
python3 - <<'PYEOF'
import os, shutil
src_root = "/tmp/w_npm/node_modules"
dst_root = "/tmp/w_git/repo"
files = []
for dp, dns, fns in os.walk(src_root):
    dns.sort()
    for fn in sorted(fns):
        fp = os.path.join(dp, fn)
        if not os.path.islink(fp) and os.path.getsize(fp) <= 2 * 1024 * 1024:
            files.append((os.path.relpath(fp, src_root), fp))
for rel, fp in files[:3500]:
    out = os.path.join(dst_root, "packages", rel)
    os.makedirs(os.path.dirname(out), exist_ok=True)
    shutil.copy2(fp, out)
PYEOF
rm -rf /tmp/w_npm

cd /tmp/w_git/repo
git init -q -b main
git config user.name "Oronix Bench"
git config user.email "bench@oronix.local"
git add -A && git commit -q -m "Initial import (vA)" && git tag vA
python3 - <<'PYEOF'
import subprocess
files = sorted(subprocess.check_output(["git", "ls-files"], text=True).splitlines())
step = max(1, len(files) // 500)
targets = files[::step][:500]
for b in range(5):
    for f in targets[b*100:(b+1)*100]:
        with open(f, "ab") as fp:
            fp.write(f"\n// bench-rev-vB batch={b} file={f}\n".encode())
    subprocess.check_call(["git", "add", "-u"])
    subprocess.check_call(["git", "commit", "-q", "-m", f"Update batch {b+1}"])
PYEOF
git tag vB && git checkout -q vA && git gc --aggressive --prune=now -q
git clone --bare -q /tmp/w_git/repo /benchwork/fixtures-master/git/repo.git
cp -a /tmp/w_git/repo /benchwork/fixtures-master/git/worktree
cd /tmp && rm -rf /tmp/w_git
G_EOF

"$BIN/libjanux-cfr.so" -b "$NIX_DIR:/nix" "$ROOTFS" \
  /usr/bin/env -i HOME=/root PATH="$BENCH_PATH" LANG=C.UTF-8 \
               SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt \
               NPM_REGISTRY="$NPM_REGISTRY" PYPI_INDEX="$PYPI_INDEX" \
  "$BASH" /tmp/warm_fixtures.sh
rm -f "$ROOTFS/tmp/warm_fixtures.sh"
SHEOF

echo "=== [4/6] Running locked-core microbenchmark, full timing matrix, and disk matrix ==="
adb shell "su -c 'POLICY=\"$POLICY\" FREQ_KHZ=\"$FREQ_KHZ\" TASKSET_MASK=\"$TASKSET_MASK\" NPM_REGISTRY=\"$NPM_REGISTRY\" sh -s'" <<'SHEOF'
set -eu
BASE=/data/local/tmp/oronix-pkgbench
ROOTFS=$BASE/rootfs
BIN=$BASE/bin
PROOT=$BIN/proot-termux
NIX_DIR=/data/data/today.honkai.oronix/files/nix
RESULTS=$BASE/results
mkdir -p "$RESULTS"

BENCH_PATH="/nix/store/a19nll1xma72xfjjpnkn6637hykl7w55-git-2.56.1/bin:/nix/store/57k2lihql0w94ij8prj9aw1hf2jihnwx-nodejs-slim-24.22.3/bin:/nix/store/4a0wkll0avmmc9cj7ff8lh482iy4wxz6-nodejs-slim-24.22.3-npm/bin:/nix/store/iw64aqkdhmrz806z28prlvxp70x8gfjw-pnpm-12.9.0/bin:/nix/store/8bwa6c9lllmzbqggjnmwfjvq3fs73y61-bun-1.4.5/bin:/nix/store/z8midf62v7d8qkh01gfsr0bvvvx1yfjf-python3-3.13.18/bin:/nix/store/593wgn1g7hyh4bv9s0jqfk7apk5s84jb-python3.13-pip-26.2.2/bin:/nix/store/jwlzc7kj20s564kc9pbs5gx2wwypna5l-uv-0.13.13/bin:/nix/store/ywi10s7z3fa20vwhfcf0a5sp5z9a18vv-coreutils-9.12/bin:/nix/store/wxr1n8i5v5sk40jmmqryf9p7vn4aw3r3-bash-interactive-5.3p20/bin:/nix/store/n07xcfyb0y8iijgl2kh8vrswgnmcxyal-gnutar-1.35/bin:/nix/store/yg35494asbyi71zis8frkc1kb5qyyib2-gzip-1.15/bin:/usr/bin:/bin"
BASH=/nix/store/wxr1n8i5v5sk40jmmqryf9p7vn4aw3r3-bash-interactive-5.3p20/bin/bash
PY=/nix/store/z8midf62v7d8qkh01gfsr0bvvvx1yfjf-python3-3.13.18/bin/python3

P="/sys/devices/system/cpu/cpufreq/$POLICY"
MP=/sys/kernel/msm_performance/parameters
ORIG_GOV=$(cat "$P/scaling_governor")
ORIG_MIN=$(cat "$P/scaling_min_freq")
ORIG_MAX=$(cat "$P/scaling_max_freq")
CPUS=$(cat "$P/related_cpus")

mp_pairs() {
  val="$1"
  out=""
  for c in $CPUS; do out="${out}${c}:${val} "; done
  printf '%s' "$out"
}

unmount_chroot() {
  for mp in "$ROOTFS/nix" "$ROOTFS/dev" "$ROOTFS/sys" "$ROOTFS/proc"; do
    if grep -q " $mp " /proc/mounts 2>/dev/null; then
      umount "$mp" 2>/dev/null || umount -l "$mp" 2>/dev/null || true
    fi
  done
}

mount_chroot() {
  unmount_chroot
  mount -t proc proc "$ROOTFS/proc"
  mount -o bind /sys "$ROOTFS/sys"
  mount -o bind /dev "$ROOTFS/dev"
  mount -o bind "$NIX_DIR" "$ROOTFS/nix"
}

cleanup() {
  unmount_chroot
  if [ -w "$MP/cpu_min_freq" ]; then
    mp_pairs "$ORIG_MIN" > "$MP/cpu_min_freq" 2>/dev/null || true
    mp_pairs "$ORIG_MAX" > "$MP/cpu_max_freq" 2>/dev/null || true
  fi
  echo "$ORIG_GOV" > "$P/scaling_governor" 2>/dev/null || true
  echo "$ORIG_MIN" > "$P/scaling_min_freq" 2>/dev/null || true
  echo "$ORIG_MAX" > "$P/scaling_max_freq" 2>/dev/null || true
}
trap cleanup EXIT INT TERM

if [ -w "$MP/cpu_max_freq" ]; then
  mp_pairs "$FREQ_KHZ" > "$MP/cpu_max_freq"
  mp_pairs "$FREQ_KHZ" > "$MP/cpu_min_freq"
fi
echo performance > "$P/scaling_governor"
echo "$FREQ_KHZ" > "$P/scaling_max_freq"
echo "$FREQ_KHZ" > "$P/scaling_min_freq"
sleep 0.1

calc_delta() {
  awk -v a="$1" -v b="$2" 'BEGIN {
    split(a, A, "."); split(b, B, ".");
    ns = (B[1] - A[1]) * 1000000000 + (B[2] + 0) - (A[2] + 0);
    printf "%.0f %.3f", ns, ns / 1000000.0;
  }'
}

du_total_kib() {
  du -sk -c "$@" | awk 'END { print $1 }'
}

exec_rt() {
  rt_kind="$1"; cmd_str="$2"; pinned="$3"
  TS=""; [ "$pinned" = "1" ] && TS="taskset $TASKSET_MASK"
  case "$rt_kind" in
    native_chroot)
      $TS chroot "$ROOTFS" /usr/bin/env -i HOME=/root PATH="$BENCH_PATH" LANG=C.UTF-8 "$BASH" -c "$cmd_str" ;;
    janux_base)
      $TS "$BIN/linkat_eacces_wrap" -- "$BIN/libjanux-base.so" -b "$NIX_DIR:/nix" "$ROOTFS" \
        /usr/bin/env -i HOME=/root PATH="$BENCH_PATH" LANG=C.UTF-8 "$BASH" -c "$cmd_str" ;;
    janux_cfr)
      $TS "$BIN/linkat_eacces_wrap" -- "$BIN/libjanux-cfr.so" -b "$NIX_DIR:/nix" "$ROOTFS" \
        /usr/bin/env -i HOME=/root PATH="$BENCH_PATH" LANG=C.UTF-8 "$BASH" -c "$cmd_str" ;;
    tawcroot)
      (cd "$ROOTFS" && $TS "$BIN/linkat_eacces_wrap" -- "$BIN/libtawcroot.so" -r "$ROOTFS" -b /dev:/dev -b /proc:/proc -b /sys:/sys -b "$NIX_DIR:/nix:ro" -- \
        /usr/bin/env -i HOME=/root PATH="$BENCH_PATH" LANG=C.UTF-8 "$BASH" -c "$cmd_str") ;;
    proot_l2s)
      LD_LIBRARY_PATH="$PROOT/lib" PROOT_LOADER="$PROOT/libexec/proot/loader" \
      PROOT_LOADER_32="$PROOT/libexec/proot/loader32" PROOT_TMP_DIR="$BASE/tmp" \
      $TS "$PROOT/bin/proot" --kill-on-exit --link2symlink -r "$ROOTFS" -b /dev -b /proc -b /sys -b "$NIX_DIR:/nix" -w / \
        /usr/bin/env -i HOME=/root PATH="$BENCH_PATH" LANG=C.UTF-8 "$BASH" -c "$cmd_str" ;;
  esac
}

# --- Part 1: linkat microbenchmark (0B, 4KiB, 64KiB, 1MiB, 16MiB; 5 interleaved rounds) ---
cat > "$ROOTFS/benchwork/linkat_microbench.py" <<'PYEOF'
import json, os, shutil, sys, time
workdir, runtime = sys.argv[1], sys.argv[2]
CASES = [("0B", 0, 200), ("4KiB", 4096, 200), ("64KiB", 65536, 200), ("1MiB", 1048576, 50), ("16MiB", 16777216, 10)]
chunk = bytes([(i * 31 + 17) & 0xff for i in range(65536)])
out = {"runtime": runtime, "cases": {}}
for label, size, n in CASES:
    d = os.path.join(workdir, f"case_{label}")
    shutil.rmtree(d, ignore_errors=True); os.makedirs(d)
    srcs = [os.path.join(d, f"src_{i}") for i in range(n)]
    dst1s = [os.path.join(d, f"dst1_{i}") for i in range(n)]
    dst2s = [os.path.join(d, f"dst2_{i}") for i in range(n)]
    for p in srcs:
        with open(p, "wb") as f:
            rem = size
            while rem >= len(chunk): f.write(chunk); rem -= len(chunk)
            if rem > 0: f.write(chunk[:rem])
    t0 = time.perf_counter_ns()
    for s, d1 in zip(srcs, dst1s): os.link(s, d1)
    t1 = time.perf_counter_ns()
    st_s1, st_d1 = os.stat(srcs[0]), os.stat(dst1s[0])
    assert st_d1.st_size == size
    t2 = time.perf_counter_ns()
    for s, d2 in zip(srcs, dst2s): os.link(s, d2)
    t3 = time.perf_counter_ns()
    st_d2 = os.stat(dst2s[0])
    assert st_d2.st_size == size
    f_ns, s_ns = t1 - t0, t3 - t2
    out["cases"][label] = {
        "size_bytes": size, "n": n,
        "first_link_total_ns": f_ns, "first_link_us_per_op": round(f_ns / n / 1000.0, 3),
        "first_link_mib_per_s": round((size * n / 1048576.0) / (f_ns / 1e9), 2) if size > 0 else None,
        "second_link_total_ns": s_ns, "second_link_us_per_op": round(s_ns / n / 1000.0, 3),
        "second_link_mib_per_s": round((size * n / 1048576.0) / (s_ns / 1e9), 2) if size > 0 else None,
        "sample_same_inode": (st_s1.st_ino == st_d1.st_ino),
        "sample_nlink_after_first": st_d1.st_nlink, "sample_nlink_after_second": st_d2.st_nlink,
    }
    shutil.rmtree(d)
print(json.dumps(out))
PYEOF

rm -f "$RESULTS/microbench_linkat.ndjson" "$RESULTS/matrix_timings.ndjson" "$RESULTS/disk_usage.ndjson"
for rnd in 0 1 2 3 4 5; do
  for rt in native_chroot janux_base janux_cfr tawcroot proot_l2s; do
    rm -rf "$ROOTFS/benchwork/mb_tmp" "$BASE/tawcroot"
    mkdir -p "$ROOTFS/benchwork/mb_tmp"
    [ "$rt" = "native_chroot" ] && mount_chroot
    fb=$(cat "$P/cpuinfo_cur_freq")
    res=$(exec_rt "$rt" "$PY /benchwork/linkat_microbench.py /benchwork/mb_tmp $rt" 1)
    fa=$(cat "$P/cpuinfo_cur_freq")
    [ "$rt" = "native_chroot" ] && unmount_chroot
    printf '{"round":%d,"freq_before_khz":%d,"freq_after_khz":%d,"data":%s}\n' "$rnd" "$fb" "$fa" "$res" >> "$RESULTS/microbench_linkat.ndjson"
    rm -rf "$ROOTFS/benchwork/mb_tmp" "$BASE/tawcroot"
  done
done

# --- Part 2: Full package manager & git timing matrix (1 warm-up + 5 measured rounds) ---
run_cell() {
  grp="$1"; rt_kind="$2"; wl="$3"; extra="$4"
  W="/benchwork/run_${grp}"; HW="$ROOTFS$W"; MAX_RND=5; rnd=0
  while [ "$rnd" -le "$MAX_RND" ]; do
    case "$wl" in
      npm)
        if [ "$rt_kind" = "tawcroot" ] || [ "$rt_kind" = "proot_l2s" ]; then exec_rt "$rt_kind" "rm -rf '$W/p_npm'" 0 >/dev/null 2>&1 || true; else rm -rf "$HW/p_npm"; fi
        mkdir -p "$HW/p_npm"
        cp "$ROOTFS/benchwork/fixtures-master/js/package.json" "$ROOTFS/benchwork/fixtures-master/js/package-lock.json" "$HW/p_npm/"
        CMD="cd '$W/p_npm' && npm ci --offline --ignore-scripts --no-audit --no-fund --cache='$W/caches/npm'" ;;
      pnpm)
        if [ "$rt_kind" = "tawcroot" ] || [ "$rt_kind" = "proot_l2s" ]; then exec_rt "$rt_kind" "rm -rf '$W/p_pnpm'" 0 >/dev/null 2>&1 || true; else rm -rf "$HW/p_pnpm"; fi
        mkdir -p "$HW/p_pnpm"
        cp "$ROOTFS/benchwork/fixtures-master/js/package.json" "$ROOTFS/benchwork/fixtures-master/js/pnpm-lock.yaml" "$HW/p_pnpm/"
        CMD="cd '$W/p_pnpm' && HOME='$W/caches/pnpm-meta' XDG_CACHE_HOME='$W/caches/pnpm-meta/cache' XDG_STATE_HOME='$W/caches/pnpm-meta/state' pnpm install --offline --frozen-lockfile --ignore-scripts --registry='$NPM_REGISTRY' --store-dir='$W/caches/pnpm' $extra" ;;
      bun)
        if [ "$rt_kind" = "tawcroot" ] || [ "$rt_kind" = "proot_l2s" ]; then exec_rt "$rt_kind" "rm -rf '$W/p_bun'" 0 >/dev/null 2>&1 || true; else rm -rf "$HW/p_bun"; fi
        mkdir -p "$HW/p_bun"
        cp "$ROOTFS/benchwork/fixtures-master/js/package.json" "$ROOTFS/benchwork/fixtures-master/js/bun.lock" "$ROOTFS/benchwork/fixtures-master/js/bunfig.toml" "$HW/p_bun/"
        CMD="cd '$W/p_bun' && bun install --offline --frozen-lockfile --ignore-scripts --cache-dir='$W/caches/bun' $extra" ;;
      uv)
        if [ "$rt_kind" = "tawcroot" ] || [ "$rt_kind" = "proot_l2s" ]; then exec_rt "$rt_kind" "rm -rf '$W/p_uv_venv'" 0 >/dev/null 2>&1 || true; else rm -rf "$HW/p_uv_venv"; fi
        CMD="uv venv --no-python-downloads --python \$(which python3) '$W/p_uv_venv' && uv pip install --python '$W/p_uv_venv/bin/python' --offline --no-index --find-links /benchwork/fixtures-master/caches/py-wheels --cache-dir '$W/caches/uv' --no-deps $extra -r /benchwork/fixtures-master/py/requirements-locked.txt" ;;
      pip)
        if [ "$rt_kind" = "tawcroot" ] || [ "$rt_kind" = "proot_l2s" ]; then exec_rt "$rt_kind" "rm -rf '$W/p_pip_venv'" 0 >/dev/null 2>&1 || true; else rm -rf "$HW/p_pip_venv"; fi
        CMD="python3 -m venv --without-pip '$W/p_pip_venv' && pip --python '$W/p_pip_venv/bin/python' install --no-index --find-links /benchwork/fixtures-master/caches/py-wheels --no-deps --no-cache-dir -q -r /benchwork/fixtures-master/py/requirements-locked.txt" ;;
      git_status)
        CMD="cd '$W/git_wt' && for i in 1 2 3 4 5 6 7 8 9 10; do git status --porcelain; done" ;;
      git_checkout)
        CMD="cd '$W/git_wt' && git checkout -q vB && git checkout -q vA" ;;
      git_clone_local)
        if [ "$rt_kind" = "tawcroot" ] || [ "$rt_kind" = "proot_l2s" ]; then exec_rt "$rt_kind" "rm -rf '$W/p_git_clone'" 0 >/dev/null 2>&1 || true; else rm -rf "$HW/p_git_clone"; fi
        CMD="git clone --local $extra -q '$W/caches/git-bare' '$W/p_git_clone'" ;;
    esac
    fb=$(cat "$P/cpuinfo_cur_freq"); t0=$(date +%s.%N)
    set +e; out_msg=$(exec_rt "$rt_kind" "$CMD" 1 2>&1); rc=$?; set -e
    t1=$(date +%s.%N); fa=$(cat "$P/cpuinfo_cur_freq")
    set -- $(calc_delta "$t0" "$t1"); dt_ns="$1"; dt_ms="$2"
    dt_ms_int=$(awk -v m="$dt_ms" 'BEGIN { printf "%.0f", m }')
    if [ "$rnd" -eq 1 ] && [ "$dt_ms_int" -gt 45000 ]; then MAX_RND=3; fi
    err_snip=""; [ "$rc" -ne 0 ] && err_snip=$(printf '%s' "$out_msg" | tail -n 3 | tr '\n\r"' '   ')
    printf '{"group":"%s","runtime":"%s","workload":"%s","extra":"%s","round":%d,"rc":%d,"elapsed_ns":%s,"elapsed_ms":%s,"freq_before_khz":%d,"freq_after_khz":%d,"err":"%s"}\n' \
      "$grp" "$rt_kind" "$wl" "$extra" "$rnd" "$rc" "$dt_ns" "$dt_ms" "$fb" "$fa" "$err_snip" >> "$RESULTS/matrix_timings.ndjson"
    rnd=$((rnd + 1))
  done
}

run_group() {
  grp="$1"; rt_kind="$2"; shift 2
  HW="$ROOTFS/benchwork/run_${grp}"
  rm -rf "$HW"; [ "$rt_kind" = "tawcroot" ] && rm -rf "$BASE/tawcroot"
  mkdir -p "$HW/caches"
  cp -a "$ROOTFS/benchwork/fixtures-master/caches/." "$HW/caches/"
  cp -a "$ROOTFS/benchwork/fixtures-master/git/repo.git" "$HW/caches/git-bare"
  cp -a "$ROOTFS/benchwork/fixtures-master/git/worktree" "$HW/git_wt"
  [ "$rt_kind" = "native_chroot" ] && mount_chroot
  for spec in "$@"; do
    wl="${spec%%|*}"; extra="${spec#*|}"
    [ "$extra" = "$wl" ] && extra=""
    run_cell "$grp" "$rt_kind" "$wl" "$extra"
  done
  [ "$rt_kind" = "native_chroot" ] && unmount_chroot
  rm -rf "$HW"; [ "$rt_kind" = "tawcroot" ] && rm -rf "$BASE/tawcroot"
}

run_group native_chroot native_chroot npm pnpm bun uv pip git_status git_checkout git_clone_local
run_group janux_base janux_base npm pnpm bun uv pip git_status git_checkout git_clone_local
run_group janux_cfr janux_cfr npm pnpm bun uv pip git_status git_checkout git_clone_local
run_group janux_recommended janux_cfr "pnpm|--config.package-import-method=copy" "bun|--backend=copyfile" "uv|--link-mode=copy" "git_clone_local|--no-hardlinks"
run_group janux_bun_symlink janux_cfr "bun|--backend=symlink"
run_group tawcroot tawcroot npm pnpm bun uv pip git_status git_checkout git_clone_local
run_group proot_l2s proot_l2s npm pnpm bun uv pip git_status git_checkout git_clone_local

# --- Part 3: Disk usage deduplication matrix (store, +1proj, +2proj) ---
measure_disk() {
  grp="$1"; rt_kind="$2"; tool="$3"; extra="$4"
  D="/benchwork/disk_${grp}_${tool}"; HD="$ROOTFS$D"
  rm -rf "$HD" "$BASE/tawcroot"; mkdir -p "$HD/p1" "$HD/p2"
  case "$tool" in
    pnpm)
      cp -a "$ROOTFS/benchwork/fixtures-master/caches/pnpm" "$HD/store"
      cp -a "$ROOTFS/benchwork/fixtures-master/caches/pnpm-meta" "$HD/meta"
      cp "$ROOTFS/benchwork/fixtures-master/js/package.json" "$ROOTFS/benchwork/fixtures-master/js/pnpm-lock.yaml" "$HD/p1/"
      cp "$ROOTFS/benchwork/fixtures-master/js/package.json" "$ROOTFS/benchwork/fixtures-master/js/pnpm-lock.yaml" "$HD/p2/"
      C1="cd '$D/p1' && HOME='$D/meta' XDG_CACHE_HOME='$D/meta/cache' XDG_STATE_HOME='$D/meta/state' pnpm install --offline --frozen-lockfile --ignore-scripts --registry='$NPM_REGISTRY' --store-dir='$D/store' $extra"
      C2="cd '$D/p2' && HOME='$D/meta' XDG_CACHE_HOME='$D/meta/cache' XDG_STATE_HOME='$D/meta/state' pnpm install --offline --frozen-lockfile --ignore-scripts --registry='$NPM_REGISTRY' --store-dir='$D/store' $extra"
      P1="$HD/p1/node_modules"; P2="$HD/p2/node_modules" ;;
    bun)
      cp -a "$ROOTFS/benchwork/fixtures-master/caches/bun" "$HD/store"
      cp "$ROOTFS/benchwork/fixtures-master/js/package.json" "$ROOTFS/benchwork/fixtures-master/js/bun.lock" "$ROOTFS/benchwork/fixtures-master/js/bunfig.toml" "$HD/p1/"
      cp "$ROOTFS/benchwork/fixtures-master/js/package.json" "$ROOTFS/benchwork/fixtures-master/js/bun.lock" "$ROOTFS/benchwork/fixtures-master/js/bunfig.toml" "$HD/p2/"
      C1="cd '$D/p1' && bun install --offline --frozen-lockfile --ignore-scripts --cache-dir='$D/store' $extra"
      C2="cd '$D/p2' && bun install --offline --frozen-lockfile --ignore-scripts --cache-dir='$D/store' $extra"
      P1="$HD/p1/node_modules"; P2="$HD/p2/node_modules" ;;
    uv)
      cp -a "$ROOTFS/benchwork/fixtures-master/caches/uv" "$HD/store"
      C1="uv venv --no-python-downloads --python \$(which python3) '$D/p1/venv' && uv pip install --python '$D/p1/venv/bin/python' --offline --no-index --find-links /benchwork/fixtures-master/caches/py-wheels --cache-dir '$D/store' --no-deps $extra -r /benchwork/fixtures-master/py/requirements-locked.txt"
      C2="uv venv --no-python-downloads --python \$(which python3) '$D/p2/venv' && uv pip install --python '$D/p2/venv/bin/python' --offline --no-index --find-links /benchwork/fixtures-master/caches/py-wheels --cache-dir '$D/store' --no-deps $extra -r /benchwork/fixtures-master/py/requirements-locked.txt"
      P1="$HD/p1/venv"; P2="$HD/p2/venv" ;;
  esac
  [ "$rt_kind" = "native_chroot" ] && mount_chroot
  k0=$(du_total_kib "$HD/store")
  exec_rt "$rt_kind" "$C1" 1 >/dev/null 2>&1
  if [ "$rt_kind" = "tawcroot" ] && [ -d "$BASE/tawcroot" ]; then
    k1=$(du_total_kib "$HD/store" "$P1" "$BASE/tawcroot")
  else k1=$(du_total_kib "$HD/store" "$P1"); fi
  exec_rt "$rt_kind" "$C2" 1 >/dev/null 2>&1
  if [ "$rt_kind" = "tawcroot" ] && [ -d "$BASE/tawcroot" ]; then
    k2=$(du_total_kib "$HD/store" "$P1" "$P2" "$BASE/tawcroot")
  else k2=$(du_total_kib "$HD/store" "$P1" "$P2"); fi
  [ "$rt_kind" = "native_chroot" ] && unmount_chroot
  printf '{"group":"%s","runtime":"%s","tool":"%s","extra":"%s","store_only_kib":%d,"store_plus_1proj_kib":%d,"store_plus_2proj_kib":%d}\n' \
    "$grp" "$rt_kind" "$tool" "$extra" "$k0" "$k1" "$k2" >> "$RESULTS/disk_usage.ndjson"
  rm -rf "$HD" "$BASE/tawcroot"
}

for tool in pnpm bun uv; do
  measure_disk native_chroot native_chroot "$tool" ""
  measure_disk janux_base janux_base "$tool" ""
  measure_disk janux_cfr janux_cfr "$tool" ""
  case "$tool" in
    pnpm) measure_disk janux_recommended janux_cfr pnpm "--config.package-import-method=copy" ;;
    bun)
      measure_disk janux_recommended janux_cfr bun "--backend=copyfile"
      measure_disk janux_bun_symlink janux_cfr bun "--backend=symlink" ;;
    uv) measure_disk janux_recommended janux_cfr uv "--link-mode=copy" ;;
  esac
  measure_disk tawcroot tawcroot "$tool" ""
  measure_disk proot_l2s proot_l2s "$tool" ""
done
SHEOF

echo "=== [5/6] Pulling raw results back to $OUT_DIR ==="
for f in microbench_linkat.ndjson matrix_timings.ndjson disk_usage.ndjson; do
  adb shell "su -c 'cat /data/local/tmp/oronix-pkgbench/results/$f'" > "$OUT_DIR/$f"
done

if [[ "$KEEP_REMOTE" -eq 0 ]]; then
  echo "=== [6/6] Cleaning up /data/local/tmp/oronix-pkgbench on device ==="
  adb shell "su -c '
    if grep -q oronix-pkgbench /proc/mounts; then echo \"ERROR: leaked mounts!\" >&2; exit 1; fi
    rm -rf /data/local/tmp/oronix-pkgbench
  '"
fi
echo "Done. Raw outputs saved in $OUT_DIR"
