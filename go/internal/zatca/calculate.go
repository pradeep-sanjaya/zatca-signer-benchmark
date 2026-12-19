package zatca

import (
	"fmt"
	"math/big"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"
)

var (
	reVAT      = regexp.MustCompile(`^3[0-9]{13}3$`)
	reUUID     = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)
	reDate     = regexp.MustCompile(`^[0-9]{4}-[0-9]{2}-[0-9]{2}$`)
	reTime     = regexp.MustCompile(`^([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]$`)
	rePayment  = regexp.MustCompile(`^[0-9A-Za-z]{1,10}$`)
	reIDValue  = regexp.MustCompile(`^[0-9A-Za-z]{1,40}$`)
	reBuilding = regexp.MustCompile(`^[0-9]{4}$`)
	rePostal   = regexp.MustCompile(`^[0-9]{5}$`)
	reQty      = regexp.MustCompile(`^[0-9]{1,12}(\.[0-9]{1,6})?$`)
	rePrice    = regexp.MustCompile(`^[0-9]{1,12}(\.[0-9]{1,2})?$`)
	reRate     = regexp.MustCompile(`^[0-9]{1,3}(\.[0-9]{1,2})?$`)
	reDecimal  = regexp.MustCompile(`^[+-]?[0-9]+(\.[0-9]+)?$`)
	schemes    = map[string]bool{"CRN": true, "MOM": true, "MLS": true, "700": true, "SAG": true, "OTH": true}
	categories = map[string]bool{"S": true, "Z": true, "E": true, "O": true}
)

const maxLines = 1000

// ValidationError carries every failing field (HTTP 400).
type ValidationError struct{ Errors []FieldError }

func (e *ValidationError) Error() string { return fmt.Sprintf("%d field(s) invalid", len(e.Errors)) }

// TotalsMismatch is a business-rule failure (HTTP 422).
type TotalsMismatch struct{ Errors []FieldError }

func (e *TotalsMismatch) Error() string { return "expected totals differ from the computed totals" }

type errs []FieldError

func (e *errs) add(field, msg string) { *e = append(*e, FieldError{field, msg}) }

func blank(s string) bool { return strings.TrimSpace(s) == "" }

func (e *errs) required(field, v string) bool {
	if blank(v) {
		e.add(field, "is required")
		return false
	}
	return true
}

func (e *errs) xmlSafe(field string, v *string) {
	if v == nil {
		return
	}
	for _, c := range *v {
		ok := c == 0x9 || c == 0xA || c == 0xD || (c >= 0x20 && c <= 0xD7FF) ||
			(c >= 0xE000 && c <= 0xFFFD) || (c >= 0x10000 && c <= 0x10FFFF)
		if !ok {
			e.add(field, "contains a character not allowed in XML")
			return
		}
	}
}

func deref(p *string) string {
	if p == nil {
		return ""
	}
	return *p
}

