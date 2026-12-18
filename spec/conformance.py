#!/usr/bin/env python3
"""
Language-independent conformance check for any implementation of spec/API.md.

Re-derives every cryptographic value from the returned XML with lxml + cryptography (no code shared
with any implementation), checks the HTTP contract, and optionally validates against the UBL 2.1 XSD.

  python3 spec/conformance.py --url http://localhost:8080 [--xsd path/to/UBL-Invoice-2.1.xsd] [--save out/dir]
                              [--pool-size N]   # N = devices configured on the server (auto-pool check)
  python3 spec/conformance.py --compare out/springboot out/go     # byte-for-byte comparison

Exit code 0 = all checks passed.
"""
import argparse
import base64
import copy
import hashlib
import json
import pathlib
import sys
import urllib.error
import urllib.request
import uuid as uuidlib

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import Prehashed
from lxml import etree

NS = {
    "inv": "urn:oasis:names:specification:ubl:schema:xsd:Invoice-2",
    "cac": "urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2",
    "cbc": "urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2",
    "ext": "urn:oasis:names:specification:ubl:schema:xsd:CommonExtensionComponents-2",
    "ds": "http://www.w3.org/2000/09/xmldsig#",
    "xades": "http://uri.etsi.org/01903/v1.3.2#",
}
GENESIS = "NWZlY2ViNjZmZmM4NmYzOGQ5NTI3ODZjNmQ2OTZjNzljMmRiYzIzOWRkNGU5MWI0NjcyOWQ3M2EyN2ZiNTdlOQ=="
SAMPLES = pathlib.Path(__file__).parent / "samples"
ORDER = ["invoice-basic.json", "invoice-mixed-vat.json", "credit-note.json"]

failures = []


def check(cond, msg):
    if not cond:
        failures.append(msg)
        print("  FAIL", msg)
    return cond


def http(url, method="GET", body=None):
    req = urllib.request.Request(url, data=body, method=method,
                                 headers={"Content-Type": "application/json"} if body is not None else {})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status, r.headers.get("Content-Type", ""), json.loads(r.read() or b"null")
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            data = json.loads(raw)
        except ValueError:
            data = raw.decode(errors="replace")
        return e.code, e.headers.get("Content-Type", ""), data


def b64hex_sha256(data: bytes) -> str:
    return base64.b64encode(hashlib.sha256(data).hexdigest().encode()).decode()


