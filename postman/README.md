# Running the API with Postman

## 1. Start PostgreSQL (once)

```bash
podman run -d --name zatca-pg -p 55432:5432 -e POSTGRES_USER=zatca -e POSTGRES_PASSWORD=zatca \
  docker.io/library/postgres:16-alpine -c max_connections=300
# later: podman start zatca-pg
```

## 2. Start one implementation

All commands run from the repository root. Each one builds the service and starts it with four devices
(`egs-1` … `egs-4`) using the DEV certificate in `keys/dev`.

| Implementation | Build (once) | Start | Postman environment |
|---|---|---|---|
| Spring Boot | `(cd springboot && mvn -DskipTests package)` | `ZATCA_DEVICE_IDS=egs-1,egs-2,egs-3,egs-4 bench/start.sh springboot 18081` | `ZATCA – Spring Boot (localhost:18081)` |
| Go | `(cd go && go build -o bin/zatca-signer ./cmd/zatca-signer)` | `ZATCA_DEVICE_IDS=egs-1,egs-2,egs-3,egs-4 bench/start.sh go 18082` | `ZATCA – Go (localhost:18082)` |
| Node.js 24 | `(cd nodejs && npm ci)` | `ZATCA_DEVICE_IDS=egs-1,egs-2,egs-3,egs-4 bench/start.sh nodejs 18083` | `ZATCA – Node.js (localhost:18083)` |

`bench/start.sh` creates a **fresh database** each time (ICV starts at 1 again). Stop with
`bench/stop.sh springboot` (or `go`, `nodejs`). Logs are in `bench/.logs/<impl>.log`.

Spring Boot also runs without Postgres, using an embedded H2 database on port 8080:
`cd springboot && java -jar target/zatca-signing-service-1.0.0.jar`, then use the
`ZATCA – Default port 8080` environment.

## 3. Import into Postman

1. **Import** → select `postman/ZATCA-Signing-API.postman_collection.json` and the files in `postman/environments/`.
2. Choose the environment that matches the service you started (top-right environment selector).
3. Send **Health check**, then the **Sign** requests.
   Open the **Visualize** tab of a sign response to see the decoded QR fields and the signed XML.
4. To run everything: **Run collection** (Collection Runner). Keep the default order, because the
   *Retrieve & idempotency* requests reuse the invoice signed by *Simplified invoice — explicit device*.

| Folder | Requests |
|---|---|
| Health check | `GET /healthz` |
| Sign | auto device (no `deviceId`), explicit device `egs-1`, mixed VAT (S/Z/E), credit note |
| Retrieve & idempotency | get by UUID, replay the same request (200, same ICV), same UUID with a different body (409) |
| Errors | validation (400), unknown device (404), totals mismatch (422), unknown invoice (404) |

Every sign request generates a new UUID in its pre-request script. Each invoice needs its own UUID,
because sending the same UUID again returns the stored invoice instead of signing a new one.

## Command line (newman)

```bash
npx newman run postman/ZATCA-Signing-API.postman_collection.json \
  -e postman/environments/go.postman_environment.json
```

All 12 requests and 40 assertions pass against all three implementations.

## curl equivalent

```bash
curl -s -H 'Content-Type: application/json' \
  --data-binary @spec/samples/invoice-basic.json \
  localhost:18082/v1/invoices/simplified/sign | python3 -m json.tool
```

## Regenerating the collection

The request bodies come from `spec/samples/`. After changing a sample, run `python3 postman/generate.py`.
