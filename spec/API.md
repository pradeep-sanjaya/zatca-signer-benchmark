# ZATCA Simplified Invoice Signing API — shared spec (v1)

Every implementation (`springboot/`, `go/`, `nodejs/`, …) must follow this document exactly.
Given the same input, the same device key and the same fixed signing time, all of them must
produce **byte-identical** output (`spec/verify.py --compare` checks this).

## Endpoints

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/v1/invoices/simplified/sign` | Build, hash, sign and QR-stamp a simplified invoice / credit note / debit note |
| `GET`  | `/v1/invoices/{uuid}` | Return a previously signed invoice (same body as the sign response) |
| `GET`  | `/healthz` | `200 {"status":"UP"}` |

Port: `8080` by default (env `PORT` overrides in all implementations).

## Sign request

All monetary values and quantities are **JSON strings** (no binary floating point anywhere).

```json
{
  "deviceId": "egs-1",
  "uuid": "3cf5ee18-ee25-44ea-a444-2c37ba7f28be",
  "invoiceNumber": "SME00010",
  "documentType": "INVOICE",
  "issueDate": "2026-12-18",
  "issueTime": "14:30:05",
  "currency": "SAR",
  "paymentMeansCode": "10",
  "billingReference": null,
  "noteReason": null,
  "seller": {
    "name": "شركة المثال للتجارة",
    "vatNumber": "399999999900003",
    "identification": { "scheme": "CRN", "value": "1010010000" },
    "address": { "street": "King Fahd Road", "buildingNumber": "1234", "additionalNumber": "5678",
                 "district": "Al Olaya", "city": "Riyadh", "postalZone": "12345" }
  },
  "buyer": { "name": "Walk-in Customer" },
  "lines": [
    { "name": "Item A", "quantity": "2", "unitPrice": "50.00", "vatCategory": "S", "vatRate": "15" }
  ],
  "expectedTotals": { "taxExclusive": "100.00", "vatTotal": "15.00", "taxInclusive": "115.00" }
}
```

### Validation (→ `400`, `errors[]` lists every failing field)

| Field | Rule |
|---|---|
| `deviceId` | optional. Absent or `null` → the service picks a device from the auto pool (see *Device selection*). Present → must be non-blank; unknown device → **404** |
| `uuid` | required, RFC 4122 textual UUID (any case; output lower-case) |
| `invoiceNumber` | required, 1–127 chars, non-blank |
| `documentType` | `INVOICE` (388) · `CREDIT_NOTE` (381) · `DEBIT_NOTE` (383); default `INVOICE` |
| `issueDate` | required, `YYYY-MM-DD`, a real calendar date |
| `issueTime` | required, `HH:mm:ss` (24h) |
| `currency` | optional, only `SAR` |
| `paymentMeansCode` | optional, default `10`, 1–10 chars `[0-9A-Za-z]` |
| `billingReference.invoiceNumber`, `noteReason` | required (non-blank) for `CREDIT_NOTE` / `DEBIT_NOTE` |
| `seller.name` | required, non-blank, ≤ 255 **UTF-8 bytes** (QR TLV limit) |
| `seller.vatNumber` | required, `^3[0-9]{13}3$` |
| `seller.identification.scheme` | required, one of `CRN MOM MLS 700 SAG OTH` |
| `seller.identification.value` | required, `^[0-9A-Za-z]{1,40}$` |
| `seller.address.street/district/city` | required, non-blank |
| `seller.address.buildingNumber` | required, `^[0-9]{4}$` |
| `seller.address.additionalNumber` | required, `^[0-9]{4}$`: the national address "additional number" (KSA-23; BR-KSA-09, BR-KSA-64) |
| `seller.address.postalZone` | required, `^[0-9]{5}$` |
| `buyer` | optional; `buyer.name` required if `buyer` present; `buyer.vatNumber` optional, `^3[0-9]{13}3$` |
| `lines` | 1–1000 entries |
| `lines[i].name` | required, non-blank |
| `lines[i].quantity` | `^[0-9]{1,12}(\.[0-9]{1,6})?$`, > 0 |
| `lines[i].unitPrice` | `^[0-9]{1,12}(\.[0-9]{1,2})?$` |
| `lines[i].vatCategory` | `S`, `Z`, `E` or `O` |
| `lines[i].vatRate` | `^[0-9]{1,3}(\.[0-9]{1,2})?$`; `S` ⇒ 15, otherwise 0 |
| `lines[i].exemptionReasonCode`, `exemptionReason` | required (non-blank) when category ≠ `S` |
| all text fields | must not contain characters illegal in XML 1.0 (`\t \n \r` allowed) |

Field paths in `errors[].field` use dots and brackets: `seller.address.postalZone`, `lines[0].quantity`.

Business errors → **422**: `expectedTotals` present and any value differs from the computed value
(compared as decimals at 2 dp).

Same `uuid` again (idempotent retry): if the SHA-256 of the raw request body equals the stored one →
**200** with the stored result and **no new ICV**; otherwise → **409**. New invoice → **201**.

## Calculation (all decimals, rounding **HALF_UP** to 2 dp)

```
line.net      = round2(quantity × unitPrice)
line.vat      = round2(line.net × vatRate / 100)
line.gross    = line.net + line.vat                      (cbc:RoundingAmount)
subtotal per (vatCategory, vatRate), in order of first appearance:
  taxable     = Σ line.net
  tax         = round2(taxable × vatRate / 100)