def verify_xml(xml_bytes: bytes, resp: dict, schema):
    doc = etree.fromstring(xml_bytes)

    # 1. invoice hash: remove UBLExtensions, cac:Signature, QR reference -> C14N -> SHA-256 -> base64
    view = copy.deepcopy(doc)
    for xp in ("//ext:UBLExtensions", "//cac:Signature", "//cac:AdditionalDocumentReference[cbc:ID='QR']"):
        for el in view.xpath(xp, namespaces=NS):
            el.getparent().remove(el)
    c14n = etree.tostring(view, method="c14n", exclusive=False, with_comments=False)
    digest = hashlib.sha256(c14n).digest()
    invoice_hash = base64.b64encode(digest).decode()
    check(resp["invoiceHash"] == invoice_hash, "invoiceHash equals independently computed C14N hash")
    digests = doc.xpath("//ds:DigestValue", namespaces=NS)
    check(digests[0].text == invoice_hash, "ds:Reference[invoiceSignedData] DigestValue == invoice hash")

    # 2. signature: ECDSA secp256k1 over SHA-256(invoice hash bytes), low-S
    cert_b64 = doc.xpath("//ds:X509Certificate", namespaces=NS)[0].text
    cert = x509.load_der_x509_certificate(base64.b64decode(cert_b64))
    sig_b64 = doc.xpath("//ds:SignatureValue", namespaces=NS)[0].text
    sig = base64.b64decode(sig_b64)
    try:
        cert.public_key().verify(sig, hashlib.sha256(digest).digest(), ec.ECDSA(Prehashed(hashes.SHA256())))
        check(True, "")
    except Exception as e:  # noqa: BLE001
        check(False, f"ECDSA signature verifies ({e})")
    from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
    _, s = decode_dss_signature(sig)
    n = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141
    check(s <= n // 2, "signature is low-S")

    # 3. signed properties & certificate digests (ZATCA: base64 of hex)
    text = xml_bytes.decode("utf-8")
    start = text.index("<xades:SignedProperties")
    end = text.index("</xades:SignedProperties>") + len("</xades:SignedProperties>")
    check(digests[1].text == b64hex_sha256(text[start:end].encode()), "SignedProperties digest")
    check(digests[2].text == b64hex_sha256(cert_b64.encode()), "CertDigest")
    serial = doc.xpath("//ds:X509SerialNumber", namespaces=NS)[0].text
    check(serial == str(cert.serial_number), "X509SerialNumber is the decimal certificate serial")
    issuer = doc.xpath("//ds:X509IssuerName", namespaces=NS)[0].text
    check(issuer == cert.issuer.rfc4514_string().replace(",", ", "), f"X509IssuerName ({issuer})")
    check(doc.xpath("string(//xades:SigningTime)", namespaces=NS) == resp["signingTime"], "SigningTime matches response")

    # 4. QR TLV
    qr_b64 = doc.xpath("//cac:AdditionalDocumentReference[cbc:ID='QR']//cbc:EmbeddedDocumentBinaryObject",
                       namespaces=NS)[0].text
    check(qr_b64 == resp["qrCode"], "qrCode in response == QR in XML")
    raw, tags, p = base64.b64decode(qr_b64), {}, 0
    while p < len(raw):
        tags[raw[p]] = raw[p + 2: p + 2 + raw[p + 1]]
        p += 2 + raw[p + 1]
    check(list(tags) == list(range(1, 10)), "QR has tags 1..9 in order")
    g = lambda xp: doc.xpath(f"string({xp})", namespaces=NS)  # noqa: E731
    check(tags[1].decode() == g("//cac:AccountingSupplierParty//cbc:RegistrationName"), "QR tag 1 seller name")
    check(tags[2].decode() == g("//cac:AccountingSupplierParty//cbc:CompanyID"), "QR tag 2 VAT number")
    check(tags[3].decode() == g("/inv:Invoice/cbc:IssueDate") + "T" + g("/inv:Invoice/cbc:IssueTime"), "QR tag 3")
    check(tags[4].decode() == g("//cbc:TaxInclusiveAmount") == resp["totals"]["taxInclusive"], "QR tag 4 total")
    check(tags[5].decode() == g("/inv:Invoice/cac:TaxTotal[1]/cbc:TaxAmount") == resp["totals"]["vatTotal"], "QR tag 5")
    check(tags[6].decode() == invoice_hash, "QR tag 6 invoice hash")
    check(tags[7].decode() == sig_b64, "QR tag 7 signature")
    pub = cert.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    check(tags[8] == pub, "QR tag 8 public key DER")
    check(tags[9] == cert.signature, "QR tag 9 certificate signature")

    # 5. chain fields in XML
    check(g("//cac:AdditionalDocumentReference[cbc:ID='ICV']/cbc:UUID") == str(resp["icv"]), "ICV in XML")
    check(g("//cac:AdditionalDocumentReference[cbc:ID='PIH']//cbc:EmbeddedDocumentBinaryObject")
          == resp["previousInvoiceHash"], "PIH in XML")

    # 6. UBL 2.1 schema
    if schema is not None:
        ok = schema.validate(doc)
        check(ok, "UBL 2.1 XSD: " + ("" if ok else str(schema.error_log.last_error)))
    return invoice_hash


def run(url, schema, save, pool_size):
    save_dir = pathlib.Path(save) if save else None
    if save_dir:
        save_dir.mkdir(parents=True, exist_ok=True)

    status, _, health = http(url + "/healthz")
    check(status == 200 and health == {"status": "UP"}, "GET /healthz")

    chain = {}
    for name in ORDER:
        body = (SAMPLES / name).read_bytes()
        status, ctype, resp = http(url + "/v1/invoices/simplified/sign", "POST", body)
        print(f"{name}: {status} icv={resp.get('icv') if isinstance(resp, dict) else resp}")
        if not check(status == 201, f"{name}: 201 Created (got {status}: {resp})"):
            continue
        check(ctype.startswith("application/json"), f"{name}: JSON content type")
        xml = base64.b64decode(resp["signedXml"])
        check(xml.startswith(b'<?xml version="1.0" encoding="UTF-8"?>\n<Invoice '), f"{name}: XML declaration")
        h = verify_xml(xml, resp, schema)
        chain[(resp["deviceId"], resp["icv"])] = (resp["previousInvoiceHash"], h)
        if save_dir:
            (save_dir / name.replace(".json", ".xml")).write_bytes(xml)
            stable = {k: v for k, v in resp.items()}
            (save_dir / name).write_text(json.dumps(stable, ensure_ascii=False, indent=2, sort_keys=True))

        # replay -> 200, identical
        status2, _, resp2 = http(url + "/v1/invoices/simplified/sign", "POST", body)
        check(status2 == 200 and resp2 == resp, f"{name}: replay returns 200 + identical body")
        status3, _, resp3 = http(url + "/v1/invoices/" + resp["uuid"].upper())
        check(status3 == 200 and resp3 == resp, f"{name}: GET by uuid")

    # concurrent signing: 60 on the explicit device, then 60 through the auto pool (no deviceId);
    # every device's chain must stay unbroken
    from concurrent.futures import ThreadPoolExecutor
    basic_tmpl = json.loads((SAMPLES / "invoice-basic.json").read_text())

    def one(auto):
        d = dict(basic_tmpl, uuid=str(uuidlib.uuid4()))
        if auto:
            d.pop("deviceId")
        return http(url + "/v1/invoices/simplified/sign", "POST", json.dumps(d, ensure_ascii=False).encode())
    for auto in (False, True):
        label = "auto pool" if auto else "explicit device"
        with ThreadPoolExecutor(16) as pool:
            results = list(pool.map(one, [auto] * 60))
        check(all(s == 201 for s, _, _ in results), f"60 concurrent requests ({label}) all 201")
        used = {}
        for s, _, r in results:
            if s == 201:
                chain[(r["deviceId"], r["icv"])] = (r["previousInvoiceHash"], r["invoiceHash"])
                used[r["deviceId"]] = used.get(r["deviceId"], 0) + 1
        print(f"concurrent ({label}): {sum(s == 201 for s, _, _ in results)}/60 signed, per device {dict(sorted(used.items()))}")
        if auto:
            check(len(used) >= min(pool_size, 2), f"auto pool used {len(used)} device(s), expected at least {min(pool_size, 2)}")

    for device in sorted({d for d, _ in chain}):
        icvs = sorted(i for d, i in chain if d == device)
        check(icvs == list(range(icvs[0], icvs[0] + len(icvs))), f"{device}: ICVs contiguous (no gaps, no duplicates)")
        for a, b in zip(icvs, icvs[1:]):
            check(chain[(device, b)][0] == chain[(device, a)][1], f"{device}: chain link {a}->{b}")
        if icvs[0] == 1:
            check(chain[(device, 1)][0] == GENESIS, f"{device}: first PIH is the genesis value")

    # auto pool replay keeps the device and ICV
    d = dict(basic_tmpl, uuid=str(uuidlib.uuid4()))
    d.pop("deviceId")
    body = json.dumps(d).encode()
    s1, _, r1 = http(url + "/v1/invoices/simplified/sign", "POST", body)
    s2, _, r2 = http(url + "/v1/invoices/simplified/sign", "POST", body)
    check(s1 == 201 and s2 == 200 and r1 == r2, "auto pool: replay returns the same device and ICV")

    # error contract
    basic = json.loads((SAMPLES / "invoice-basic.json").read_text())

    def mutate(fn):
        d = copy.deepcopy(basic)
        d["uuid"] = str(uuidlib.uuid4())
        fn(d)
        return json.dumps(d, ensure_ascii=False).encode()

    def expect(name, body, code, fields=None):
        status, ctype, resp = http(url + "/v1/invoices/simplified/sign", "POST", body)
        ok = check(status == code, f"{name}: status {code} (got {status}: {resp})")
        if ok and code >= 400:
            check(ctype.startswith("application/problem+json"), f"{name}: problem+json content type ({ctype})")
            check(resp.get("status") == code, f"{name}: problem.status")
        if ok and fields is not None:
            got = sorted(e["field"] for e in resp.get("errors", []))
            check(got == sorted(fields), f"{name}: error fields {sorted(fields)} (got {got})")

    def bad(d):
        d["uuid"] = "not-a-uuid"
        d["issueDate"] = "2026-02-30"
        d["seller"]["vatNumber"] = "123"
        d["seller"]["address"]["postalZone"] = "12"
        d["lines"][0]["quantity"] = "-1"
        d["lines"][0]["vatRate"] = "5"
    expect("validation", mutate(bad), 400,
           ["uuid", "issueDate", "seller.vatNumber", "seller.address.postalZone", "lines[0].quantity", "lines[0].vatRate"])
    expect("unknown device", mutate(lambda d: d.update(deviceId="nope")), 404)
    expect("totals mismatch", mutate(lambda d: d["expectedTotals"].update(vatTotal="15.01")), 422,
           ["expectedTotals.vatTotal"])
    expect("malformed json", b"{not json", 400)
    expect("numeric amount", mutate(lambda d: d["lines"][0].update(quantity=2)), 400)
    expect("note without reference", mutate(lambda d: d.update(documentType="CREDIT_NOTE")), 400,
           ["billingReference.invoiceNumber", "noteReason"])
    expect("exempt line without reason", mutate(lambda d: d["lines"][0].update(vatCategory="Z", vatRate="0")), 400,
           ["lines[0].exemptionReasonCode", "lines[0].exemptionReason"])
    expect("seller name too long", mutate(lambda d: d["seller"].update(name="ش" * 128)), 400, ["seller.name"])
    expect("no lines", mutate(lambda d: d.update(lines=[])), 400, ["lines"])
    expect("blank deviceId", mutate(lambda d: d.update(deviceId=" ")), 400, ["deviceId"])
    expect("uuid conflict", json.dumps({**basic, "invoiceNumber": "DIFFERENT"}).encode(), 409)
    status, _, _ = http(url + "/v1/invoices/" + str(uuidlib.uuid4()))
    check(status == 404, "GET unknown uuid -> 404")


def compare(dirs):
    base = pathlib.Path(dirs[0])
    for other in map(pathlib.Path, dirs[1:]):
        for f in sorted(base.iterdir()):
            o = other / f.name
            same = o.exists() and o.read_bytes() == f.read_bytes()
            check(same, f"{other.name}/{f.name} byte-identical to {base.name}/{f.name}")
            print(f"  {'same' if same else 'DIFF'}  {other.name}/{f.name}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url")
    ap.add_argument("--xsd")
    ap.add_argument("--save")
    ap.add_argument("--pool-size", type=int, default=1, help="number of devices the server has configured")
    ap.add_argument("--compare", nargs="+")
    a = ap.parse_args()
    if a.compare:
        compare(a.compare)
    else:
        schema = etree.XMLSchema(etree.parse(a.xsd)) if a.xsd else None
        run(a.url.rstrip("/"), schema, a.save, a.pool_size)
    print(f"\n{'PASS' if not failures else f'FAILED ({len(failures)})'}")
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
