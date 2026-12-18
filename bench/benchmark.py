#!/usr/bin/env python3
"""
Runs every implementation through the same scenarios, one at a time, against the same PostgreSQL.

  python3 bench/benchmark.py [--impls springboot,go,nodejs] [--duration 20s] [--warmup 10s]

Writes bench/results/<timestamp>.json and prints a markdown table.
"""
import argparse
import json
import os
import pathlib
import subprocess
import threading
import time

ROOT = pathlib.Path(__file__).resolve().parent.parent
PORTS = {"springboot": 18081, "go": 18082, "nodejs": 18083, "rust": 18084}
DEVICES8 = ",".join(f"egs-{i}" for i in range(1, 9))
SCENARIOS = [  # (name, concurrency, devices)
    ("1 client, 1 device", 1, "egs-1"),
    ("16 clients, 1 device", 16, "egs-1"),
    ("16 clients, 8 devices", 16, DEVICES8),
    ("64 clients, 8 devices", 64, DEVICES8),
    ("16 clients, auto pool of 8", 16, "auto"),
    ("64 clients, auto pool of 8", 64, "auto"),
]
TICK = os.sysconf("SC_CLK_TCK")
PAGE = os.sysconf("SC_PAGE_SIZE")


def tree(pid):
    out = subprocess.run(["pgrep", "-P", str(pid)], capture_output=True, text=True).stdout.split()
    pids = [pid]
    for c in out:
        pids += tree(int(c))
    return pids


def cpu_seconds(pids):
    total = 0
    for p in pids:
        try:
            f = open(f"/proc/{p}/stat").read().rsplit(")", 1)[1].split()
            total += int(f[11]) + int(f[12])  # utime + stime
        except OSError:
            pass
    return total / TICK


def rss_mb(pids):
    total = 0
    for p in pids:
        try:
            total += int(open(f"/proc/{p}/statm").read().split()[1]) * PAGE
        except OSError:
            pass
    return total / 1024 / 1024


def artifact(impl):
    if impl == "springboot":
        p = ROOT / "springboot/target/zatca-signing-service-1.0.0.jar"
        return f"{p.stat().st_size / 1e6:.0f} MB jar (+ JRE)"
    if impl == "go":
        return f"{(ROOT / 'go/bin/zatca-signer').stat().st_size / 1e6:.0f} MB static binary"
    if impl == "nodejs":
        size = sum(f.stat().st_size for f in (ROOT / "nodejs/node_modules").rglob("*") if f.is_file())
        return f"{size / 1e6:.0f} MB node_modules (+ Node runtime)"
    if impl == "rust":
        return f"{(ROOT / 'rust/target/release/zatca-signer').stat().st_size / 1e6:.0f} MB binary"