lineExtension = taxExclusive = Σ line.net
vatTotal      = Σ subtotal.tax
taxInclusive  = payable = taxExclusive + vatTotal
```

## Sign response (`201` / `200`)

```json
{
  "uuid": "3cf5ee18-ee25-44ea-a444-2c37ba7f28be",
  "deviceId": "egs-1",
  "invoiceNumber": "SME00010",
  "icv": 10,
  "invoiceHash": "base64",
  "previousInvoiceHash": "base64",
  "signingTime": "2026-12-18T14:30:06",
  "qrCode": "base64 TLV",
  "totals": { "lineExtension": "100.00", "taxExclusive": "100.00", "vatTotal": "15.00",
              "taxInclusive": "115.00", "payable": "115.00" },
  "signedXml": "base64 of the UTF-8 signed XML"
}
```

## Errors — `application/problem+json`

```json
{ "type": "about:blank", "title": "Validation failed", "status": 400,
  "detail": "2 field(s) invalid",
  "errors": [ { "field": "lines[0].quantity", "message": "must match ^[0-9]{1,12}(\\.[0-9]{1,6})?$ and be > 0" } ] }
```
Only `status`, `title` and the set of `errors[].field` values are part of the contract.

## Device chain (ICV / PIH)

* One chain per `deviceId` (EGS unit). ICV starts at 1. The first PIH is the ZATCA genesis value
  `NWZlY2ViNjZmZmM4NmYzOGQ5NTI3ODZjNmQ2OTZjNzljMmRiYzIzOWRkNGU5MWI0NjcyOWQ3M2EyN2ZiNTdlOQ==`.
* Reading the chain, signing, persisting the signed invoice and advancing the chain happen in
  **one transaction holding a row lock on the device**. A failed request never consumes an ICV.

## Device selection (auto pool)

When `deviceId` is absent, the service picks the device itself:

1. Inside the signing transaction:
   `SELECT device_id, last_icv, last_invoice_hash FROM egs_chain WHERE device_id IN (<pool>)
   ORDER BY updated_at, device_id LIMIT 1 FOR UPDATE SKIP LOCKED`.
   This picks the **least recently used device that no other request (from any instance) is signing on**.
2. If every pool device is locked, it waits on the next pool device in round-robin order
   (`SELECT … WHERE device_id = ? FOR UPDATE`).

The pool is every configured device unless env `ZATCA_AUTO_POOL` (comma-separated subset) narrows it.
All devices in the pool must belong to the same taxpayer (the same seller VAT number).
The response's `deviceId` tells the caller which device signed the invoice. A replay of the same
`uuid` returns the stored result (same device), and the same body without `deviceId` still matches
its fingerprint.

## Signing time

`YYYY-MM-DDTHH:mm:ss` in `Asia/Riyadh`. If env `ZATCA_FIXED_SIGNING_TIME` is set, that literal
value is used instead (tests / cross-implementation comparison only).

## XML generation rules (this is what makes outputs byte-identical)

The document is emitted **already in C14N 1.1 form** with **no whitespace between elements**
outside `ext:UBLExtensions`:

* attributes sorted by name; empty elements as `<a></a>`;
* text escaping: `&`→`&amp;` `<`→`&lt;` `>`→`&gt;` `\r`→`&#xD;`;
* attribute escaping: `&`→`&amp;` `<`→`&lt;` `"`→`&quot;` `\t`→`&#x9;` `\n`→`&#xA;` `\r`→`&#xD;`;
* text values are emitted exactly as received (no trimming).

