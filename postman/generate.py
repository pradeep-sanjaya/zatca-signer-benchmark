"""Generates postman/ZATCA-Signing-API.postman_collection.json and environments from spec/samples."""
import json
import pathlib
import sys

ROOT = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "postman"
SAMPLES = ROOT / "spec/samples"


def sample(name, uuid_var="invoiceUuid", **overrides):
    d = json.loads((SAMPLES / name).read_text())
    d["uuid"] = "{{" + uuid_var + "}}"
    for k, v in overrides.items():
        if v is None:
            d.pop(k, None)
        else:
            d[k] = v
    return json.dumps(d, ensure_ascii=False, indent=2)


NEW_UUID = [
    "// Every new invoice needs its own UUID (the API is idempotent per UUID).",
    "pm.collectionVariables.set('invoiceUuid', pm.variables.replaceIn('{{$guid}}'));",
]

# Shared test script for successful sign responses: checks, saves variables, decodes the QR, visualises.
SIGN_TESTS = r"""
pm.test('status is 201 Created (or 200 for a replay)', () => pm.expect(pm.response.code).to.be.oneOf([200, 201]));
const r = pm.response.json();
pm.test('response has hash, QR and signed XML', () => {
  pm.expect(r.invoiceHash).to.be.a('string').and.not.empty;
  pm.expect(r.qrCode).to.be.a('string').and.not.empty;
  pm.expect(r.signedXml).to.be.a('string').and.not.empty;
});
pm.collectionVariables.set('lastUuid', r.uuid);
pm.collectionVariables.set('lastDeviceId', r.deviceId);
pm.collectionVariables.set('lastIcv', String(r.icv));
pm.collectionVariables.set('lastInvoiceHash', r.invoiceHash);

// Decode the QR TLV (tag, length, value) so you can see what the QR code contains.
// atob gives a byte string; this turns UTF-8 bytes into text (the Postman sandbox has no TextDecoder)
const utf8 = s => decodeURIComponent(escape(s));
const bin = atob(r.qrCode);
const bytes = Uint8Array.from(bin, c => c.charCodeAt(0));
const names = {1: 'Seller name', 2: 'VAT number', 3: 'Timestamp', 4: 'Total incl. VAT', 5: 'VAT total',
  6: 'Invoice hash', 7: 'ECDSA signature', 8: 'Public key (DER)', 9: 'CA signature (DER)'};
const rows = [];
for (let p = 0; p < bytes.length; ) {
  const tag = bytes[p], len = bytes[p + 1], v = bytes.slice(p + 2, p + 2 + len);
  const value = tag <= 7 ? utf8(bin.substr(p + 2, len)) : `${len} bytes`;
  rows.push({ tag, name: names[tag], value });
  p += 2 + len;
}
pm.test('QR contains tags 1..9', () => pm.expect(rows.map(x => x.tag)).to.eql([1, 2, 3, 4, 5, 6, 7, 8, 9]));
pm.test('QR tag 6 equals invoiceHash', () => pm.expect(rows[5].value).to.eql(r.invoiceHash));

const xml = utf8(atob(r.signedXml));
const esc = s => String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;');
pm.visualizer.set(`
<style>body{font-family:sans-serif;font-size:13px} td,th{border:1px solid #ccc;padding:4px 8px;text-align:left;vertical-align:top}
table{border-collapse:collapse;margin-bottom:16px} pre{white-space:pre-wrap;word-break:break-all;font-size:11px;background:#f6f6f6;padding:8px}</style>
<h3>Signed invoice</h3>
<table>
<tr><th>UUID</th><td>{{uuid}}</td></tr><tr><th>Device</th><td>{{deviceId}}</td></tr><tr><th>ICV</th><td>{{icv}}</td></tr>
<tr><th>Invoice hash</th><td>{{invoiceHash}}</td></tr><tr><th>Previous invoice hash</th><td>{{previousInvoiceHash}}</td></tr>
<tr><th>Signing time</th><td>{{signingTime}}</td></tr>
<tr><th>Totals</th><td>excl. {{totals.taxExclusive}} + VAT {{totals.vatTotal}} = {{totals.taxInclusive}} SAR</td></tr>
</table>
<h3>QR code contents</h3>
<table><tr><th>Tag</th><th>Field</th><th>Value</th></tr>{{#each qr}}<tr><td>{{tag}}</td><td>{{name}}</td><td>{{value}}</td></tr>{{/each}}</table>
<h3>Signed XML</h3><pre>{{{xml}}}</pre>`, { ...r, qr: rows, xml: esc(xml) });
""".strip().splitlines()


