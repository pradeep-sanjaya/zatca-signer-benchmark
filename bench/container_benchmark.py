#!/usr/bin/env python3
"""
Benchmarks the three container images under identical resource limits and measures CPU and memory
from each container's cgroup (cpu.stat / memory.current), not from inside the process.

  python3 bench/container_benchmark.py [--impls springboot,go,nodejs] [--cpus 4] [--memory 1g]
                                       [--duration 20s] [--warmup 10s]

Needs: the zatca-signer-<impl>:1.0.0 images, the zatca-pg container (port 55432) and bench/loadtest/loadtest.
Writes bench/results/containers-<timestamp>.json and prints markdown tables.
"""
import argparse
import json
import os
import pathlib
import subprocess
import threading
import time
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
PORTS = {"springboot": 18091, "go": 18092, "nodejs": 18093}
DEVICES8 = ",".join(f"egs-{i}" for i in range(1, 9))
SCENARIOS = [  # (name, concurrency, devices)
    ("idle", 0, None),
    ("1 client, 1 device", 1, "egs-1"),
    ("16 clients, auto pool of 8", 16, "auto"),
    ("64 clients, auto pool of 8", 64, "auto"),
]


def sh(*args, check=True):
    return subprocess.run([str(a) for a in args], check=check, capture_output=True, text=True).stdout.strip()


def psql(db, sql):
    sh("podman", "exec", "zatca-pg", "psql", "-q", "-U", "zatca", "-d", db, "-c", sql)


class Cgroup:
    """Reads a running container's cgroup v2 files."""

    def __init__(self, name):
        rel = sh("podman", "inspect", "--format", "{{.State.CgroupPath}}", name)
        base = pathlib.Path("/sys/fs/cgroup" + rel)
        # crun may nest the process one level deeper ("container" sub-cgroup)
        self.path = base if (base / "cpu.stat").exists() else base / "container"
        if not (self.path / "cpu.stat").exists():
            raise SystemExit(f"cgroup files not found under {base}")

    def cpu_usec(self):
        for line in (self.path / "cpu.stat").read_text().splitlines():
            k, v = line.split()
            if k == "usage_usec":
                return int(v)
        return 0

    def mem_mb(self):
        """Working set like `docker stats`: memory.current minus inactive file cache."""
        current = int((self.path / "memory.current").read_text())
        stat = dict(line.split() for line in (self.path / "memory.stat").read_text().splitlines())
        return (current - int(stat.get("inactive_file", 0))) / 1024 / 1024


