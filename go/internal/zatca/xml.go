package zatca

import (
	"strconv"
	"strings"
)

// The document is emitted directly in C14N form (sorted attributes, start+end tags, C14N escaping),
// with no whitespace between elements outside ext:UBLExtensions. See spec/API.md.

const (
	XMLDeclaration = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
	RootStart      = `<Invoice xmlns="urn:oasis:names:specification:ubl:schema:xsd:Invoice-2"` +
		` xmlns:cac="urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2"` +
		` xmlns:cbc="urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2"` +
		` xmlns:ext="urn:oasis:names:specification:ubl:schema:xsd:CommonExtensionComponents-2">`
	RootEnd = "</Invoice>"
)

var (
	textEscaper = strings.NewReplacer("&", "&amp;", "<", "&lt;", ">", "&gt;", "\r", "&#xD;")
	attrEscaper = strings.NewReplacer("&", "&amp;", "<", "&lt;", `"`, "&quot;", "\t", "&#x9;", "\n", "&#xA;", "\r", "&#xD;")
)

type xw struct{ b strings.Builder }

func (x *xw) open(name string, attrs ...string) *xw {
	x.b.WriteByte('<')
	x.b.WriteString(name)
	for i := 0; i < len(attrs); i += 2 { // attrs are passed sorted by name
		x.b.WriteByte(' ')
		x.b.WriteString(attrs[i])
		x.b.WriteString(`="`)
		attrEscaper.WriteString(&x.b, attrs[i+1])
		x.b.WriteByte('"')
	}
	x.b.WriteByte('>')
	return x
}

func (x *xw) close(name string) *xw {
	x.b.WriteString("</")
	x.b.WriteString(name)
	x.b.WriteByte('>')
	return x
}

func (x *xw) leaf(name, text string, attrs ...string) *xw {
	x.open(name, attrs...)
	textEscaper.WriteString(&x.b, text)
	return x.close(name)
}

var cur = []string{"currencyID", "SAR"}

// Parts holds the chain-independent fragments, built before the device lock is taken.
type Parts struct{ Head, PartB string }

func BuildParts(c *Calculated) Parts {
	var h xw
	h.b.Grow(800)
	h.leaf("cbc:ProfileID", "reporting:1.0").leaf("cbc:ID", c.InvoiceNumber).leaf("cbc:UUID", c.UUID).
		leaf("cbc:IssueDate", c.IssueDate).leaf("cbc:IssueTime", c.IssueTime).
		leaf("cbc:InvoiceTypeCode", c.TypeCode, "name", "0200000").
		leaf("cbc:DocumentCurrencyCode", "SAR").leaf("cbc:TaxCurrencyCode", "SAR")
	if c.IsNote {
		h.open("cac:BillingReference").open("cac:InvoiceDocumentReference").leaf("cbc:ID", c.BillingReference).
			close("cac:InvoiceDocumentReference").close("cac:BillingReference")
	}
	return Parts{Head: h.b.String(), PartB: partB(c)}
}

// ChainReferences renders the ICV and PIH references.
func ChainReferences(icv int64, pih string) string {
	var x xw
	x.open("cac:AdditionalDocumentReference").leaf("cbc:ID", "ICV").leaf("cbc:UUID", strconv.FormatInt(icv, 10)).
		close("cac:AdditionalDocumentReference").
		open("cac:AdditionalDocumentReference").leaf("cbc:ID", "PIH").open("cac:Attachment").
		leaf("cbc:EmbeddedDocumentBinaryObject", pih, "mimeCode", "text/plain").
		close("cac:Attachment").close("cac:AdditionalDocumentReference")
	return x.b.String()
}

// QRAndSignatureMarker renders the QR reference and cac:Signature (both excluded from the hash).
func QRAndSignatureMarker(qr string) string {
	var x xw
	x.open("cac:AdditionalDocumentReference").leaf("cbc:ID", "QR").open("cac:Attachment").
		leaf("cbc:EmbeddedDocumentBinaryObject", qr, "mimeCode", "text/plain").
		close("cac:Attachment").close("cac:AdditionalDocumentReference").
		open("cac:Signature").leaf("cbc:ID", "urn:oasis:names:specification:ubl:signature:Invoice").
		leaf("cbc:SignatureMethod", "urn:oasis:names:specification:ubl:dsig:enveloped:xades").close("cac:Signature")
	return x.b.String()
}