def problem_tests(status, fields=None):
    lines = [
        f"pm.test('status is {status}', () => pm.response.to.have.status({status}));",
        "pm.test('problem+json body', () => pm.expect(pm.response.headers.get('Content-Type')).to.include('application/problem+json'));",
    ]
    if fields is not None:
        lines.append(f"pm.test('error fields', () => pm.expect(pm.response.json().errors.map(e => e.field).sort()).to.eql({json.dumps(sorted(fields))}));")
    return lines


def req(name, method, path, desc, body=None, pre=None, tests=None):
    item = {
        "name": name,
        "request": {
            "method": method,
            "header": [{"key": "Content-Type", "value": "application/json"}] if body else [],
            "url": {"raw": "{{baseUrl}}" + path, "host": ["{{baseUrl}}"], "path": [p for p in path.split("/") if p]},
            "description": desc,
        },
        "event": [],
    }
    if body:
        item["request"]["body"] = {"mode": "raw", "raw": body, "options": {"raw": {"language": "json"}}}
    if pre:
        item["event"].append({"listen": "prerequest", "script": {"type": "text/javascript", "exec": pre}})
    if tests:
        item["event"].append({"listen": "test", "script": {"type": "text/javascript", "exec": tests}})
    return item


SIGN = "/v1/invoices/simplified/sign"
basic_explicit = sample("invoice-basic.json", uuid_var="replayUuid")
basic_auto = sample("invoice-basic.json", deviceId=None)

