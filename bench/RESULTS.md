# Implementation comparison: Spring Boot vs Go vs Node.js

Run on 2026-12-18. Machine: Intel Core Ultra 7 165H (22 logical CPUs), 15 GB RAM, Fedora 42.
Database: PostgreSQL 16 in a local rootless podman container (`zatca-pg`, port 55432), a fresh database
for each implementation. Raw numbers: `bench/results/20261218-185430.json`. Reproduce with
`python3 bench/benchmark.py`.

All three implement the same spec (`spec/API.md`). All three pass `spec/conformance.py`, including the
UBL 2.1 XSD check and 60 concurrent requests on one device. Given the same input and signing time, all
three produce **byte-identical** signed XML (deterministic RFC 6979 ECDSA).

Each request is the 5-line mixed-VAT sample with a fresh UUID. It is a full sign: validate, calculate,
build the XML, hash, ECDSA sign, build the QR, then lock the device chain, insert the invoice (~12 KB of
XML) and commit. Each measured window is 20 s, after a 10 s warm-up.

## Latency and throughput

| impl | scenario | req/s | p50 ms | p95 ms | p99 ms | errors | CPU ms/req | peak RSS MB |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| springboot | 1 client, 1 device | 264 | 3.6 | 5.8 | 7.7 | 0 | 2.86 | 353 |
| springboot | 16 clients, 1 device | 430 | 39.0 | 69.6 | 89.2 | 0 | 1.46 | 377 |
| springboot | 16 clients, 8 devices | 1740 | 8.1 | 16.6 | 20.6 | 0 | 1.16 | 588 |
| springboot | 64 clients, 8 devices | 1535 | 35.7 | 59.9 | 302.2 | 0 | 1.35 | 595 |
| go | 1 client, 1 device | 202 | 4.6 | 6.7 | 7.9 | 0 | 1.31 | 19 |
| go | 16 clients, 1 device | 265 | 40.9 | 196.2 | 328.4 | 0 | 1.24 | 27 |
| go | 16 clients, 8 devices | 1785 | 9.0 | 11.2 | 13.3 | 0 | 1.58 | 30 |
| go | 64 clients, 8 devices | 1841 | 34.0 | 43.1 | 50.4 | 0 | 1.48 | 35 |
| nodejs (8 workers) | 1 client, 1 device | 127 | 7.6 | 10.1 | 11.4 | 0 | 3.16 | 1165 |
| nodejs (8 workers) | 16 clients, 1 device | 158 | 107.9 | 139.2 | 151.8 | 0 | 4.27 | 1476 |
| nodejs (8 workers) | 16 clients, 8 devices | 1008 | 13.1 | 29.8 | 36.2 | 0 | 3.05 | 2040 |
| nodejs (8 workers) | 64 clients, 8 devices | 1150 | 51.9 | 78.2 | 99.8 | 0 | 2.87 | 2061 |

| impl | startup | idle RSS | deployable | non-blank LOC (main code) |
|---|---:|---:|---|---:|
| springboot | 4.3 s | 290 MB | 37 MB jar + JRE 21 | 1291 |
| go | 0.15 s | 17 MB | 17 MB static binary | 1250 |
| nodejs | 0.67 s | 907 MB (8 processes) | 41 MB node_modules + Node 24 | 711 |

## What the numbers say

1. **All three meet the < 100 ms goal by a wide margin** in normal operation (p95 of 6–10 ms with one
   client, and 11–30 ms at 16 concurrent clients spread over 8 devices). The original 300 ms was not
   caused by the language.

2. **The real limit is the ICV/PIH chain, not the runtime.** Invoices for one EGS unit must be signed
   one after another, so the device's row lock serialises them. With 16 clients on **one** device, every
   implementation queues: 160–430 req/s, p95 70–200 ms. Repeated runs of this scenario varied by
   ±40% for both Go and Spring Boot (Spring Boot got 238–243 req/s and p95 128–187 ms on re-runs), so
   treat the differences between implementations here as noise. **Spread load across several EGS units**
   (ZATCA allows many per taxpayer). With 8 devices, throughput goes up 4–7× and p95 drops to 11–30 ms.

