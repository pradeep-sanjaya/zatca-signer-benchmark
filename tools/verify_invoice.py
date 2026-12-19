#!/usr/bin/env python3
"""
Validate a signed ZATCA simplified invoice (UBL 2.1 XML) offline, the way the reporting API checks it.

  python3 tools/verify_invoice.py invoice.xml
  jq -r .signedXml response.json | python3 tools/verify_invoice.py --base64 -
  python3 tools/verify_invoice.py invoice.xml --previous previous-invoice.xml   # check the ICV/PIH chain link
  python3 tools/verify_invoice.py invoice.xml --trust keys/dev/ca-cert.pem      # check who issued the certificate
  python3 tools/verify_invoice.py invoice.xml --xsd UBL-Invoice-2.1.xsd

Everything is recomputed from the XML with lxml + cryptography; no code is shared with the services.
Exit code 0 = every check passed. This is not a substitute for the ZATCA SDK (`fatoora -validate`), which
also runs ZATCA's business rules (BR-KSA-*) and checks the certificate against ZATCA's CA.
"""
import argparse
import base64
import copy
import hashlib
import re
import sys
from decimal import ROUND_HALF_UP, Decimal

from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
from lxml import etree

NS = {
    "inv": "urn:oasis:names:specification:ubl:schema:xsd:Invoice-2",
    "cac": "urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2",
    "cbc": "urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2",
    "ext": "urn:oasis:names:specification:ubl:schema:xsd:CommonExtensionComponents-2",
    "ds": "http://www.w3.org/2000/09/xmldsig#",
    "xades": "http://uri.etsi.org/01903/v1.3.2#",
}
GENESIS_PIH = "NWZlY2ViNjZmZmM4NmYzOGQ5NTI3ODZjNmQ2OTZjNzljMmRiYzIzOWRkNGU5MWI0NjcyOWQ3M2EyN2ZiNTdlOQ=="
ICV_XP = "//cac:AdditionalDocumentReference[cbc:ID='ICV']/cbc:UUID"
SECP256K1_N = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141
fails = 0


def check(ok, msg):
    global fails
    fails += not ok
    print(f"  {'PASS' if ok else 'FAIL'}  {msg}")
    return ok


def section(title):
    print(f"\n{title}")


def invoice_hash(doc):
    """SHA-256 of the C14N 1.1 form without UBLExtensions, cac:Signature and the QR reference."""
    view = copy.deepcopy(doc)
    for xp in ("//ext:UBLExtensions", "//cac:Signature", "//cac:AdditionalDocumentReference[cbc:ID='QR']"):
        for el in view.xpath(xp, namespaces=NS):
            el.getparent().remove(el)
    return hashlib.sha256(etree.tostring(view, method="c14n")).digest()


def b64hex_sha256(data):
    return base64.b64encode(hashlib.sha256(data).hexdigest().encode()).decode()