Because of that, the **invoice hash** is simply
`base64(sha256(utf8(root-start-tag + body-without{UBLExtensions, QR ADR, cac:Signature} + "</Invoice>")))`,
which equals ZATCA's definition (remove the three elements, C14N 1.1, SHA-256, Base64).
`spec/verify.py` re-derives it independently with lxml.

Final document = `<?xml version="1.0" encoding="UTF-8"?>\n` + root start tag + `UBLExtensions`
+ part A + `QR ADR` + `cac:Signature` + part B + `</Invoice>`.

Root start tag:
```
<Invoice xmlns="urn:oasis:names:specification:ubl:schema:xsd:Invoice-2" xmlns:cac="urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2" xmlns:cbc="urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2" xmlns:ext="urn:oasis:names:specification:ubl:schema:xsd:CommonExtensionComponents-2">
```

Part A (in order): `cbc:ProfileID`=`reporting:1.0`, `cbc:ID`, `cbc:UUID`, `cbc:IssueDate`,
`cbc:IssueTime`, `cbc:InvoiceTypeCode name="0200000"` (388/381/383), `cbc:DocumentCurrencyCode`=SAR,
`cbc:TaxCurrencyCode`=SAR, [`cac:BillingReference/cac:InvoiceDocumentReference/cbc:ID`],
`cac:AdditionalDocumentReference` ICV (`cbc:ID`=ICV, `cbc:UUID`=icv),
`cac:AdditionalDocumentReference` PIH (`cbc:ID`=PIH, `cac:Attachment/cbc:EmbeddedDocumentBinaryObject mimeCode="text/plain"`).

QR ADR: `cac:AdditionalDocumentReference` (`cbc:ID`=QR, attachment as PIH).
`cac:Signature`: `cbc:ID`=`urn:oasis:names:specification:ubl:signature:Invoice`,
`cbc:SignatureMethod`=`urn:oasis:names:specification:ubl:dsig:enveloped:xades`.

Part B (in order): `cac:AccountingSupplierParty` (PartyIdentification `cbc:ID schemeID`,
PostalAddress StreetName/BuildingNumber/PlotIdentification (additional number)/CitySubdivisionName/CityName/PostalZone/Country `SA`,
PartyTaxScheme CompanyID + TaxScheme `VAT`, PartyLegalEntity RegistrationName),
`cac:AccountingCustomerParty` (empty if no buyer; else `cac:Party` with optional PartyTaxScheme and
PartyLegalEntity), `cac:PaymentMeans` (`PaymentMeansCode`, `InstructionNote`=noteReason for notes),
`cac:TaxTotal` (TaxAmount only), `cac:TaxTotal` (TaxAmount + one `cac:TaxSubtotal` per subtotal with
`cac:TaxCategory` `cbc:ID schemeAgencyID="6" schemeID="UN/ECE 5305"`, `cbc:Percent`,
[`TaxExemptionReasonCode`, `TaxExemptionReason`], `cac:TaxScheme/cbc:ID schemeAgencyID="6" schemeID="UN/ECE 5153"`=VAT),
`cac:LegalMonetaryTotal` (LineExtension, TaxExclusive, TaxInclusive, AllowanceTotal 0.00,
PrepaidAmount 0.00, PayableAmount), then `cac:InvoiceLine`s (ID, `InvoicedQuantity unitCode="PCE"`
6 dp, LineExtensionAmount, TaxTotal TaxAmount + RoundingAmount, Item Name +
ClassifiedTaxCategory ID/Percent/[exemption]/TaxScheme VAT, Price PriceAmount).
Amounts 2 dp with `currencyID="SAR"`; percents 2 dp; quantity 6 dp.

