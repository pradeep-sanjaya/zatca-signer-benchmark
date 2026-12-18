#!/usr/bin/env python3
"""
Decode and validate a ZATCA QR code from a receipt image or a scanned payload. Runs fully offline.

  python3 tools/qr_inspect.py sample/receipt.jpg
  python3 tools/qr_inspect.py --payload 'ARNB...'            # base64 text from a scanner
  python3 tools/qr_inspect.py receipt.jpg --cert device-cert.pem   # also check tags 8/9 against the CSID
  python3 tools/qr_inspect.py receipt.jpg --xml signed-invoice.xml  # also check tags 1-6 against the XML

Exit code 0 = every check passed. Prints nothing but the QR's own fields (seller, VAT, timestamp,
amounts, hash, signature, key); writes no files.
"""
import argparse
import base64
import hashlib
import re
import sys

from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import Prehashed, decode_dss_signature

NAMES = {1: "Seller name", 2: "VAT number", 3: "Timestamp", 4: "Total incl. VAT", 5: "VAT total",
         6: "Invoice hash", 7: "ECDSA signature", 8: "ECDSA public key", 9: "CA signature of the CSID"}
SECP256K1_N = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141
results = []


def check(ok, msg, warn=False):
    results.append((ok, warn))
    print(f"  {'PASS' if ok else ('WARN' if warn else 'FAIL')}  {msg}")
    return ok