collection = {
    "info": {
        "name": "ZATCA Simplified Invoice Signing API",
        "_postman_id": "5d0c5b7e-2f7a-4c55-9a0e-6f1f3f9a1c01",
        "description": (
            "Signs ZATCA Phase 2 simplified invoices: UBL 2.1 XML, invoice hash, XAdES ECDSA signature, "
            "ICV/PIH chain and QR code. Contract: spec/API.md.\n\n"
            "1. Start a service (see postman/README.md).\n"
            "2. Select the matching environment (Spring Boot / Go / Node.js), or set `baseUrl`.\n"
            "3. Send requests one by one, or run the whole collection with the Collection Runner (order matters: "
            "the *Retrieve & idempotency* requests reuse the invoice signed just before them).\n\n"
            "Sign requests show a decoded view (QR fields, signed XML) in the response's **Visualize** tab."
        ),
        "schema": "https://schema.getpostman.com/json/collection/v2.1.0/collection.json",
    },
    "variable": [
        {"key": "baseUrl", "value": "http://localhost:8080"},
        {"key": "invoiceUuid", "value": ""},
    {"key": "replayUuid", "value": ""},
    {"key": "replayIcv", "value": ""},
        {"key": "lastUuid", "value": ""},
        {"key": "lastDeviceId", "value": ""},
        {"key": "lastIcv", "value": ""},
        {"key": "lastInvoiceHash", "value": ""},
    ],
    "item": [
        req("Health check", "GET", "/healthz", "Returns `{\"status\":\"UP\"}` when the service is running.",
            tests=["pm.test('UP', () => pm.expect(pm.response.json().status).to.eql('UP'));"]),
        {
            "name": "Sign",
            "description": "Each request generates a fresh `invoiceUuid` in its pre-request script.",
            "item": [
                req("Simplified invoice — auto device", "POST", SIGN,
                    "No `deviceId`: the service picks a free device from its pool. The response's `deviceId` shows which one.",
                    basic_auto, NEW_UUID, SIGN_TESTS + ["pm.test('a device was assigned', () => pm.expect(r.deviceId).to.be.a('string').and.not.empty);"]),
                req("Simplified invoice — explicit device", "POST", SIGN,
                    "Signs on device `egs-1`. The *Retrieve & idempotency* requests below reuse this invoice's UUID.",
                    basic_explicit,
                    ["// This invoice's UUID is kept in replayUuid for the Retrieve & idempotency requests.",
                     "pm.collectionVariables.set('replayUuid', pm.variables.replaceIn('{{$guid}}'));"],
                    SIGN_TESTS + ["pm.collectionVariables.set('replayIcv', String(r.icv));",
                                  "pm.test('signed on egs-1', () => pm.expect(r.deviceId).to.eql('egs-1'));",
                                                             "pm.test('totals', () => pm.expect(r.totals.taxInclusive).to.eql('115.00'));"]),
                req("Mixed VAT invoice (S, Z, E lines)", "POST", SIGN,
                    "Standard-rated, zero-rated and exempt lines with exemption reasons, rounding, escaping (`<`, `&`, CR/LF) and Arabic/emoji text.",
                    sample("invoice-mixed-vat.json"), NEW_UUID, SIGN_TESTS + ["pm.test('VAT total', () => pm.expect(r.totals.vatTotal).to.eql('7.02'));"]),
                req("Credit note", "POST", SIGN,
                    "Credit note (type 381): needs `billingReference.invoiceNumber` and `noteReason`.",
                    sample("credit-note.json"), NEW_UUID, SIGN_TESTS),
            ],
        },
        {
            "name": "Retrieve & idempotency",
            "description": "Run *Sign → Simplified invoice — explicit device* first.",
            "item": [
                req("Get invoice by UUID", "GET", "/v1/invoices/{{replayUuid}}",
                    "Returns the stored signed invoice (same body as the sign response).",
                    tests=SIGN_TESTS + ["pm.test('200', () => pm.response.to.have.status(200));"]),
                req("Replay the same request (idempotent)", "POST", SIGN,
                    "Same UUID and identical body as *Simplified invoice — explicit device*: returns **200** with the stored result. No new ICV is consumed.",
                    basic_explicit, None,
                    ["pm.test('200 replay', () => pm.response.to.have.status(200));",
                     "pm.test('same ICV as the original', () => pm.expect(String(pm.response.json().icv)).to.eql(pm.collectionVariables.get('replayIcv')));"]),
                req("Same UUID, different body → 409", "POST", SIGN,
                    "Reusing a UUID for a different invoice is rejected.",
                    sample("invoice-basic.json", uuid_var="replayUuid", invoiceNumber="SME-DIFFERENT"), None, problem_tests(409)),
            ],
        },
        {
            "name": "Errors",
            "item": [
                req("Validation errors → 400", "POST", SIGN, "Every invalid field is listed in `errors[]`.",
                    json.dumps({**json.loads(sample("invoice-basic.json")), "issueDate": "2026-02-30",
                                "seller": {**json.loads(sample("invoice-basic.json"))["seller"], "vatNumber": "123"},
                                "lines": [{"name": "Item A", "quantity": "-1", "unitPrice": "50.00", "vatCategory": "S", "vatRate": "5"}]},
                               ensure_ascii=False, indent=2),
                    NEW_UUID, problem_tests(400, ["issueDate", "seller.vatNumber", "lines[0].quantity", "lines[0].vatRate"])),
                req("Unknown device → 404", "POST", SIGN, "`deviceId` that the service doesn't have.",
                    sample("invoice-basic.json", deviceId="no-such-device"), NEW_UUID, problem_tests(404)),
                req("Totals mismatch → 422", "POST", SIGN,
                    "`expectedTotals` lets the caller assert its own totals; a difference is rejected.",
                    sample("invoice-basic.json", expectedTotals={"taxExclusive": "100.00", "vatTotal": "15.01", "taxInclusive": "115.01"}),
                    NEW_UUID, problem_tests(422, ["expectedTotals.taxInclusive", "expectedTotals.vatTotal"])),
                req("Unknown invoice → 404", "GET", "/v1/invoices/00000000-0000-4000-8000-000000000000",
                    "No invoice with this UUID.", tests=problem_tests(404)),
            ],
        },
    ],
}

OUT.mkdir(exist_ok=True)
(OUT / "environments").mkdir(exist_ok=True)
(OUT / "ZATCA-Signing-API.postman_collection.json").write_text(json.dumps(collection, ensure_ascii=False, indent=2) + "\n")
for key, name, port in [("springboot", "Spring Boot", 18081), ("go", "Go", 18082), ("nodejs", "Node.js", 18083),
                        ("default", "Default port 8080", 8080)]:
    env = {"name": f"ZATCA – {name} (localhost:{port})", "values": [
        {"key": "baseUrl", "value": f"http://localhost:{port}", "type": "default", "enabled": True}],
        "_postman_variable_scope": "environment"}
    (OUT / "environments" / f"{key}.postman_environment.json").write_text(json.dumps(env, ensure_ascii=False, indent=2) + "\n")
print("written to", OUT)
