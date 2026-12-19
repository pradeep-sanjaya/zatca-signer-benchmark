# ZATCA Phase 2 signing service: Spring Boot, Go, Node.js

A service that turns invoice data into a **signed ZATCA simplified invoice**: UBL 2.1 XML, invoice hash,
XAdES ECDSA signature, ICV/PIH chain and QR code. It is the same API in three languages, so they can be
compared directly.

```
spec/        API.md (the contract), samples/, golden/ (byte-level reference output), conformance.py
springboot/  Java 21 + Spring Boot 4.2 (reference implementation)
go/          Go 1.25, stdlib net/http + pgx
nodejs/      Node 24 + TypeScript (run directly, no build), node:http + pg
bench/       load tester, benchmark runner, start/stop scripts, RESULTS.md
keys/        generate-dev-keys.sh + dev/ (DEV-ONLY secp256k1 CA + EGS certificate)
```

Results: **bench/RESULTS.md**. All three take the original ~300 ms down to p50 4–8 ms (p95 6–10 ms) for a
single client. With 8 EGS units they serve 1,000–1,800 signed invoices/s at p95 11–30 ms.

## How it stays fast

* Keys, certificates and every value derived from them (certificate hash, issuer, serial, public key) are
  loaded **once at startup**.
* The XML is **written directly in C14N 1.1 form**, so the invoice hash is one SHA-256 over a string.
  No XML parsing, DOM, XSLT or XPath happens on the request path. The tests show this equals the formal
  definition: Apache Santuario C14N 1.1 in the Java tests, lxml in `spec/conformance.py`.
* Everything that doesn't depend on the chain is built **before** the device lock is taken. Under the
  lock: read ICV/PIH, hash, sign (~0.1–1 ms), insert, advance, commit.
