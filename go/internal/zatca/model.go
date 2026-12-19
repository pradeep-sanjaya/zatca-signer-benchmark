// Package zatca implements spec/API.md: validation, calculation, canonical UBL XML, XAdES signature and QR.
package zatca

import "math/big"

// SignRequest mirrors the JSON request. Pointers mark fields where "absent" and "empty" differ.
type SignRequest struct {
	DeviceID         *string           `json:"deviceId"` // nil = auto pool
	UUID             string            `json:"uuid"`
	InvoiceNumber    string            `json:"invoiceNumber"`
	DocumentType     *string           `json:"documentType"`
	IssueDate        string            `json:"issueDate"`
	IssueTime        string            `json:"issueTime"`
	Currency         *string           `json:"currency"`
	PaymentMeansCode *string           `json:"paymentMeansCode"`
	BillingReference *BillingReference `json:"billingReference"`
	NoteReason       *string           `json:"noteReason"`
	Seller           *Seller           `json:"seller"`
	Buyer            *Buyer            `json:"buyer"`
	Lines            []*Line           `json:"lines"`
	ExpectedTotals   *ExpectedTotals   `json:"expectedTotals"`
}

type BillingReference struct {
	InvoiceNumber *string `json:"invoiceNumber"`
}

type Seller struct {
	Name           string          `json:"name"`
	VATNumber      string          `json:"vatNumber"`
	Identification *Identification `json:"identification"`
	Address        *Address        `json:"address"`
}

type Identification struct {
	Scheme string `json:"scheme"`
	Value  string `json:"value"`
}

type Address struct {
	Street         string `json:"street"`
	BuildingNumber string `json:"buildingNumber"`
	// AdditionalNumber is the 4-digit additional number of the Saudi national address (KSA-23, BR-KSA-09/64).
	AdditionalNumber string `json:"additionalNumber"`
	District         string `json:"district"`
	City             string `json:"city"`
	PostalZone       string `json:"postalZone"`
}

type Buyer struct {
	Name      string  `json:"name"`
	VATNumber *string `json:"vatNumber"`
}

type Line struct {
	Name                string  `json:"name"`
	Quantity            *string `json:"quantity"`
	UnitPrice           *string `json:"unitPrice"`
	VATCategory         *string `json:"vatCategory"`
	VATRate             *string `json:"vatRate"`
	ExemptionReasonCode *string `json:"exemptionReasonCode"`
	ExemptionReason     *string `json:"exemptionReason"`
}

type ExpectedTotals struct {
	TaxExclusive *string `json:"taxExclusive"`
	VATTotal     *string `json:"vatTotal"`
	TaxInclusive *string `json:"taxInclusive"`
}

type FieldError struct {
	Field   string `json:"field"`
	Message string `json:"message"`
}

// DocumentType codes (UNTDID 1001).
var docTypeCodes = map[string]string{"INVOICE": "388", "CREDIT_NOTE": "381", "DEBIT_NOTE": "383"}

// Calculated is the validated request with every derived value formatted exactly as in the XML.
type Calculated struct {
	DeviceID         string // "" = pick from the auto pool
	UUID             string
	InvoiceNumber    string
	TypeCode         string
	IsNote           bool
	IssueDate        string
	IssueTime        string
	PaymentMeansCode string
	BillingReference string
	NoteReason       string
	Seller           *Seller
	Buyer            *Buyer
	Lines            []CalcLine
	Subtotals        []Subtotal
	Totals           Totals
	sums             [3]*big.Int // taxExclusive, vatTotal, taxInclusive at scale 2
}

type CalcLine struct {
	ID                                         int
	Name, Quantity, UnitPrice, Net, VAT, Gross string
	Category, Rate                             string
}

type Subtotal struct {
	Category, Rate, Taxable, Tax string
	ExemptionCode, ExemptionText *string
}

type Totals struct {
	LineExtension string `json:"lineExtension"`
	TaxExclusive  string `json:"taxExclusive"`
	VATTotal      string `json:"vatTotal"`
	TaxInclusive  string `json:"taxInclusive"`
	Payable       string `json:"payable"`
}
