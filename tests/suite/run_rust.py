"""Runs Manhattan generated suite cases sequentially against a single MC 26.3 Fabric server via Deming.

Usage:
    python tests/suite/run_rust.py --cases tmp/rust-suite-smoke --families clear_box,clear_wet --out tmp/rust-suite-smoke-out
"""
from __future__ import annotations

import argparse
import json
import os
import pathlib
import re
import subprocess
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / "deming"))
import waves  # noqa: E402  (mod_version)

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
# A Deming checkout beside this one, or wherever MANHATTAN_DEMING_DIR points.
DEMING_DIR = pathlib.Path(os.environ.get("MANHATTAN_DEMING_DIR") or REPO_ROOT.parent / "Deming")
DEFAULT_DEMING = DEMING_DIR / "target" / "debug" / "deming.exe"
DEFAULT_DEMING_CONFIG = DEMING_DIR / "target" / "deming-test-config.json"

SUITE_RESULT_RE = re.compile(
    r"SUITE_RESULT\s+id=(\S+)\s+family=(\S+)\s+pass=(\S+)\s+script_pass=(\S+)\s+"
    r"checks=(\S+)\s+elapsed_ms=(-?\d+)\s+blocks_moved=(-?\d+)\s+stuck_count=(-?\d+)\s+"
    r"interrupts_handled=(-?\d+)\s+deaths=(-?\d+)\s+reason=(.*)$"
)


def discover_cases(cases_dir: pathlib.Path, families: set[str] | None, area: str | None, limit: int | None):
    cases = []
    for p in sorted(cases_dir.rglob("*.json")):
        if p.name.lower() in ("index.json", "manifest.json", "summary.json"):
            continue
        try:
            data = json.loads(p.read_text(encoding="utf-8"))
        except Exception:
            continue
        if not isinstance(data, dict) or "setup" not in data or "script" not in data:
            continue
        cid = str(data.get("id") or p.stem)
        fam = str(data.get("family") or (cid.split("/")[0] if "/" in cid else "unknown"))
        data_area = str(data.get("area") or "")
        if families and fam not in families:
            continue
        if area and data_area != area:
            continue
        cases.append((fam, cid, p.resolve(), data))
    cases.sort(key=lambda item: (item[0], item[1]))
    if limit is not None and limit > 0:
        cases = cases[:limit]
    return cases


def find_deming_workspace(config_path: pathlib.Path) -> pathlib.Path | None:
    if not config_path.is_file():
        return None
    try:
        cfg = json.loads(config_path.read_text(encoding="utf-8"))
        ws = cfg.get("workspace_dir")
        return pathlib.Path(ws) if ws else None
    except Exception:
        return None


def collect_suite_lines(text: str, out_rows: list[dict], seen_ids: set[str]):
    for line in text.splitlines():
        idx = line.find("SUITE_RESULT ")
        if idx < 0:
            continue
        m = SUITE_RESULT_RE.search(line[idx:])
        if not m:
            continue
        cid, fam, passed, sp, checks, ms, moved, stuck, intr, deaths, reason = m.groups()
        if cid in seen_ids:
            continue
        seen_ids.add(cid)
        out_rows.append({
            "id": cid,
            "family": fam,
            "pass": passed == "true",
            "script_pass": sp == "true",
            "checks": checks,
            "elapsed_ms": int(ms),
            "blocks_moved": int(moved),
            "stuck_count": int(stuck),
            "interrupts_handled": int(intr),
            "deaths": int(deaths),
            "reason": reason.strip(),
        })


