# Checking with the official ZATCA SDK

The SDK comes from ZATCA's [Download SDK](https://zatca.gov.sa/en/E-Invoicing/SystemsDevelopers/ComplianceEnablementToolbox/Pages/DownloadSDK.aspx)
page. You must accept ZATCA's terms there. The SDK is not part of this repository.

On 2026-12-19 that page linked `zatca-envoice-sdk-203.zip` (CLI 3.0.8, May 2022, with the
`20210819_ZATCA_E-invoice_Validation_Rules`), SHA-256 `1a7df6d91fd34968ad59a97087f637f56504fdf92c42050916b838be20fc5ae3`.
Extract it into the repo root. `zatca-envoice-sdk-*/` is git-ignored: it holds ZATCA's binaries and a sample
private key. Then run:

```bash
tools/zatca-sdk.sh spec/golden/*.xml                  # SDK validation + SDK invoice hash vs ours, per file
ZATCA_SDK_HOME=/path/to/sdk tools/zatca-sdk.sh x.xml  # SDK elsewhere; JAVA=/path/to/java to pick a JDK (17 and 21 tested)
```

The script runs the SDK's `install.sh` once, in a subshell. That only writes `Configuration/config.json`.

## Results for the golden invoices (after adding `seller.address.additionalNumber`)

| Check | basic | credit note | mixed VAT |
|---|---|---|---|
| UBL 2.1 XSD | pass | pass | pass |
| EN 16931 schematron | pass | pass | BR-S-10 (old-rule defect, see below) |
| KSA schematron | BR-CL-KSA-14 only | BR-CL-KSA-14 only | BR-CL-KSA-14, BR-KSA-50 (old-rule defects) |
| `-generateHash` vs our invoice hash | identical | identical | identical |

The remaining failures come from the 2021 rules in this old SDK, not from the invoices:
- **BR-CL-KSA-14**, "QR longer than 500 characters". Every Phase 2 QR with all 9 tags is about 530 characters.
  On ZATCA's developer forum, ZATCA says the limit was raised to 1000 in later releases.
- **BR-S-10.** The 2021 rule uses `//cbc:TaxExemptionReason`, so any invoice that has a standard-rate breakdown
  and a Z/E exemption reason anywhere in the document fails, even when the S category has no reason itself.
- **BR-KSA-50.** The 2021 rule requires line VAT = net x rate exactly, with no rounding. For example, 45.47 x 15% =
  6.8205, which cannot be written in a 2-decimal amount; our 6.82 is the correctly rounded value.

The SDK found one real gap, which is now fixed: **BR-KSA-09 / BR-KSA-64**. The seller address must carry
the 4-digit national-address additional number (`cbc:PlotIdentification`).

Version 3.0.8's `-validate` does not check the signature, QR contents, certificate or PIH. Use
`tools/verify_invoice.py` for those, and re-run the current SDK release (238-R3.4.x) from the ZATCA developer
portal before production.