The exemption reason code/text of a subtotal is taken from the first line of that subtotal.
`cac:ClassifiedTaxCategory` on lines carries no exemption elements.

The reference implementation `springboot/src/main/java/com/rnd/zatca/xml/InvoiceXmlWriter.java`
is normative for exact element names; the golden file `spec/golden/` is the byte-level reference.

## Signature (ZATCA conventions)

| Value | Rule |
|---|---|
| invoice hash | `base64(SHA256(canonical hash view))` (raw digest) |
| signature | ECDSA secp256k1 over `SHA256(invoiceHashBytes)`; **RFC 6979 deterministic k, low-S**; DER; base64 |
| certificate (in KeyInfo) | base64 of the DER certificate, no line breaks |
| certificate hash | `base64(hex(SHA256(ascii(certificateBase64))))` (lower-case hex) |
| issuer name | issuer RDNs in **reverse** order (RFC 4514), `TYPE=value` joined by `", "` (`CN, C, O, OU, L, ST, DC, E` names) |
| serial number | decimal |
| signed-properties hash | `base64(hex(SHA256(utf8(SignedProperties string))))`; the string is the template below, which also appears verbatim in the document |

SignedProperties template (indentation is exactly 32/36/40/44/48/52 spaces):
```
<xades:SignedProperties xmlns:xades="http://uri.etsi.org/01903/v1.3.2#" Id="xadesSignedProperties">
                                    <xades:SignedSignatureProperties>
                                        <xades:SigningTime>{signingTime}</xades:SigningTime>
                                        <xades:SigningCertificate>
                                            <xades:Cert>
                                                <xades:CertDigest>
                                                    <ds:DigestMethod xmlns:ds="http://www.w3.org/2000/09/xmldsig#" Algorithm="http://www.w3.org/2001/04/xmlenc#sha256"/>
                                                    <ds:DigestValue xmlns:ds="http://www.w3.org/2000/09/xmldsig#">{certHash}</ds:DigestValue>
                                                </xades:CertDigest>
                                                <xades:IssuerSerial>
                                                    <ds:X509IssuerName xmlns:ds="http://www.w3.org/2000/09/xmldsig#">{issuerName}</ds:X509IssuerName>
                                                    <ds:X509SerialNumber xmlns:ds="http://www.w3.org/2000/09/xmldsig#">{serial}</ds:X509SerialNumber>
                                                </xades:IssuerSerial>
                                            </xades:Cert>
                                        </xades:SigningCertificate>
                                    </xades:SignedSignatureProperties>
                                </xades:SignedProperties>
```
(`{issuerName}` is XML-text-escaped.)

## QR (TLV, 1-byte tag, 1-byte length, value ≤ 255 bytes, then base64)

| Tag | Value bytes |
|---|---|
| 1 | UTF-8 seller name |
| 2 | seller VAT number |
| 3 | `issueDate + "T" + issueTime` |
| 4 | taxInclusive (2 dp) |
| 5 | vatTotal (2 dp) |
| 6 | ASCII of invoice hash base64 |
| 7 | ASCII of signature base64 |
| 8 | DER SubjectPublicKeyInfo of the certificate's public key |
| 9 | DER signature bytes of the certificate (issuer CA's signature) |
