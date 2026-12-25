#!/usr/bin/env python3
"""Analyze Oronix package-manager & linkat benchmark JSON results into Markdown tables."""

import json
import sys
from pathlib import Path


def fmt_ms(v):
    if v is None:
        return "—"
    return f"{v:.1f} ms" if v < 1000.0 else f"{v / 1000.0:.2f} s"


def fmt_mib(kib):
    return f"{kib / 1024.0:.1f} MiB"


def main():
    default_path = Path(__file__).resolve().parent / "results" / "opd2413-20261225.json"
    path = Path(sys.argv[1]) if len(sys.argv) > 1 else default_path
    data = json.loads(path.read_text(encoding="utf-8"))

    dev = data["device"]
    pin = dev["benchmark_pinning"]
    print(f"# Oronix Package Manager & `linkat` Benchmark Report (`{dev['model']}`)")
    print()
    print(
        f"- **Device**: `{dev['model']}` (`{dev['soc']}`, Android {dev['android_release']} / API {dev['android_sdk']}, `{dev['data_filesystem'].split()[0]}`)"
    )
    print(
        f"- **CPU Pinning**: `{pin['policy']}` CPUs `{pin['cpus']}` (`taskset {pin['taskset_mask']}`), "
        f"`{pin['governor']}` @ `{pin['locked_freq_khz'] / 1e6:.3f} GHz` "
        f"({pin['total_timed_runs_checked']} timed runs, **{pin['total_freq_drifts']} frequency drifts**)"
    )
    vers = data["tools"]["versions"]
    print(
        f"- **Tools**: `git {vers['git'].split()[-1]}`, `node {vers['node']}`, `npm {vers['npm']}`, "
        f"`pnpm {vers['pnpm']}`, `bun {vers['bun']}`, `python {vers['python3'].split()[-1]}`, "
        f"`pip {vers['pip'].split()[-1]}`, `uv {vers['uv'].split()[1]}`"
    )
    print()

    # 1. Microbenchmark table
    print("## 1. `host_linkat_or_copy` Microbenchmark (Median `µs/op`, 5 Interleaved Rounds)")
    print()
    mb = data["microbench_linkat"]["summary"]
    rts = ["native_chroot", "janux_base", "janux_cfr", "tawcroot", "proot_l2s"]
    print("| Size | Phase | `native_chroot` | `janux_base` (4 KiB rw) | `janux_cfr` (`copy_file_range`) | `tawcroot` (`linkstore`) | `proot_l2s` (`--link2symlink`) | `cfr` vs `base` |")
    print("| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: |")
    for sz in ["0B", "4KiB", "64KiB", "1MiB", "16MiB"]:
        row_f = [mb[sz][rt]["first_link_us_per_op_median"] for rt in rts]
        gain_f = row_f[1] / row_f[2]
        cfr_mb = mb[sz]["janux_cfr"]["first_link_mib_per_s_median"]
        cfr_str = f"{row_f[2]:.1f} µs ({cfr_mb:.0f} MiB/s)" if cfr_mb else f"{row_f[2]:.1f} µs"
        base_mb = mb[sz]["janux_base"]["first_link_mib_per_s_median"]
        base_str = f"{row_f[1]:.1f} µs ({base_mb:.0f} MiB/s)" if base_mb else f"{row_f[1]:.1f} µs"
        print(
            f"| `{sz}` | 1st link | {row_f[0]:.1f} µs | {base_str} | **{cfr_str}** | {row_f[3]:.1f} µs | {row_f[4]:.1f} µs | **{gain_f:.2f}x** |"
        )
        row_s = [mb[sz][rt]["second_link_us_per_op_median"] for rt in rts]
        gain_s = row_s[1] / row_s[2]
        print(
            f"| `{sz}` | 2nd link | {row_s[0]:.1f} µs | {row_s[1]:.1f} µs | {row_s[2]:.1f} µs | {row_s[3]:.1f} µs | {row_s[4]:.1f} µs | {gain_s:.2f}x |"
        )
    print()

    # 2. Main Package Manager & Git Wall-Clock Table
    print("## 2. Package Manager & Git Wall-Clock Matrix (Median of Rounds 1–5)")
    print()
    ms = data["matrix"]["summary"]
    workloads = ["npm", "pnpm", "bun", "uv", "pip", "git_status", "git_checkout", "git_clone_local"]
    print("| Workload | `native_chroot` | `janux_base` | `janux_cfr` | `janux_recommended` | `tawcroot` | `proot_l2s` | `cfr`/`base` | Best `janux` vs `tawcroot` | Best `janux` vs `proot_l2s` |")
    print("| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
    for wl in workloads:
        w = ms[wl]

        def cell(g):
            c = w.get(g)
            if not c:
                return "—"
            if c["rc"] != 0:
                return f"FAIL (rc={c['rc']})"
            return fmt_ms(c["median_ms"])

        m_base = w["janux_base"]["median_ms"]
        m_cfr = w["janux_cfr"]["median_ms"]
        m_rec = w.get("janux_recommended", {}).get("median_ms")
        m_sym = w.get("janux_bun_symlink", {}).get("median_ms")
        m_tawc = w["tawcroot"]["median_ms"]
        m_proot = w["proot_l2s"]["median_ms"]

        cands = [x for x in (m_cfr, m_rec, m_sym) if x is not None]
        best_j = min(cands) if cands else None

        rec_str = cell("janux_recommended")
        if wl == "bun" and m_sym is not None:
            rec_str = f"{fmt_ms(m_rec)} (`copyfile`) / **{fmt_ms(m_sym)}** (`symlink`)"
        elif wl == "pnpm" and m_rec is not None:
            rec_str = f"**{fmt_ms(m_rec)}** (`copy`)"
        elif wl == "uv" and m_rec is not None:
            rec_str = f"{fmt_ms(m_rec)} (`copy`)"
        elif wl == "git_clone_local" and m_rec is not None:
            rec_str = f"**{fmt_ms(m_rec)}** (`--no-hardlinks`)"

        gain_str = f"{m_base / m_cfr:.2f}x" if (m_base and m_cfr) else "—"
        vs_tawc = f"**{m_tawc / best_j:.2f}x**" if (m_tawc and best_j) else "—"
        vs_proot = f"**{m_proot / best_j:.2f}x**" if (m_proot and best_j) else "—"

        print(
            f"| `{wl}` | {cell('native_chroot')} | {cell('janux_base')} | {cell('janux_cfr')} | {rec_str} | {cell('tawcroot')} | {cell('proot_l2s')} | {gain_str} | {vs_tawc} | {vs_proot} |"
        )
    print()

    # 3. Round 0 (Cold First-Promotion) vs Steady State
    print("## 3. Round 0 (Cold Cache Promotion) vs Steady-State Median (Rounds 1–5)")
    print()
    print("| Workload | `janux_cfr` r0 → r1..5 | `tawcroot` r0 → r1..5 | `proot_l2s` r0 → r1..5 |")
    print("| :--- | ---: | ---: | ---: |")
    for wl in ["pnpm", "bun", "uv"]:
        cols = []
        for g in ["janux_cfr", "tawcroot", "proot_l2s"]:
            c = ms[wl][g]
            r0, med = c["warmup_round0_ms"], c["median_ms"]
            cols.append(f"{fmt_ms(r0)} → {fmt_ms(med)} ({r0 / med:.2f}x)")
        print(f"| `{wl}` | " + " | ".join(cols) + " |")
    print()

    # 4. Disk Usage Table
    print("## 4. Actual Disk Usage & Multi-Project Deduplication (`du -sk -c`)")
    print()
    print("| Tool | Group | Store Only | Store + 1 Proj | Store + 2 Projs | +Proj 1 Δ | +Proj 2 Δ |")
    print("| :--- | :--- | ---: | ---: | ---: | ---: | ---: |")
    for d in data["disk_usage"]:
        print(
            f"| `{d['tool']}` | `{d['group']}` | {fmt_mib(d['store_only_kib'])} | "
            f"{fmt_mib(d['store_plus_1proj_kib'])} | {fmt_mib(d['store_plus_2proj_kib'])} | "
            f"+{fmt_mib(d['proj1_delta_kib'])} | +{fmt_mib(d['proj2_delta_kib'])} |"
        )
    print()

    # 5. Anomalies & Findings
    print("## 5. Verified Anomalies & Compatibility Findings")
    print()
    for a in data["anomalies_and_findings"]:
        print(f"- **`{a['id']}`** ({a['runtime']} / `{a['workload']}`): {a['summary']}")


if __name__ == "__main__":
    main()