def decode_image(path):
    import cv2  # only needed for images
    gray = cv2.imread(path, cv2.IMREAD_GRAYSCALE)
    if gray is None:
        sys.exit(f"cannot read image {path}")
    detectors = [cv2.QRCodeDetector()]
    if hasattr(cv2, "QRCodeDetectorAruco"):
        detectors.insert(0, cv2.QRCodeDetectorAruco())
    # dense ZATCA codes on thermal receipts are small: try the whole image and the lower part, at a few scales
    regions = [gray, gray[gray.shape[0] // 2:]]
    for region in regions:
        for scale in (1, 2, 1.5, 3):
            im = cv2.resize(region, None, fx=scale, fy=scale, interpolation=cv2.INTER_CUBIC) if scale != 1 else region
            for th in (False, True):
                img = cv2.threshold(im, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)[1] if th else im
                img = cv2.copyMakeBorder(img, 60, 60, 60, 60, cv2.BORDER_CONSTANT, value=255)
                for det in detectors:
                    try:
                        data, _, _ = det.detectAndDecode(img)
                    except cv2.error:
                        data = ""
                    if data:
                        return data
    sys.exit("no QR code could be decoded from the image (try a sharper/larger scan, or pass --payload)")


def parse_tlv(raw):
    tags, pos = [], 0
    while pos < len(raw):
        if pos + 2 > len(raw):
            return tags, False
        t, n = raw[pos], raw[pos + 1]
        tags.append((t, raw[pos + 2: pos + 2 + n]))
        pos += 2 + n
    return tags, pos == len(raw)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("image", nargs="?")
    ap.add_argument("--payload")
    ap.add_argument("--cert", help="device CSID certificate (PEM) to check tags 8 and 9")
    ap.add_argument("--xml", help="the signed invoice XML to check tags 1-6")
    ap.add_argument("--show-payload", action="store_true", help="print the base64 payload")
    a = ap.parse_args()
    if not a.image and not a.payload:
        ap.error("give an image or --payload")
    payload = a.payload.strip() if a.payload else decode_image(a.image)
    if a.show_payload:
        print(payload)

    print("\nStructure")
    check(re.fullmatch(r"[A-Za-z0-9+/]+={0,2}", payload) is not None, f"payload is standard base64 ({len(payload)} chars)")
    raw = base64.b64decode(payload)
    tags, exact = parse_tlv(raw)
    check(exact, f"TLV parses exactly ({len(raw)} bytes, {len(tags)} fields)")
    order = [t for t, _ in tags]
    phase = 2 if order[:8] == list(range(1, 9)) else 1
    check(order in (list(range(1, 6)), list(range(1, 9)), list(range(1, 10))), f"tags in order: {order}")
    f = dict(tags)

    print("\nFields")
    for t, v in tags:
        text = v.decode("utf-8", "replace")
        shown = text if t <= 7 else f"{len(v)} bytes DER: {v[:12].hex()}…"
        print(f"  {t}  {NAMES.get(t, '?'):26s} {shown}")

    print("\nContent rules")
    try:
        seller = f[1].decode("utf-8")
        check(bool(seller.strip()), "tag 1 seller name is UTF-8 text; length counts bytes "
              f"({len(f[1])} bytes for {len(seller)} characters)")
    except UnicodeDecodeError:
        check(False, "tag 1 is valid UTF-8")
    check(re.fullmatch(rb"3\d{13}3", f.get(2, b"")) is not None, "tag 2 VAT number: 15 digits, starts and ends with 3")
    ts = f.get(3, b"").decode()
    m = re.fullmatch(r"(\d{4}-\d{2}-\d{2})T(\d{2}:\d{2}:\d{2})(Z|[+-]\d{2}:?\d{2})?", ts)
    check(m is not None, f"tag 3 timestamp is ISO 8601 date-time ({ts})")
    if m and m.group(3):
        check(False, f"tag 3 carries a time-zone suffix '{m.group(3)}': it must equal IssueDate + 'T' + IssueTime "
              "of the XML exactly; confirm the XML IssueTime has the same suffix and that the time really is UTC", warn=True)
    for t in (4, 5):
        check(re.fullmatch(rb"\d+\.\d{2}", f.get(t, b"")) is not None, f"tag {t} amount has 2 decimals ({f.get(t, b'').decode()})")

    if phase == 2:
        print("\nCryptography")
        try:
            h = base64.b64decode(f[6], validate=True)
            check(len(h) == 32, "tag 6 invoice hash = base64 of a 32-byte SHA-256 digest")
        except Exception:  # noqa: BLE001
            h = b""
            check(False, "tag 6 is base64")
        pub = None
        try:
            pub = serialization.load_der_public_key(f[8])
            check(isinstance(pub, ec.EllipticCurvePublicKey) and pub.curve.name == "secp256k1",
                  "tag 8 is a raw DER SubjectPublicKeyInfo on secp256k1")
        except Exception as e:  # noqa: BLE001
            check(False, f"tag 8 parses as DER public key ({e})")
        try:
            sig = base64.b64decode(f[7], validate=True)
            _, s = decode_dss_signature(sig)
            check(True, f"tag 7 = base64 text of a DER ECDSA signature ({len(sig)} bytes)")
            check(s <= SECP256K1_N // 2, "tag 7 signature is low-S", warn=s > SECP256K1_N // 2)
        except Exception:  # noqa: BLE001
            sig = None
            check(False, "tag 7 = base64 of a DER ECDSA signature")
        if pub is not None and sig is not None and h:
            convention = None
            for name, data, algo in (("SHA256withECDSA over the 32 hash bytes (ZATCA SDK convention)", h, ec.ECDSA(hashes.SHA256())),
                                     ("raw ECDSA with the hash as digest", h, ec.ECDSA(Prehashed(hashes.SHA256()))),
                                     ("SHA256withECDSA over the base64 hash text", f[6], ec.ECDSA(hashes.SHA256()))):
                try:
                    pub.verify(sig, data, algo)
                    convention = name
                    break
                except InvalidSignature:
                    pass
            check(convention is not None and "SDK" in convention,
                  f"tag 7 verifies with tag 8 key: {convention or 'NO known convention'}")
        if 9 in f:
            try:
                decode_dss_signature(f[9])
                check(True, f"tag 9 is a raw DER ECDSA signature ({len(f[9])} bytes)")
            except Exception:  # noqa: BLE001
                check(False, "tag 9 is a raw DER ECDSA signature")

    if a.cert:
        print("\nAgainst the device certificate")
        cert = x509.load_pem_x509_certificate(open(a.cert, "rb").read())
        spki = cert.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        check(f.get(8) == spki, "tag 8 equals the certificate's public key")
        check(f.get(9) == cert.signature, "tag 9 equals the certificate's signature (issued by ZATCA's CA)")

    if a.xml:
        print("\nAgainst the signed XML")
        import copy
        from lxml import etree
        ns = {"cac": "urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2",
              "cbc": "urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2",
              "ext": "urn:oasis:names:specification:ubl:schema:xsd:CommonExtensionComponents-2"}
        doc = etree.parse(a.xml).getroot()
        g = lambda xp: doc.xpath(f"string({xp})", namespaces=ns)  # noqa: E731
        check(f[1].decode() == g("//cac:AccountingSupplierParty//cbc:RegistrationName"), "tag 1 = seller RegistrationName")
        check(f[2].decode() == g("//cac:AccountingSupplierParty//cbc:CompanyID"), "tag 2 = seller CompanyID")
        check(ts == g("/*/cbc:IssueDate") + "T" + g("/*/cbc:IssueTime"), "tag 3 = IssueDate + 'T' + IssueTime")
        check(f[4].decode() == g("//cac:LegalMonetaryTotal/cbc:TaxInclusiveAmount"), "tag 4 = TaxInclusiveAmount")
        check(f[5].decode() == g("/*/cac:TaxTotal[1]/cbc:TaxAmount"), "tag 5 = first TaxTotal/TaxAmount")
        view = copy.deepcopy(doc)
        for xp in ("//ext:UBLExtensions", "//cac:Signature", "//cac:AdditionalDocumentReference[cbc:ID='QR']"):
            for el in view.xpath(xp, namespaces=ns):
                el.getparent().remove(el)
        digest = base64.b64encode(hashlib.sha256(etree.tostring(view, method="c14n")).digest()).decode()
        check(f[6].decode() == digest, "tag 6 = SHA-256 of the canonicalised XML without UBLExtensions/Signature/QR")

    fails = sum(1 for ok, warn in results if not ok and not warn)
    warns = sum(1 for ok, warn in results if not ok and warn)
    print(f"\n{'PASS' if not fails else 'FAIL'}: {fails} failure(s), {warns} warning(s)")
    sys.exit(1 if fails else 0)


if __name__ == "__main__":
    main()