3. **Go** has the best tail under heavy load (p99 50 ms at 64 clients, versus 302 ms for Spring Boot and
   100 ms for Node). It uses about 1/20 of the JVM's memory and starts in 0.15 s. Its throughput is close
   to Spring Boot's once the JVM has warmed up.

4. **Spring Boot** has the lowest single-client latency after warm-up (p50 3.6 ms) and the lowest CPU per
   request under load. It pays in memory (~300–600 MB), a 4 s startup, a slow first few hundred requests
   (JIT warm-up), and a worse p99 at 64 clients. That p99 comes from a Hikari pool of 20 shared by 64
   clients plus GC. Raising the pool size or using virtual threads would likely narrow it.

5. **Node.js** is about 2× the CPU per request: the secp256k1 maths runs in pure JavaScript (`@noble/curves`),
   and V8 handles big-integer arithmetic and string building less efficiently. Node also needs
   `node:cluster` (8 processes here) to use more than one core, which multiplies memory (~2 GB peak).
   It still meets the target with good margin, and it has the least code.

## Auto device pool (requests without `deviceId`)

The service picks the least recently used device that no request is signing on (`FOR UPDATE SKIP LOCKED`,
so this also works across instances). If every device is busy, it waits on the next one round-robin.
Pool of 8 devices, 5-line invoice, 20 s measured (a separate run on the same day):

| impl | scenario | req/s | p50 ms | p95 ms | p99 ms | errors |
|---|---|---:|---:|---:|---:|---:|
| springboot | 16 clients, auto pool of 8 | 1732 | 8.6 | 15.0 | 22.2 | 0 |
| springboot | 64 clients, auto pool of 8 | 1529 | 36.7 | 67.1 | 114.8 | 0 |
| go | 16 clients, auto pool of 8 | 1904 | 8.2 | 13.7 | 18.6 | 0 |
| go | 64 clients, auto pool of 8 | 1881 | 32.8 | 45.5 | 60.3 | 0 |
| nodejs | 16 clients, auto pool of 8 | 976 | 13.2 | 36.1 | 57.5 | 0 |
| nodejs | 64 clients, auto pool of 8 | 1240 | 49.1 | 81.7 | 111.7 | 0 |

* Compared with callers that all name the **same** device (16 clients, 1 device: 158–430 req/s, p95 70–200 ms),
  the auto pool gives **4–7× the throughput** and p95 of 14–36 ms. Callers don't need to know about devices at all.
* Compared with callers that already spread load perfectly over 8 devices, it costs nothing measurable
  (one extra query on the rare path where every device is busy).
* The conformance run with 4 devices split 60 concurrent auto requests 15/15/15/15 (Spring Boot) and
  14–16 per device (Go, Node), with every chain unbroken.
* The first Go run of the 64-client auto scenario failed 909 requests: the host disk was full
  (`No space left on device` from PostgreSQL). After freeing space it ran with 0 errors (numbers above).
  `bench/benchmark.py` now empties the invoice table between scenarios and drops the database afterwards.
* Run-to-run variance on this machine is high. Spring Boot's "16 clients, 8 devices" measured 1740 req/s
  in the first run and 3892 req/s (p95 5.5 ms) in the second, so compare implementations within one run only.

## Recommendation

* **The team runs Java today:** keep **Spring Boot**. The service in `springboot/` is 300 ms → ~4–8 ms, and
  the stack doesn't change. Add EGS units if throughput per device becomes the limit.
* **Choosing freely:** **Go** gives the best mix of latency, tail behaviour, memory (17 MB vs 300+ MB), startup
  and a single static binary, which suits a small, security-sensitive service that holds signing keys.
* **Node.js** works, but it costs the most CPU and memory per request for this CPU-bound, crypto-heavy job.
* **Rust** is not measured yet (no toolchain on this machine). Expect Go-like memory and slightly
  lower CPU per request. Latency would be about the same, because the database round trips under the
  device lock dominate.

## Further improvements (all implementations)