* No reporting call to ZATCA in the request path (another team's service handles that).

## Run

```bash
# Postgres used by all implementations (separate DB per implementation)
podman run -d --name zatca-pg -p 55432:5432 -e POSTGRES_USER=zatca -e POSTGRES_PASSWORD=zatca \
  docker.io/library/postgres:16-alpine -c max_connections=300

bench/start.sh springboot 18081      # needs: (cd springboot && mvn -DskipTests package)
bench/start.sh go 18082              # needs: (cd go && go build -o bin/zatca-signer ./cmd/zatca-signer)
bench/start.sh nodejs 18083          # needs: (cd nodejs && npm ci)
bench/stop.sh springboot go nodejs

curl -s -H 'Content-Type: application/json' --data-binary @spec/samples/invoice-basic.json \
  localhost:18082/v1/invoices/simplified/sign | python3 -m json.tool
```

Spring Boot runs without Postgres too: by default it uses an embedded H2 file in `springboot/data/`.

| Setting | Spring Boot | Go / Node |
|---|---|---|
| port | `PORT` | `PORT` |
| database | `ZATCA_DB_URL` (JDBC), `ZATCA_DB_USER`, `ZATCA_DB_PASSWORD` | `ZATCA_PG_URL` |
| pool size | `ZATCA_DB_POOL` | `ZATCA_DB_POOL` (Node: per worker) |
| device ids (EGS units) | `ZATCA_DEVICE_IDS=egs-1,egs-2` | same |
| auto pool (used when a request has no `deviceId`) | `ZATCA_AUTO_POOL=egs-1,egs-2` (default: all devices) | same |
| certificate / key | `ZATCA_DEVICE_CERT` / `ZATCA_DEVICE_KEY` (Spring resource, e.g. `file:/…`) | `ZATCA_DEVICE_CERT_PATH` / `ZATCA_DEVICE_KEY_PATH` |
| fixed signing time (tests only) | `ZATCA_FIXED_SIGNING_TIME` | same |
| worker processes | – | `ZATCA_WORKERS` (Node only, default = CPU count) |

Spring Boot can also give each device its own CSID under `zatca.devices.<id>.certificate/private-key`.

**`deviceId` is optional.** Without it, the service picks the least recently used free device from the auto
pool (`SELECT … FOR UPDATE SKIP LOCKED`, safe across several instances). The response says which device
signed the invoice. Name a device explicitly only when an invoice must come from a specific EGS unit
(e.g. a particular branch).

## Test

```bash
(cd springboot && mvn test)                 # API + independent Santuario/BouncyCastle verification
(cd go && go test ./...)                    # reproduces spec/golden byte-for-byte
(cd nodejs && npm test)                     # reproduces spec/golden byte-for-byte
python3 spec/conformance.py --url http://localhost:18082 [--xsd UBL-2.1/xsd/maindoc/UBL-Invoice-2.1.xsd]
python3 bench/benchmark.py                  # full comparison -> bench/results/*.json
```

## Before production: still open

1. **Validate against ZATCA's own tools.** That means `fatoora -validate` from the ZATCA SDK and the
   compliance-check API during CSID onboarding. Here the output was checked against the UBL 2.1 XSD, an
   independent C14N and signature verifier, and the hash/signature rules the spec describes. ZATCA's
   Schematron business rules (BR-KSA-*) and the SDK's exact *signed-properties* hashing were **not** run.
   The signed-properties layout follows the SDK template as widely used by working integrations, but
   ZATCA forum threads show this is the step implementations most often get wrong.
2. **Keys:** `keys/dev` is a self-made DEV CA. In production every EGS unit has its own CSID from ZATCA,
   and private keys should come from an HSM or vault, not files.
3. **Scope** (`spec/API.md`): simplified invoices, credit notes and debit notes. SAR only; categories
   S/Z/E/O; no document- or line-level allowances or charges; no prepayments. Add these when they are needed.
4. **Rust:** the comparison is ready for it (`bench/start.sh` already knows `rust`), but no toolchain was
   installed on this machine.

## Inspecting a real QR code

`python3 tools/qr_inspect.py <receipt.jpg>` decodes a ZATCA QR from an image (offline, OpenCV), lists the
9 fields and checks their format. It also verifies the tag 7 signature with the tag 8 key. Add
`--cert device.pem` to check tags 8 and 9 against the device's CSID certificate, and `--xml invoice.xml` to
check tags 1–6 against the signed XML, including recomputing the invoice hash.
To prove our encoder rebuilds a scanned payload byte for byte:
`ZATCA_QR_SAMPLE=payload.txt go test -run TestQRMatchesRealDeviceSample ./internal/zatca` (in `go/`).
Real receipts contain personal data, so keep them in `sample/`, which is git-ignored.

## Validating a signed invoice

`python3 tools/verify_invoice.py invoice.xml` (or `jq -r .signedXml response.json | python3 tools/verify_invoice.py --base64 -`)
recomputes everything offline from the XML alone: document type, amounts, invoice hash, signature,
SignedProperties and certificate digests, the QR against the XML, and the chain fields. Options:
- `--trust ca.pem` checks who issued the certificate.
- `--previous prev.xml` checks the ICV/PIH link to the previous invoice.
- `--xsd UBL-Invoice-2.1.xsd` validates against the UBL 2.1 schema.

`python3 tools/qr_render.py '<qrCode>' -o qr.png` renders an API `qrCode` as a scannable PNG; add `--terminal`
to draw it in the terminal.
ZATCA's SDK (`fatoora -validate`) remains the final check, because it also runs the BR-KSA business rules.

## Containers

### Docker Compose (Postgres + all three services)

```bash
docker compose up -d --build     # podman: podman compose up -d --build (needs `systemctl --user start podman.socket`)
docker compose ps                # all four should become "healthy"
docker compose down -v           # stop and delete the database volume
```

| service | URL | database |
|---|---|---|
| springboot | http://localhost:18081 | `zatca_springboot` |
| go | http://localhost:18082 | `zatca_go` |
| nodejs | http://localhost:18083 | `zatca_nodejs` |
| postgres | `localhost:55433` (user/password `zatca`) | created by `compose/init-databases.sql` |

The ports match `postman/environments`, so the Postman collection runs against the stack unchanged. Each service
has its own database, so the ICV/PIH chains of the three implementations never mix. Devices `egs-1`..`egs-8`
share the dev certificate in `keys/dev`, which is mounted read-only at `/keys`.

### Single container

Each service has a multi-stage `Dockerfile` with an Alpine runtime image (`alpine:3.25` for Go,
`eclipse-temurin:21-jre-alpine`, `node:24-alpine`). The images run as a non-root user; mount the keys at `/keys`:

```bash
podman build -t zatca-signer-go:1.0.0 go        # also: springboot, nodejs
podman run --rm --network host -v ./keys/dev:/keys:ro --userns=keep-id --user "$(id -u):$(id -g)" \
  -e PORT=8080 -e ZATCA_PG_URL=postgres://zatca:zatca@localhost:55432/zatca zatca-signer-go:1.0.0
```

`--userns=keep-id` is needed only because the dev key file is mode 600 and owned by you. Spring Boot reads
`ZATCA_DB_URL`/`ZATCA_DB_USER`/`ZATCA_DB_PASSWORD` instead of `ZATCA_PG_URL`. `bench/container_benchmark.py`
compares CPU and memory under equal container limits: see `bench/RESULTS.md`.