def env_for(impl, port, cpus):
    db = f"zatca_{impl}"
    env = {"PORT": port, "ZATCA_DEVICE_IDS": DEVICES8, "ZATCA_DB_POOL": 20}
    if impl == "springboot":
        env.update(ZATCA_DB_URL=f"jdbc:postgresql://localhost:55432/{db}", ZATCA_DB_USER="zatca", ZATCA_DB_PASSWORD="zatca")
    else:
        env["ZATCA_PG_URL"] = f"postgres://zatca:zatca@localhost:55432/{db}"
    if impl == "nodejs":
        env.update(ZATCA_WORKERS=int(float(cpus)), ZATCA_DB_POOL=max(2, 20 // int(float(cpus))))
    return env


def healthy(port):
    try:
        with urllib.request.urlopen(f"http://localhost:{port}/healthz", timeout=1) as r:
            return r.status == 200
    except OSError:
        return False


def bench(impl, a):
    port, name = PORTS[impl], f"zatca-bench-{impl}"
    db = f"zatca_{impl}"
    sh("podman", "rm", "-f", name, check=False)
    psql("postgres", f"DROP DATABASE IF EXISTS {db} WITH (FORCE)")
    psql("postgres", f"CREATE DATABASE {db}")
    args = ["podman", "run", "-d", "--name", name, "--network", "host", f"--cpus={a.cpus}", f"--memory={a.memory}",
            "--memory-swap", a.memory, "--security-opt", "label=disable",
            # the dev key is mode 600 for the host user: keep-id maps that user into the container
            "--userns=keep-id", "--user", f"{os.getuid()}:{os.getgid()}", "-v", f"{ROOT}/keys/dev:/keys:ro"]
    for k, v in env_for(impl, port, a.cpus).items():
        args += ["-e", f"{k}={v}"]
    t0 = time.monotonic()
    sh(*args, f"zatca-signer-{impl}:1.0.0")
    try:
        while not healthy(port):
            if time.monotonic() - t0 > 120:
                print(sh("podman", "logs", "--tail", "30", name, check=False))
                raise SystemExit(f"{impl} did not become healthy")
            time.sleep(0.05)
        startup = time.monotonic() - t0
        cg = Cgroup(name)
        image_mb = int(sh("podman", "image", "inspect", "--format", "{{.Size}}", f"zatca-signer-{impl}:1.0.0")) / 1e6
        res = {"impl": impl, "image_mb": round(image_mb), "startup_s": round(startup, 2), "cpus": a.cpus,
               "memory_limit": a.memory, "scenarios": []}
        for scen, conc, devices in SCENARIOS:
            psql(db, "TRUNCATE signed_invoice")  # ~1 GB of XML per scenario otherwise
            if conc:
                sh(ROOT / "bench/loadtest/loadtest", "-url", f"http://localhost:{port}", "-c", conc, "-devices", devices,
                   "-d", a.warmup, "-warmup", "0s", "-sample", ROOT / "spec/samples/invoice-mixed-vat.json")
            else:
                time.sleep(3)
            samples, stop = [], threading.Event()

            def sample():
                while not stop.is_set():
                    samples.append(cg.mem_mb())
                    time.sleep(0.25)
            th = threading.Thread(target=sample)
            th.start()
            c0, w0 = cg.cpu_usec(), time.monotonic()
            if conc:
                out = json.loads(sh(ROOT / "bench/loadtest/loadtest", "-url", f"http://localhost:{port}", "-c", conc,
                                    "-devices", devices, "-d", a.duration, "-warmup", "0s", "-impl", impl,
                                    "-sample", ROOT / "spec/samples/invoice-mixed-vat.json"))
            else:
                time.sleep(10)
                out = {"requests": 0, "errors": 0, "rps": 0, "p50_ms": 0, "p95_ms": 0, "p99_ms": 0}
            c1, w1 = cg.cpu_usec(), time.monotonic()
            stop.set()
            th.join()
            cores = (c1 - c0) / 1e6 / (w1 - w0)
            r = {"scenario": scen, "concurrency": conc, **{k: out[k] for k in ("requests", "errors", "rps", "p50_ms", "p95_ms", "p99_ms")},
                 "cpu_cores_avg": round(cores, 2), "cpu_pct_of_limit": round(100 * cores / float(a.cpus), 1),
                 "cpu_ms_per_req": round((c1 - c0) / 1000 / out["requests"], 3) if out["requests"] else None,
                 "mem_avg_mb": round(sum(samples) / len(samples)), "mem_peak_mb": round(max(samples))}
            res["scenarios"].append(r)
            print(f"  {impl:10s} {scen:28s} rps={r['rps']:8.1f} p95={r['p95_ms']:7.2f} err={r['errors']} "
                  f"cpu={r['cpu_cores_avg']:.2f} cores ({r['cpu_pct_of_limit']}%) ms/req={r['cpu_ms_per_req']} "
                  f"mem avg/peak={r['mem_avg_mb']}/{r['mem_peak_mb']} MB", flush=True)
    finally:
        sh("podman", "rm", "-f", name, check=False)
        psql("postgres", f"DROP DATABASE IF EXISTS {db} WITH (FORCE)")
    return res


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--impls", default="springboot,go,nodejs")
    ap.add_argument("--cpus", default="4")
    ap.add_argument("--memory", default="1g")
    ap.add_argument("--duration", default="20s")
    ap.add_argument("--warmup", default="10s")
    a = ap.parse_args()
    results = []
    for impl in a.impls.split(","):
        print(f"== {impl} (limits: {a.cpus} CPUs, {a.memory})", flush=True)
        results.append(bench(impl, a))
    out = ROOT / "bench/results"
    out.mkdir(exist_ok=True)
    path = out / f"containers-{time.strftime('%Y%m%d-%H%M%S')}.json"
    path.write_text(json.dumps(results, indent=2))
    print(f"\nwrote {path.relative_to(ROOT)}\n")
    print("| impl | scenario | req/s | p95 ms | errors | CPU cores (avg) | % of CPU limit | CPU ms/req | mem avg MB | mem peak MB |")
    print("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|")
    for res in results:
        for r in res["scenarios"]:
            print(f"| {res['impl']} | {r['scenario']} | {r['rps']:.0f} | {r['p95_ms']:.1f} | {r['errors']} | "
                  f"{r['cpu_cores_avg']:.2f} | {r['cpu_pct_of_limit']}% | {r['cpu_ms_per_req'] or '–'} | "
                  f"{r['mem_avg_mb']} | {r['mem_peak_mb']} |")
    print("\n| impl | image MB | startup s |")
    print("|---|---:|---:|")
    for res in results:
        print(f"| {res['impl']} | {res['image_mb']} | {res['startup_s']} |")


if __name__ == "__main__":
    main()
