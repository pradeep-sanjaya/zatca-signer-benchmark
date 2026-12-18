package zatca

import "encoding/base64"

// GenesisPIH is ZATCA's PIH for the first invoice of a device.
const GenesisPIH = "NWZlY2ViNjZmZmM4NmYzOGQ5NTI3ODZjNmQ2OTZjNzljMmRiYzIzOWRkNGU5MWI0NjcyOWQ3M2EyN2ZiNTdlOQ=="

type Signed struct {
	InvoiceHash string
	QR          string
	XML         string
}

// SignInvoice performs the chain-dependent part: everything here runs while the device row is locked.
func SignInvoice(c *Calculated, cr *Credentials, p Parts, icv int64, pih, signingTime string) (*Signed, error) {
	refs := ChainReferences(icv, pih)
	hash := SHA256([]byte(RootStart + p.Head + refs + p.PartB + RootEnd))
	invoiceHash := base64.StdEncoding.EncodeToString(hash)
	signature := base64.StdEncoding.EncodeToString(Sign(cr.PrivateKey, SHA256(hash)))
	sp := SignedProperties(signingTime, cr)
	spHash := Base64HexSHA256([]byte(sp))
	qr, err := QR([]byte(c.Seller.Name), []byte(c.Seller.VATNumber), []byte(c.IssueDate+"T"+c.IssueTime),
		[]byte(c.Totals.TaxInclusive), []byte(c.Totals.VATTotal), []byte(invoiceHash), []byte(signature),
		cr.PublicKeyDER, cr.CertificateSignature)
	if err != nil {
		return nil, err
	}
	xml := XMLDeclaration + RootStart + UBLExtensions(invoiceHash, spHash, signature, cr, sp) +
		p.Head + refs + QRAndSignatureMarker(qr) + p.PartB + RootEnd
	return &Signed{InvoiceHash: invoiceHash, QR: qr, XML: xml}, nil
}