* Fewer round trips while holding the device lock: today it is SELECT … FOR UPDATE, INSERT, UPDATE, COMMIT
  (4 round trips). Merge the INSERT and UPDATE into one CTE statement and pipeline the COMMIT. That
  roughly halves the lock hold time, which directly raises throughput per device.
* Give each EGS unit to a single instance (sharding) and keep its chain head in memory. The lock read
  then disappears entirely. This only pays off if the scaling is designed around it.

## Containers: CPU and memory (Alpine images, 4 CPU / 1 GB limit each)

`python3 bench/container_benchmark.py` runs each image alone with `--cpus=4 --memory=1g`, with Postgres 16 on
the same host. CPU and memory are read from the container's cgroup: CPU is `cpu.stat` usage, memory is the
working set (`memory.current` minus inactive file cache, as `docker stats` reports it). Each load test runs
for 20 s after a 10 s warm-up, using `invoice-mixed-vat.json`. Node runs 4 cluster workers, one per CPU.
Raw data: `results/containers-20261218-203214.json`.

| impl | scenario | req/s | p95 ms | CPU cores | % of limit | CPU ms / request | mem avg MB | mem peak MB |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| springboot | idle | – | – | 0.00 | 0% | – | 162 | 162 |
| springboot | 1 client, 1 device | 216 | 7.1 | 0.70 | 18% | 3.26 | 190 | 197 |
| springboot | 16 clients, auto pool of 8 | 2414 | 11.7 | 3.02 | 75% | 1.25 | 218 | 239 |
| springboot | 64 clients, auto pool of 8 | 1584 | 64.4 | 2.36 | 59% | 1.49 | 243 | 245 |
| go | idle | – | – | 0.00 | 0% | – | 16 | 16 |
| go | 1 client, 1 device | 206 | 6.9 | 0.24 | 6% | 1.15 | 13 | 21 |
| go | 16 clients, auto pool of 8 | 2051 | 12.4 | 1.78 | 44% | 0.87 | 17 | 19 |
| go | 64 clients, auto pool of 8 | 1957 | 42.4 | 1.77 | 44% | 0.91 | 21 | 22 |
| nodejs | idle | – | – | 0.04 | 1% | – | 178 | 198 |
| nodejs | 1 client, 1 device | 125 | 10.5 | 0.49 | 12% | 3.93 | 230 | 235 |
| nodejs | 16 clients, auto pool of 8 | 1140 | 24.9 | 3.68 | 92% | 3.23 | 326 | 328 |
| nodejs | 64 clients, auto pool of 8 | 1107 | 83.5 | 3.48 | 87% | 3.16 | 340 | 344 |

| impl | image | runtime base | image MB | start to healthy |
|---|---|---|---:|---:|
| springboot | `zatca-signer-springboot:1.0.0` | eclipse-temurin:21-jre-alpine | 291 | 4.7 s |
| go | `zatca-signer-go:1.0.0` | alpine:3.25 | 32 | 0.3 s |
| nodejs | `zatca-signer-nodejs:1.0.0` | node:24-alpine | 178 | 3.1 s |

Findings:
- **Memory:** Go uses about 20 MB under load, against about 240 MB for Spring Boot and about 340 MB for Node
  (4 V8 processes). That is 12–17× less.
- **CPU per request:** Go 0.9 ms, Spring Boot 1.25–1.5 ms (after JIT warm-up), Node 3.2 ms. At the same
  request rate, Node needs about 3.5× Go's CPU.
- **Throughput** is close between Spring Boot and Go at 16 clients. Go uses only 44% of its CPU limit there,
  so the limit is the database and the 8 per-device chain locks, not the signer. More devices in the pool
  raise the ceiling. Spring Boot drops at 64 clients (Hikari pool of 20 plus lock waits); Go holds steady.
- **Latency:** every implementation stays far below the 100 ms target at p95, even at 64 concurrent clients.
- **Startup and size:** Go starts in 0.3 s from a 32 MB image, which suits fast autoscaling. The JVM's 4.7 s
  start can be cut with CDS/AOT cache, or GraalVM native image, if that matters.
- **Caveat:** Postgres shares the host's CPUs with the service under test, so the absolute numbers are
  lower than on separate machines. The relative comparison holds.