def scan_recent_logs(deming_ws: pathlib.Path | None, started_at: float) -> tuple[list[dict], pathlib.Path | None]:
    rows: list[dict] = []
    seen: set[str] = set()
    matched_run: pathlib.Path | None = None
    if not deming_ws:
        return rows, matched_run
    runs_dir = deming_ws / "runs"
    if not runs_dir.is_dir():
        return rows, matched_run
    candidates = [
        d for d in runs_dir.iterdir()
        if d.is_dir() and d.stat().st_mtime >= started_at - 5.0
    ]
    candidates.sort(key=lambda d: d.stat().st_mtime, reverse=True)
    for run_dir in candidates:
        for log_file in sorted(run_dir.rglob("*.log")):
            try:
                content = log_file.read_text(encoding="utf-8", errors="replace")
            except Exception:
                continue
            if "SUITE_RESULT " in content:
                matched_run = run_dir
                collect_suite_lines(content, rows, seen)
        if rows:
            break
    return rows, matched_run


def write_reports(out_dir: pathlib.Path, rows: list[dict], expected_cases: list[tuple[str, str, pathlib.Path, dict]]):
    by_id = {r["id"]: r for r in rows}
    ordered = []
    for fam, cid, _path, _data in expected_cases:
        if cid in by_id:
            ordered.append(by_id[cid])
        else:
            ordered.append({
                "id": cid,
                "family": fam,
                "pass": False,
                "script_pass": False,
                "checks": "0/0",
                "elapsed_ms": -1,
                "blocks_moved": 0,
                "stuck_count": 0,
                "interrupts_handled": 0,
                "deaths": 0,
                "reason": "missing from server log",
            })

    with (out_dir / "results.jsonl").open("w", encoding="utf-8") as f:
        for r in ordered:
            f.write(json.dumps(r) + "\n")

    families: dict[str, dict] = {}
    for r in ordered:
        f = families.setdefault(r["family"], {"total": 0, "passed": 0, "failed": 0, "failures": []})
        f["total"] += 1
        if r["pass"]:
            f["passed"] += 1
        else:
            f["failed"] += 1
            f["failures"].append({"id": r["id"], "reason": r["reason"], "checks": r["checks"]})

    total = len(ordered)
    passed = sum(1 for r in ordered if r["pass"])
    summary = {
        "total": total,
        "passed": passed,
        "failed": total - passed,
        "pass_rate": round(100.0 * passed / total, 2) if total else 0.0,
        "families": families,
    }
    (out_dir / "summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")

    md = [
        "# Rust Engine Suite Results",
        "",
        f"- Total: {total}",
        f"- Passed: {passed} ({summary['pass_rate']}%)",
        f"- Failed: {total - passed}",
        "",
        "| Family | Passed | Total | Failure reason(s) |",
        "| --- | ---: | ---: | --- |",
    ]
    for fam in sorted(families):
        st = families[fam]
        reasons = "; ".join(f"{x['id']}: {x['reason']}" for x in st["failures"]) or "-"
        md.append(f"| {fam} | {st['passed']} | {st['total']} | {reasons} |")
    (out_dir / "report.md").write_text("\n".join(md) + "\n", encoding="utf-8")

    print("\n=== Rust Suite Summary ===")
    print(f"Total: {passed}/{total} ({summary['pass_rate']}%)")
    print(f"{'Family':<18} {'Pass':>6} {'Total':>6}  Reason")
    print("-" * 72)
    for fam in sorted(families):
        st = families[fam]
        reasons = "; ".join(f"{x['id']}: {x['reason']}" for x in st["failures"]) or "-"
        print(f"{fam:<18} {st['passed']:>6} {st['total']:>6}  {reasons}")


def find_cached_fabric_api(deming_ws: pathlib.Path | None) -> pathlib.Path | None:
    if not deming_ws:
        return None
    servers_dir = deming_ws / "servers"
    if not servers_dir.is_dir():
        return None
    for d in sorted(servers_dir.iterdir(), key=lambda p: p.stat().st_mtime, reverse=True):
        mods = d / "mods"
        if not mods.is_dir():
            continue
        for jar in mods.glob("fabric-api-*.jar"):
            if jar.is_file():
                return jar.resolve()
    return None