def load(path, is_b64):
    raw = sys.stdin.buffer.read() if path == "-" else open(path, "rb").read()
    return base64.b64decode(raw.strip().strip(b'"')) if is_b64 else raw


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("xml", help="signed invoice XML file, or - for stdin")
    ap.add_argument("--base64", action="store_true", help="input is the API's base64 signedXml")
    ap.add_argument("--previous", help="the previous invoice of the same device (XML), to check ICV and PIH")
    ap.add_argument("--trust", help="CA certificate (PEM) that must have issued the signing certificate")
    ap.add_argument("--xsd", help="UBL-Invoice-2.1.xsd for schema validation")
    a = ap.parse_args()

    xml = load(a.xml, a.base64)
    doc = etree.fromstring(xml)
    text = xml.decode("utf-8")
    g = lambda xp: doc.xpath(f"string({xp})", namespaces=NS)  # noqa: E731
    D = lambda xp: Decimal(g(xp) or "0")  # noqa: E731

    section("Invoice")
    type_code = doc.find("cbc:InvoiceTypeCode", NS)
    kind = {"388": "invoice", "381": "credit note", "383": "debit note"}.get(type_code.text, type_code.text)
    print(f"  {g('/inv:Invoice/cbc:ID')}  {kind}  {g('/inv:Invoice/cbc:IssueDate')} {g('/inv:Invoice/cbc:IssueTime')}"
          f"  uuid {g('/inv:Invoice/cbc:UUID')}")
    print(f"  seller {g('//cac:AccountingSupplierParty//cbc:RegistrationName')}  VAT {g('//cac:AccountingSupplierParty//cbc:CompanyID')}")
    print(f"  total {g('//cbc:TaxInclusiveAmount')} {g('/inv:Invoice/cbc:DocumentCurrencyCode')}  VAT {g('/inv:Invoice/cac:TaxTotal[1]/cbc:TaxAmount')}"
          f"  ICV {g(ICV_XP)}")

    section("Document")
    check(g("/inv:Invoice/cbc:ProfileID") == "reporting:1.0", "ProfileID is reporting:1.0")
    check(type_code.get("name", "").startswith("02"), f"InvoiceTypeCode name {type_code.get('name')} = simplified (02…)")
    check(re.fullmatch(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", g("/inv:Invoice/cbc:UUID")) is not None, "UUID format")
    check(re.fullmatch(r"3\d{13}3", g("//cac:AccountingSupplierParty//cbc:CompanyID")) is not None, "seller VAT number: 15 digits, 3…3")
    if kind != "invoice":
        check(bool(g("//cac:BillingReference//cbc:ID")), "credit/debit note has a BillingReference")
        check(bool(g("//cac:PaymentMeans/cbc:InstructionNote")), "credit/debit note has a reason (InstructionNote)")

    section("Amounts")
    lines = doc.xpath("//cac:InvoiceLine", namespaces=NS)
    q2 = lambda d: d.quantize(Decimal("0.01"), ROUND_HALF_UP)  # noqa: E731
    line_sum = sum((Decimal(l.findtext("cbc:LineExtensionAmount", namespaces=NS)) for l in lines), Decimal(0))
    ok_lines = all(q2(Decimal(l.findtext("cbc:InvoicedQuantity", namespaces=NS)) * Decimal(l.findtext("cac:Price/cbc:PriceAmount", namespaces=NS)))
                   == Decimal(l.findtext("cbc:LineExtensionAmount", namespaces=NS)) for l in lines)
    check(ok_lines, f"{len(lines)} line(s): quantity x price = LineExtensionAmount")
    check(line_sum == D("//cac:LegalMonetaryTotal/cbc:LineExtensionAmount"), f"sum of lines = LineExtensionAmount ({line_sum})")
    subtotals = doc.xpath("/inv:Invoice/cac:TaxTotal/cac:TaxSubtotal", namespaces=NS)
    ok_vat = all(q2(Decimal(s.findtext("cbc:TaxableAmount", namespaces=NS)) * Decimal(s.findtext("cac:TaxCategory/cbc:Percent", namespaces=NS)) / 100)
                 == Decimal(s.findtext("cbc:TaxAmount", namespaces=NS)) for s in subtotals)
    check(ok_vat, f"{len(subtotals)} VAT subtotal(s): taxable x rate = VAT")
    vat = sum((Decimal(s.findtext("cbc:TaxAmount", namespaces=NS)) for s in subtotals), Decimal(0))
    check(vat == D("/inv:Invoice/cac:TaxTotal[1]/cbc:TaxAmount") == D("/inv:Invoice/cac:TaxTotal[2]/cbc:TaxAmount"),
          f"VAT subtotals add up to both TaxTotal amounts ({vat})")
    excl, incl = D("//cbc:TaxExclusiveAmount"), D("//cbc:TaxInclusiveAmount")
    check(excl + vat == incl, f"TaxExclusive {excl} + VAT {vat} = TaxInclusive {incl}")
    check(D("//cbc:PayableAmount") == incl - D("//cbc:PrepaidAmount"), "PayableAmount = TaxInclusive - Prepaid")

    section("Signature")
    h = invoice_hash(doc)
    h_b64 = base64.b64encode(h).decode()
    digests = doc.xpath("//ds:SignedInfo/ds:Reference/ds:DigestValue", namespaces=NS)
    check(digests[0].text == h_b64, f"invoice hash recomputed from the XML = Reference DigestValue ({h_b64})")
    cert_b64 = g("//ds:X509Certificate")
    cert = x509.load_der_x509_certificate(base64.b64decode(cert_b64))
    pub = cert.public_key()
    check(isinstance(pub, ec.EllipticCurvePublicKey) and pub.curve.name == "secp256k1", "certificate key is ECDSA secp256k1")
    sig = base64.b64decode(g("//ds:SignatureValue"))
    try:
        pub.verify(sig, h, ec.ECDSA(hashes.SHA256()))
        check(True, "SignatureValue verifies with the certificate's key")
    except InvalidSignature:
        check(False, "SignatureValue verifies with the certificate's key")
    check(decode_dss_signature(sig)[1] <= SECP256K1_N // 2, "signature is low-S")
    start = text.index("<xades:SignedProperties")
    end = text.index("</xades:SignedProperties>") + len("</xades:SignedProperties>")
    check(digests[1].text == b64hex_sha256(text[start:end].encode()), "SignedProperties digest")
    check(g("//xades:CertDigest/ds:DigestValue") == b64hex_sha256(cert_b64.encode()), "certificate digest (CertDigest)")
    check(g("//ds:X509SerialNumber") == str(cert.serial_number), "X509SerialNumber = certificate serial")
    check(g("//ds:X509IssuerName") == cert.issuer.rfc4514_string().replace(",", ", "), "X509IssuerName = certificate issuer")
    print(f"        certificate: {cert.subject.rfc4514_string()}")
    print(f"        issued by:   {cert.issuer.rfc4514_string()}  valid {cert.not_valid_before_utc:%Y-%m-%d} to {cert.not_valid_after_utc:%Y-%m-%d}")
    signing_time = g("//xades:SigningTime")
    check(cert.not_valid_before_utc.strftime("%Y-%m-%dT%H:%M:%S") <= signing_time <= cert.not_valid_after_utc.strftime("%Y-%m-%dT%H:%M:%S"),
          f"signed ({signing_time}) while the certificate was valid")
    if a.trust:
        ca = x509.load_pem_x509_certificate(open(a.trust, "rb").read())
        try:
            ca.public_key().verify(cert.signature, cert.tbs_certificate_bytes, ec.ECDSA(cert.signature_hash_algorithm))
            check(cert.issuer == ca.subject, f"certificate was issued by {a.trust}")
        except InvalidSignature:
            check(False, f"certificate was issued by {a.trust}")

    section("QR code")
    qr = g("//cac:AdditionalDocumentReference[cbc:ID='QR']//cbc:EmbeddedDocumentBinaryObject")
    raw, tags, p = base64.b64decode(qr), {}, 0
    while p < len(raw):
        tags[raw[p]] = raw[p + 2: p + 2 + raw[p + 1]]
        p += 2 + raw[p + 1]
    check(p == len(raw) and list(tags) == list(range(1, 10)), f"TLV has tags 1-9 in order ({len(qr)} characters)")
    check(tags[1].decode() == g("//cac:AccountingSupplierParty//cbc:RegistrationName"), "tag 1 = seller name")
    check(tags[2].decode() == g("//cac:AccountingSupplierParty//cbc:CompanyID"), "tag 2 = VAT number")
    check(tags[3].decode() == g("/inv:Invoice/cbc:IssueDate") + "T" + g("/inv:Invoice/cbc:IssueTime"), "tag 3 = IssueDate T IssueTime")
    check(tags[4].decode() == g("//cbc:TaxInclusiveAmount"), "tag 4 = TaxInclusiveAmount")
    check(tags[5].decode() == g("/inv:Invoice/cac:TaxTotal[1]/cbc:TaxAmount"), "tag 5 = VAT total")
    check(tags[6].decode() == h_b64, "tag 6 = invoice hash")
    check(tags[7].decode() == g("//ds:SignatureValue"), "tag 7 = SignatureValue")
    check(tags[8] == pub.public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo), "tag 8 = certificate public key")
    check(tags[9] == cert.signature, "tag 9 = certificate signature")

    section("Chain")
    icv = g(ICV_XP)
    pih = g("//cac:AdditionalDocumentReference[cbc:ID='PIH']//cbc:EmbeddedDocumentBinaryObject")
    check(icv.isdigit() and int(icv) >= 1, f"ICV is a positive counter ({icv})")
    check(len(base64.b64decode(pih)) in (32, 64), "PIH is a previous invoice hash" + (" (genesis value: first invoice of the device)" if pih == GENESIS_PIH else ""))
    if a.previous:
        prev = etree.fromstring(open(a.previous, "rb").read())
        prev_icv = prev.xpath("string(//cac:AdditionalDocumentReference[cbc:ID='ICV']/cbc:UUID)", namespaces=NS)
        check(pih == base64.b64encode(invoice_hash(prev)).decode(), "PIH = hash of the previous invoice")
        check(int(icv) == int(prev_icv) + 1, f"ICV follows the previous invoice ({prev_icv} -> {icv})")
    else:
        print("        (pass --previous <xml> to check the link to the previous invoice)")

    if a.xsd:
        section("UBL 2.1 schema")
        schema = etree.XMLSchema(etree.parse(a.xsd))
        check(schema.validate(doc), "XSD valid" + ("" if schema.validate(doc) else f": {schema.error_log.last_error}"))

    print(f"\n{'PASS' if not fails else 'FAIL'}: {fails} failure(s)")
    sys.exit(1 if fails else 0)


if __name__ == "__main__":
    main()