// Calculate validates the request and computes all amounts (spec "Validation" + "Calculation").
func Calculate(r *SignRequest) (*Calculated, error) {
	var e errs
	if r.DeviceID != nil && blank(*r.DeviceID) {
		e.add("deviceId", "must not be blank (omit it to use the auto pool)")
	}
	if e.required("uuid", r.UUID) && !reUUID.MatchString(r.UUID) {
		e.add("uuid", "must be a UUID")
	}
	if e.required("invoiceNumber", r.InvoiceNumber) && utf8.RuneCountInString(r.InvoiceNumber) > 127 {
		e.add("invoiceNumber", "must be at most 127 characters")
	}
	e.xmlSafe("invoiceNumber", &r.InvoiceNumber)

	docType := "INVOICE"
	if r.DocumentType != nil {
		if _, ok := docTypeCodes[*r.DocumentType]; ok {
			docType = *r.DocumentType
		} else {
			e.add("documentType", "must be INVOICE, CREDIT_NOTE or DEBIT_NOTE")
		}
	}
	isNote := docType != "INVOICE"
	if e.required("issueDate", r.IssueDate) {
		if _, err := time.Parse("2006-01-02", r.IssueDate); !reDate.MatchString(r.IssueDate) || err != nil {
			e.add("issueDate", "must be a valid date YYYY-MM-DD")
		}
	}
	if e.required("issueTime", r.IssueTime) && !reTime.MatchString(r.IssueTime) {
		e.add("issueTime", "must be HH:mm:ss")
	}
	if r.Currency != nil && *r.Currency != "SAR" {
		e.add("currency", "only SAR is supported")
	}
	payment := "10"
	if r.PaymentMeansCode != nil {
		payment = *r.PaymentMeansCode
	}
	if !rePayment.MatchString(payment) {
		e.add("paymentMeansCode", "must match ^[0-9A-Za-z]{1,10}$")
	}
	var billingRef *string
	if r.BillingReference != nil {
		billingRef = r.BillingReference.InvoiceNumber
	}
	if isNote {
		e.required("billingReference.invoiceNumber", deref(billingRef))
		e.required("noteReason", deref(r.NoteReason))
	}
	e.xmlSafe("billingReference.invoiceNumber", billingRef)
	e.xmlSafe("noteReason", r.NoteReason)

	validateSeller(&e, r.Seller)
	validateBuyer(&e, r.Buyer)

	lines := r.Lines
	if len(lines) == 0 || len(lines) > maxLines {
		e.add("lines", fmt.Sprintf("must contain 1 to %d lines", maxLines))
		lines = nil
	}
	for i, l := range lines {
		validateLine(&e, fmt.Sprintf("lines[%d]", i), l)
	}
	if len(e) > 0 {
		return nil, &ValidationError{e}
	}

	c := &Calculated{
		DeviceID: deref(r.DeviceID), UUID: strings.ToLower(r.UUID), InvoiceNumber: r.InvoiceNumber,
		TypeCode: docTypeCodes[docType], IsNote: isNote, IssueDate: r.IssueDate, IssueTime: r.IssueTime,
		PaymentMeansCode: payment, BillingReference: deref(billingRef), Seller: r.Seller, Buyer: r.Buyer,
	}
	if isNote {
		c.NoteReason = deref(r.NoteReason)
	}
	compute(c, lines)
	if err := checkExpected(r.ExpectedTotals, c); err != nil {
		return nil, err
	}
	return c, nil
}

func compute(c *Calculated, lines []*Line) {
	type group struct {
		first   *Line
		rate2   *big.Int
		taxable *big.Int
	}
	groups := map[string]*group{}
	var order []string
	sumNet := new(big.Int)
	for i, l := range lines {
		q6 := parseDec(*l.Quantity, 6)
		p2 := parseDec(*l.UnitPrice, 2)
		r2 := parseDec(*l.VATRate, 2)
		net := rescaleHalfUp(new(big.Int).Mul(q6, p2), 6)  // scale 8 -> 2
		vat := rescaleHalfUp(new(big.Int).Mul(net, r2), 4) // (scale 4)/100 -> scale 2
		key := *l.VATCategory + "|" + format(r2, 2)
		g, ok := groups[key]
		if !ok {
			g = &group{first: l, rate2: r2, taxable: new(big.Int)}
			groups[key] = g
			order = append(order, key)
		}
		g.taxable.Add(g.taxable, net)
		sumNet.Add(sumNet, net)
		c.Lines = append(c.Lines, CalcLine{
			ID: i + 1, Name: l.Name, Quantity: format(q6, 6), UnitPrice: format(p2, 2),
			Net: format(net, 2), VAT: format(vat, 2), Gross: format(new(big.Int).Add(net, vat), 2),
			Category: *l.VATCategory, Rate: format(r2, 2),
		})
	}
	vatTotal := new(big.Int)
	for _, key := range order {
		g := groups[key]
		tax := rescaleHalfUp(new(big.Int).Mul(g.taxable, g.rate2), 4)
		vatTotal.Add(vatTotal, tax)
		st := Subtotal{Category: *g.first.VATCategory, Rate: format(g.rate2, 2),
			Taxable: format(g.taxable, 2), Tax: format(tax, 2)}
		if *g.first.VATCategory != "S" {
			st.ExemptionCode, st.ExemptionText = g.first.ExemptionReasonCode, g.first.ExemptionReason
		}
		c.Subtotals = append(c.Subtotals, st)
	}
	incl := new(big.Int).Add(sumNet, vatTotal)
	c.Totals = Totals{format(sumNet, 2), format(sumNet, 2), format(vatTotal, 2), format(incl, 2), format(incl, 2)}
	c.sums = [3]*big.Int{sumNet, vatTotal, incl}
}

func checkExpected(x *ExpectedTotals, c *Calculated) error {
	if x == nil {
		return nil
	}
	var e errs
	check := func(field string, exp *string, actual *big.Int, actualStr string) {
		if exp != nil && !decEqual(*exp, actual) {
			e.add(field, "expected "+*exp+" but computed "+actualStr)
		}
	}
	check("expectedTotals.taxExclusive", x.TaxExclusive, c.sums[0], c.Totals.TaxExclusive)
	check("expectedTotals.vatTotal", x.VATTotal, c.sums[1], c.Totals.VATTotal)
	check("expectedTotals.taxInclusive", x.TaxInclusive, c.sums[2], c.Totals.TaxInclusive)
	if len(e) > 0 {
		return &TotalsMismatch{e}
	}
	return nil
}