def main() -> int:
    ap = argparse.ArgumentParser(description="Run Manhattan suite cases via Rust engine + Deming")
    ap.add_argument("--cases", required=True, help="Directory with generated JSON case files")
    ap.add_argument("--families", default="", help="Comma-separated family filter")
    ap.add_argument("--area", default="", help="Optional area filter")
    ap.add_argument("--limit", type=int, default=0, help="Max total cases (0 = all)")
    ap.add_argument("--batch-size", type=int, default=12, help="Cases per Deming server session")
    ap.add_argument("--max-case-secs", type=int, default=0, help="Optional per-case cap in seconds (0 = uncapped)")
    ap.add_argument("--out", default="tmp/rust-suite-out", help="Output directory")
    ap.add_argument("--release", action="store_true", help="Use release manhattan-engine.exe")
    ap.add_argument("--deming", default=str(DEFAULT_DEMING))
    ap.add_argument("--deming-config", default=str(DEFAULT_DEMING_CONFIG))
    ap.add_argument("--timeout-pad", type=int, default=120)
    args = ap.parse_args()

    cases_dir = pathlib.Path(args.cases)
    if not cases_dir.is_absolute():
        cases_dir = (REPO_ROOT / cases_dir).resolve()
    out_dir = pathlib.Path(args.out)
    if not out_dir.is_absolute():
        out_dir = (REPO_ROOT / out_dir).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    engine_bin = REPO_ROOT / "rust" / "target" / ("release" if args.release else "debug") / "manhattan-engine.exe"
    if not engine_bin.is_file():
        print(f"ERROR: Rust engine binary not found at {engine_bin}", file=sys.stderr)
        return 2

    fam_filter = {f.strip() for f in args.families.split(",") if f.strip()} or None
    area_filter = args.area.strip() or None
    cases = discover_cases(cases_dir, fam_filter, area_filter, args.limit or None)
    if not cases:
        print(f"ERROR: No matching suite cases found in {cases_dir}", file=sys.stderr)
        return 2

    print(f"Discovered {len(cases)} suite case(s) across {len({c[0] for c in cases})} family(ies).")
    deming_bin = pathlib.Path(args.deming)
    deming_cfg = pathlib.Path(args.deming_config)
    deming_ws = find_deming_workspace(deming_cfg)
    cached_fabric_api = find_cached_fabric_api(deming_ws)

    all_rows: list[dict] = []
    batch_size = max(1, args.batch_size)
    by_seed: dict[str | None, list[tuple[str, str, pathlib.Path, dict]]] = {}
    for c in cases:
        raw_seed = c[3].get("world_seed")
        seed_key = None if raw_seed is None else str(raw_seed)
        by_seed.setdefault(seed_key, []).append(c)

    batches: list[tuple[str | None, list[tuple[str, str, pathlib.Path, dict]]]] = []
    for seed_key in sorted(by_seed, key=lambda s: (s is not None, s or "")):
        group = by_seed[seed_key]
        for i in range(0, len(group), batch_size):
            batches.append((seed_key, group[i : i + batch_size]))

    for bi, (seed_key, batch) in enumerate(batches, start=1):
        manifest_path = (out_dir / f"batch_{bi:03d}_manifest.json").resolve()
        manifest_path.write_text(
            json.dumps([str(item[2]).replace("\\", "/") for item in batch], indent=2),
            encoding="utf-8",
        )
        est_sum = sum(
            min(
                float(args.max_case_secs) if args.max_case_secs > 0 else 1e9,
                float(item[3].get("limit_s") or max(60.0, float(item[3].get("est", 60.0)) * 2.0)),
            )
            for item in batch
        )
        timeout_secs = max(240, int(est_sum) + args.timeout_pad)

        server_props = {
            "server-ip": "127.0.0.1",
            "level-type": "minecraft:flat" if seed_key is None else "minecraft:normal",
            "view-distance": "8",
            "simulation-distance": "8",
            "enforce-secure-profile": "false",
            "pause-when-empty-seconds": "0",
            "difficulty": "easy",
            "white-list": "false",
            "enforce-whitelist": "false",
            "manhattan-fleet-bench": "rust_clear_4",
            "manhattan-suite-manifest": str(manifest_path).replace("\\", "/"),
        }
        if args.max_case_secs > 0:
            server_props["manhattan-suite-max-secs"] = str(args.max_case_secs)
        if seed_key is not None:
            server_props["level-seed"] = seed_key

        spec_path = (out_dir / f"batch_{bi:03d}_spec.json").resolve()
        spec = {
            "name": f"rust-suite-batch-{bi:03d}",
            "engines": [
                {
                    "id": "suite_engine",
                    "workers": ["Rust01"],
                    "require_fleet": True,
                    "mode": "worker",
                }
            ],
            "server": {
                "mc_version": "26.3",
                "loader": "fabric",
                "online_mode": False,
                "server_properties": server_props,
                "ready_pattern": "Done \\(",
                "auto_connect_clients": True,
                "ram_mb": 2048,
                "loader_version": "0.20.1",
                "mods": [
                    (
                        {"local_path": str(cached_fabric_api).replace("\\", "/")}
                        if cached_fabric_api
                        else {"modrinth": {"project_id_or_slug": "fabric-api", "version_id": None}}
                    ),
                    {"local_path": f"fleet-server/build/libs/manhattan-fleet-server-{waves.mod_version()}.jar"},
                    {"local_path": f"fleet-server/build/libs/manhattan-fleet-benchbridge-{waves.mod_version()}.jar"},
                ],
                "test_rule": {
                    "log_pattern": {
                        "success_regex": "SUITE_BATCH_DONE"
                    }
                },
            },
            "timeout_secs": timeout_secs,
            "fail_fast": True,
        }
        spec_path.write_text(json.dumps(spec, indent=2), encoding="utf-8")

        env = os.environ.copy()
        env["MANHATTAN_ENGINE"] = str(engine_bin)
        env["MANHATTAN_WORKER_TIMEOUT_SECS"] = str(timeout_secs)

        print(f"\n[Batch {bi}/{len(batches)}] {len(batch)} case(s), timeout={timeout_secs}s ...", flush=True)
        batch_rows = []
        run_dir = None
        for attempt in range(1, 4):
            started_at = time.time()
            proc = subprocess.run(
                [str(deming_bin), "--config", str(deming_cfg), "run", "submit", str(spec_path)],
                cwd=str(REPO_ROOT),
                env=env,
                capture_output=True,
                text=True,
            )
            (out_dir / f"batch_{bi:03d}_deming.stdout.log").write_text(proc.stdout, encoding="utf-8")
            (out_dir / f"batch_{bi:03d}_deming.stderr.log").write_text(proc.stderr, encoding="utf-8")

            batch_rows, run_dir = scan_recent_logs(deming_ws, started_at)
            if not batch_rows:
                seen = set()
                collect_suite_lines(proc.stdout + "\n" + proc.stderr, batch_rows, seen)
            if batch_rows or proc.returncode == 0:
                break
            err_text = (proc.stderr or "") + (proc.stdout or "")
            if ("network error" in err_text or "failed to resolve" in err_text) and attempt < 3:
                print(f"[Batch {bi}/{len(batches)}] transient network/resolve error on attempt {attempt}, retrying in 5s...", flush=True)
                time.sleep(5)
                continue
            break
        all_rows.extend(batch_rows)
        print(
            f"[Batch {bi}/{len(batches)}] exit={proc.returncode}, parsed {len(batch_rows)} result(s)"
            + (f", run={run_dir}" if run_dir else ""),
            flush=True,
        )
        if proc.returncode != 0 and not batch_rows:
            print(proc.stdout[-1500:])
            print(proc.stderr[-1500:], file=sys.stderr)

    write_reports(out_dir, all_rows, cases)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