func partB(c *Calculated) string {
	var x xw
	x.b.Grow(2000 + 900*len(c.Lines))
	s := c.Seller
	x.open("cac:AccountingSupplierParty").open("cac:Party").
		open("cac:PartyIdentification").leaf("cbc:ID", s.Identification.Value, "schemeID", s.Identification.Scheme).
		close("cac:PartyIdentification").
		open("cac:PostalAddress").
		leaf("cbc:StreetName", s.Address.Street).leaf("cbc:BuildingNumber", s.Address.BuildingNumber).
		leaf("cbc:PlotIdentification", s.Address.AdditionalNumber).
		leaf("cbc:CitySubdivisionName", s.Address.District).leaf("cbc:CityName", s.Address.City).
		leaf("cbc:PostalZone", s.Address.PostalZone).
		open("cac:Country").leaf("cbc:IdentificationCode", "SA").close("cac:Country").
		close("cac:PostalAddress").
		open("cac:PartyTaxScheme").leaf("cbc:CompanyID", s.VATNumber).
		open("cac:TaxScheme").leaf("cbc:ID", "VAT").close("cac:TaxScheme").close("cac:PartyTaxScheme").
		open("cac:PartyLegalEntity").leaf("cbc:RegistrationName", s.Name).close("cac:PartyLegalEntity").
		close("cac:Party").close("cac:AccountingSupplierParty")

	x.open("cac:AccountingCustomerParty")
	if b := c.Buyer; b != nil {
		x.open("cac:Party")
		if b.VATNumber != nil {
			x.open("cac:PartyTaxScheme").leaf("cbc:CompanyID", *b.VATNumber).
				open("cac:TaxScheme").leaf("cbc:ID", "VAT").close("cac:TaxScheme").close("cac:PartyTaxScheme")
		}
		x.open("cac:PartyLegalEntity").leaf("cbc:RegistrationName", b.Name).close("cac:PartyLegalEntity").
			close("cac:Party")
	}
	x.close("cac:AccountingCustomerParty")

	x.open("cac:PaymentMeans").leaf("cbc:PaymentMeansCode", c.PaymentMeansCode)
	if c.IsNote {
		x.leaf("cbc:InstructionNote", c.NoteReason)
	}
	x.close("cac:PaymentMeans")

	t := c.Totals
	x.open("cac:TaxTotal").leaf("cbc:TaxAmount", t.VATTotal, cur...).close("cac:TaxTotal")
	x.open("cac:TaxTotal").leaf("cbc:TaxAmount", t.VATTotal, cur...)
	for _, st := range c.Subtotals {
		x.open("cac:TaxSubtotal").leaf("cbc:TaxableAmount", st.Taxable, cur...).leaf("cbc:TaxAmount", st.Tax, cur...).
			open("cac:TaxCategory").leaf("cbc:ID", st.Category, "schemeAgencyID", "6", "schemeID", "UN/ECE 5305").
			leaf("cbc:Percent", st.Rate)
		if st.ExemptionCode != nil {
			x.leaf("cbc:TaxExemptionReasonCode", *st.ExemptionCode).leaf("cbc:TaxExemptionReason", deref(st.ExemptionText))
		}
		x.open("cac:TaxScheme").leaf("cbc:ID", "VAT", "schemeAgencyID", "6", "schemeID", "UN/ECE 5153").
			close("cac:TaxScheme").close("cac:TaxCategory").close("cac:TaxSubtotal")
	}
	x.close("cac:TaxTotal")

	x.open("cac:LegalMonetaryTotal").
		leaf("cbc:LineExtensionAmount", t.LineExtension, cur...).leaf("cbc:TaxExclusiveAmount", t.TaxExclusive, cur...).
		leaf("cbc:TaxInclusiveAmount", t.TaxInclusive, cur...).leaf("cbc:AllowanceTotalAmount", "0.00", cur...).
		leaf("cbc:PrepaidAmount", "0.00", cur...).leaf("cbc:PayableAmount", t.Payable, cur...).
		close("cac:LegalMonetaryTotal")

	for _, l := range c.Lines {
		x.open("cac:InvoiceLine").leaf("cbc:ID", strconv.Itoa(l.ID)).
			leaf("cbc:InvoicedQuantity", l.Quantity, "unitCode", "PCE").
			leaf("cbc:LineExtensionAmount", l.Net, cur...).
			open("cac:TaxTotal").leaf("cbc:TaxAmount", l.VAT, cur...).leaf("cbc:RoundingAmount", l.Gross, cur...).
			close("cac:TaxTotal").
			open("cac:Item").leaf("cbc:Name", l.Name).
			open("cac:ClassifiedTaxCategory").leaf("cbc:ID", l.Category).leaf("cbc:Percent", l.Rate).
			open("cac:TaxScheme").leaf("cbc:ID", "VAT").close("cac:TaxScheme").
			close("cac:ClassifiedTaxCategory").close("cac:Item").
			open("cac:Price").leaf("cbc:PriceAmount", l.UnitPrice, cur...).close("cac:Price").
			close("cac:InvoiceLine")
	}
	return x.b.String()
}