def bench(impl, duration, warmup, only=None):
    port = PORTS[impl]
    env = dict(os.environ, ZATCA_DEVICE_IDS=DEVICES8, ZATCA_DB_POOL="20", FRESH_DB="0")
    if impl == "nodejs":
        env.update(ZATCA_WORKERS="8", ZATCA_DB_POOL="3")
    subprocess.run([ROOT / "bench/fresh-db.sh", f"zatca_{impl}"], check=True, capture_output=True)
    t0 = time.monotonic()
    subprocess.run([ROOT / "bench/start.sh", impl, str(port)], check=True, env=env, capture_output=True)
    startup = time.monotonic() - t0
    pid = int((ROOT / f"bench/.pids/{impl}.pid").read_text())
    time.sleep(2)
    res = {"impl": impl, "startup_s": round(startup, 2), "idle_rss_mb": round(rss_mb(tree(pid))), "artifact": artifact(impl),
           "scenarios": []}
    try:
        picked = [SCENARIOS[int(i) - 1] for i in only.split(",")] if only else SCENARIOS
        for name, conc, devices in picked:
            # each scenario stores ~1 GB of signed XML; keep the chain rows, drop the invoice copies
            subprocess.run(["podman", "exec", "zatca-pg", "psql", "-q", "-U", "zatca", "-d", f"zatca_{impl}",
                            "-c", "TRUNCATE signed_invoice"], check=True, capture_output=True)
            peak = [0.0]
            stop = threading.Event()

            def sample():
                while not stop.is_set():
                    peak[0] = max(peak[0], rss_mb(tree(pid)))
                    time.sleep(0.5)
            th = threading.Thread(target=sample)
            th.start()
            # warm-up runs inside the load tester; CPU is measured around the measured window only
            # by running warm-up separately first.
            subprocess.run([ROOT / "bench/loadtest/loadtest", "-url", f"http://localhost:{port}", "-c", str(conc),
                            "-devices", devices, "-d", warmup, "-warmup", "0s",
                            "-sample", ROOT / "spec/samples/invoice-mixed-vat.json"], check=True, capture_output=True)
            c0 = cpu_seconds(tree(pid))
            out = subprocess.run([ROOT / "bench/loadtest/loadtest", "-url", f"http://localhost:{port}", "-c", str(conc),
                                  "-devices", devices, "-d", duration, "-warmup", "0s", "-impl", impl,
                                  "-sample", ROOT / "spec/samples/invoice-mixed-vat.json"],
                                 check=True, capture_output=True, text=True).stdout
            c1 = cpu_seconds(tree(pid))
            stop.set()
            th.join()
            r = json.loads(out)
            r.update(scenario=name, peak_rss_mb=round(peak[0]),
                     cpu_ms_per_req=round((c1 - c0) * 1000 / max(r["requests"], 1), 3))
            res["scenarios"].append(r)
            print(f"  {impl:10s} {name:24s} rps={r['rps']:8.1f} p50={r['p50_ms']:7.2f} p95={r['p95_ms']:7.2f} "
                  f"p99={r['p99_ms']:7.2f} err={r['errors']} cpu/req={r['cpu_ms_per_req']}ms rss={r['peak_rss_mb']}MB", flush=True)
    finally:
        subprocess.run([ROOT / "bench/stop.sh", impl], capture_output=True)
        subprocess.run(["podman", "exec", "zatca-pg", "psql", "-q", "-U", "zatca", "-d", "postgres",
                        "-c", f"DROP DATABASE IF EXISTS zatca_{impl} WITH (FORCE)"], capture_output=True)
    return res


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--impls", default="springboot,go,nodejs")
    ap.add_argument("--duration", default="20s")
    ap.add_argument("--warmup", default="10s")
    ap.add_argument("--scenarios", help="comma-separated scenario numbers (1-based) to run; default all")
    a = ap.parse_args()
    results = []
    for impl in a.impls.split(","):
        print(f"== {impl}", flush=True)
        results.append(bench(impl, a.duration, a.warmup, a.scenarios))
    out = ROOT / "bench/results"
    out.mkdir(exist_ok=True)
    stamp = time.strftime("%Y%m%d-%H%M%S")
    (out / f"{stamp}.json").write_text(json.dumps(results, indent=2))
    print(f"\nwrote bench/results/{stamp}.json\n")
    print("| impl | scenario | req/s | p50 ms | p95 ms | p99 ms | errors | CPU ms/req | peak RSS MB |")
    print("|---|---|---:|---:|---:|---:|---:|---:|---:|")
    for res in results:
        for r in res["scenarios"]:
            print(f"| {res['impl']} | {r['scenario']} | {r['rps']:.0f} | {r['p50_ms']:.1f} | {r['p95_ms']:.1f} | "
                  f"{r['p99_ms']:.1f} | {r['errors']} | {r['cpu_ms_per_req']:.2f} | {r['peak_rss_mb']} |")
    print("\n| impl | startup s | idle RSS MB | artifact |")
    print("|---|---:|---:|---|")
    for res in results:
        print(f"| {res['impl']} | {res['startup_s']} | {res['idle_rss_mb']} | {res['artifact']} |")


if __name__ == "__main__":
    main()