func validateSeller(e *errs, s *Seller) {
	if s == nil {
		e.add("seller", "is required")
		return
	}
	if e.required("seller.name", s.Name) && len(s.Name) > 255 {
		e.add("seller.name", "must be at most 255 UTF-8 bytes")
	}
	e.xmlSafe("seller.name", &s.Name)
	if e.required("seller.vatNumber", s.VATNumber) && !reVAT.MatchString(s.VATNumber) {
		e.add("seller.vatNumber", "must be 15 digits starting and ending with 3")
	}
	if id := s.Identification; id == nil {
		e.add("seller.identification", "is required")
	} else {
		if e.required("seller.identification.scheme", id.Scheme) && !schemes[id.Scheme] {
			e.add("seller.identification.scheme", "must be one of CRN MOM MLS 700 SAG OTH")
		}
		if e.required("seller.identification.value", id.Value) && !reIDValue.MatchString(id.Value) {
			e.add("seller.identification.value", "must match ^[0-9A-Za-z]{1,40}$")
		}
	}
	a := s.Address
	if a == nil {
		e.add("seller.address", "is required")
		return
	}
	e.required("seller.address.street", a.Street)
	e.xmlSafe("seller.address.street", &a.Street)
	e.required("seller.address.district", a.District)
	e.xmlSafe("seller.address.district", &a.District)
	e.required("seller.address.city", a.City)
	e.xmlSafe("seller.address.city", &a.City)
	if e.required("seller.address.buildingNumber", a.BuildingNumber) && !reBuilding.MatchString(a.BuildingNumber) {
		e.add("seller.address.buildingNumber", "must be 4 digits")
	}
	if e.required("seller.address.additionalNumber", a.AdditionalNumber) && !reBuilding.MatchString(a.AdditionalNumber) {
		e.add("seller.address.additionalNumber", "must be 4 digits")
	}
	if e.required("seller.address.postalZone", a.PostalZone) && !rePostal.MatchString(a.PostalZone) {
		e.add("seller.address.postalZone", "must be 5 digits")
	}
}

func validateBuyer(e *errs, b *Buyer) {
	if b == nil {
		return
	}
	e.required("buyer.name", b.Name)
	e.xmlSafe("buyer.name", &b.Name)
	if b.VATNumber != nil && !reVAT.MatchString(*b.VATNumber) {
		e.add("buyer.vatNumber", "must be 15 digits starting and ending with 3")
	}
}

func validateLine(e *errs, p string, l *Line) {
	if l == nil {
		e.add(p, "is required")
		return
	}
	e.required(p+".name", l.Name)
	e.xmlSafe(p+".name", &l.Name)
	if l.Quantity == nil || !reQty.MatchString(*l.Quantity) || parseDec(*l.Quantity, 6).Sign() <= 0 {
		e.add(p+".quantity", `must match ^[0-9]{1,12}(\.[0-9]{1,6})?$ and be > 0`)
	}
	if l.UnitPrice == nil || !rePrice.MatchString(*l.UnitPrice) {
		e.add(p+".unitPrice", `must match ^[0-9]{1,12}(\.[0-9]{1,2})?$`)
	}
	categoryOK := l.VATCategory != nil && categories[*l.VATCategory]
	if !categoryOK {
		e.add(p+".vatCategory", "must be S, Z, E or O")
	}
	if l.VATRate == nil || !reRate.MatchString(*l.VATRate) {
		e.add(p+".vatRate", `must match ^[0-9]{1,3}(\.[0-9]{1,2})?$`)
	} else if categoryOK {
		want := int64(0)
		if *l.VATCategory == "S" {
			want = 1500
		}
		if parseDec(*l.VATRate, 2).Int64() != want {
			e.add(p+".vatRate", fmt.Sprintf("must be %d for category %s", want/100, *l.VATCategory))
		}
	}
	if categoryOK && *l.VATCategory != "S" {
		e.required(p+".exemptionReasonCode", deref(l.ExemptionReasonCode))
		e.required(p+".exemptionReason", deref(l.ExemptionReason))
	}
	e.xmlSafe(p+".exemptionReasonCode", l.ExemptionReasonCode)
	e.xmlSafe(p+".exemptionReason", l.ExemptionReason)
}