func sp(n int) string { return strings.Repeat(" ", n) }

// SignedProperties is hashed (base64(hex(sha256))) and embedded verbatim.
func SignedProperties(signingTime string, c *Credentials) string {
	return `<xades:SignedProperties xmlns:xades="http://uri.etsi.org/01903/v1.3.2#" Id="xadesSignedProperties">` + "\n" +
		sp(36) + "<xades:SignedSignatureProperties>\n" +
		sp(40) + "<xades:SigningTime>" + signingTime + "</xades:SigningTime>\n" +
		sp(40) + "<xades:SigningCertificate>\n" +
		sp(44) + "<xades:Cert>\n" +
		sp(48) + "<xades:CertDigest>\n" +
		sp(52) + `<ds:DigestMethod xmlns:ds="http://www.w3.org/2000/09/xmldsig#" Algorithm="http://www.w3.org/2001/04/xmlenc#sha256"/>` + "\n" +
		sp(52) + `<ds:DigestValue xmlns:ds="http://www.w3.org/2000/09/xmldsig#">` + c.CertificateHash + "</ds:DigestValue>\n" +
		sp(48) + "</xades:CertDigest>\n" +
		sp(48) + "<xades:IssuerSerial>\n" +
		sp(52) + `<ds:X509IssuerName xmlns:ds="http://www.w3.org/2000/09/xmldsig#">` + textEscaper.Replace(c.IssuerName) + "</ds:X509IssuerName>\n" +
		sp(52) + `<ds:X509SerialNumber xmlns:ds="http://www.w3.org/2000/09/xmldsig#">` + c.SerialNumber + "</ds:X509SerialNumber>\n" +
		sp(48) + "</xades:IssuerSerial>\n" +
		sp(44) + "</xades:Cert>\n" +
		sp(40) + "</xades:SigningCertificate>\n" +
		sp(36) + "</xades:SignedSignatureProperties>\n" +
		sp(32) + "</xades:SignedProperties>"
}

func UBLExtensions(invoiceHash, signedPropsHash, signature string, c *Credentials, signedProps string) string {
	return "<ext:UBLExtensions>\n" +
		"    <ext:UBLExtension>\n" +
		"        <ext:ExtensionURI>urn:oasis:names:specification:ubl:dsig:enveloped:xades</ext:ExtensionURI>\n" +
		"        <ext:ExtensionContent>\n" +
		`            <sig:UBLDocumentSignatures xmlns:sac="urn:oasis:names:specification:ubl:schema:xsd:SignatureAggregateComponents-2" xmlns:sbc="urn:oasis:names:specification:ubl:schema:xsd:SignatureBasicComponents-2" xmlns:sig="urn:oasis:names:specification:ubl:schema:xsd:CommonSignatureComponents-2">` + "\n" +
		"                <sac:SignatureInformation>\n" +
		"                    <cbc:ID>urn:oasis:names:specification:ubl:signature:1</cbc:ID>\n" +
		"                    <sbc:ReferencedSignatureID>urn:oasis:names:specification:ubl:signature:Invoice</sbc:ReferencedSignatureID>\n" +
		`                    <ds:Signature xmlns:ds="http://www.w3.org/2000/09/xmldsig#" Id="signature">` + "\n" +
		"                        <ds:SignedInfo>\n" +
		`                            <ds:CanonicalizationMethod Algorithm="http://www.w3.org/2006/12/xml-c14n11"/>` + "\n" +
		`                            <ds:SignatureMethod Algorithm="http://www.w3.org/2001/04/xmldsig-more#ecdsa-sha256"/>` + "\n" +
		`                            <ds:Reference Id="invoiceSignedData" URI="">` + "\n" +
		"                                <ds:Transforms>\n" +
		`                                    <ds:Transform Algorithm="http://www.w3.org/TR/1999/REC-xpath-19991116">` + "\n" +
		"                                        <ds:XPath>not(//ancestor-or-self::ext:UBLExtensions)</ds:XPath>\n" +
		"                                    </ds:Transform>\n" +
		`                                    <ds:Transform Algorithm="http://www.w3.org/TR/1999/REC-xpath-19991116">` + "\n" +
		"                                        <ds:XPath>not(//ancestor-or-self::cac:Signature)</ds:XPath>\n" +
		"                                    </ds:Transform>\n" +
		`                                    <ds:Transform Algorithm="http://www.w3.org/TR/1999/REC-xpath-19991116">` + "\n" +
		"                                        <ds:XPath>not(//ancestor-or-self::cac:AdditionalDocumentReference[cbc:ID='QR'])</ds:XPath>\n" +
		"                                    </ds:Transform>\n" +
		`                                    <ds:Transform Algorithm="http://www.w3.org/2006/12/xml-c14n11"/>` + "\n" +
		"                                </ds:Transforms>\n" +
		`                                <ds:DigestMethod Algorithm="http://www.w3.org/2001/04/xmlenc#sha256"/>` + "\n" +
		"                                <ds:DigestValue>" + invoiceHash + "</ds:DigestValue>\n" +
		"                            </ds:Reference>\n" +
		`                            <ds:Reference Type="http://www.w3.org/2000/09/xmldsig#SignatureProperties" URI="#xadesSignedProperties">` + "\n" +
		`                                <ds:DigestMethod Algorithm="http://www.w3.org/2001/04/xmlenc#sha256"/>` + "\n" +
		"                                <ds:DigestValue>" + signedPropsHash + "</ds:DigestValue>\n" +
		"                            </ds:Reference>\n" +
		"                        </ds:SignedInfo>\n" +
		"                        <ds:SignatureValue>" + signature + "</ds:SignatureValue>\n" +
		"                        <ds:KeyInfo>\n" +
		"                            <ds:X509Data>\n" +
		"                                <ds:X509Certificate>" + c.CertificateBase64 + "</ds:X509Certificate>\n" +
		"                            </ds:X509Data>\n" +
		"                        </ds:KeyInfo>\n" +
		"                        <ds:Object>\n" +
		`                            <xades:QualifyingProperties xmlns:xades="http://uri.etsi.org/01903/v1.3.2#" Target="signature">` + "\n" +
		"                                " + signedProps + "\n" +
		"                            </xades:QualifyingProperties>\n" +
		"                        </ds:Object>\n" +
		"                    </ds:Signature>\n" +
		"                </sac:SignatureInformation>\n" +
		"            </sig:UBLDocumentSignatures>\n" +
		"        </ext:ExtensionContent>\n" +
		"    </ext:UBLExtension>\n" +
		"</ext:UBLExtensions>"
}
