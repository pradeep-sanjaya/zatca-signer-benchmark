package zatca

import (
	"encoding/json"
	"math/big"
	"os"
	"path/filepath"
	"testing"
)

const root = "../../.."

func loadCreds(t *testing.T) *Credentials {
	t.Helper()
	cert, err := os.ReadFile(filepath.Join(root, "keys/dev/cert.pem"))
	if err != nil {
		t.Fatal(err)
	}
	key, err := os.ReadFile(filepath.Join(root, "keys/dev/private-key.pem"))
	if err != nil {
		t.Fatal(err)
	}
	c, err := LoadCredentials("egs-1", cert, key)
	if err != nil {
		t.Fatal(err)
	}
	return c
}

// The golden files were produced by the Spring Boot implementation (fresh chain, fixed signing time).
// Reproducing them byte-for-byte proves this implementation follows the same spec exactly.
func TestReproducesGoldenFiles(t *testing.T) {
	creds := loadCreds(t)
	pih := GenesisPIH
	for i, name := range []string{"invoice-basic", "invoice-mixed-vat", "credit-note"} {
		raw, err := os.ReadFile(filepath.Join(root, "spec/samples", name+".json"))
		if err != nil {
			t.Fatal(err)
		}
		var req SignRequest
		if err := json.Unmarshal(raw, &req); err != nil {
			t.Fatal(err)
		}
		c, err := Calculate(&req)
		if err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		s, err := SignInvoice(c, creds, BuildParts(c), int64(i+1), pih, "2026-12-18T14:30:06")
		if err != nil {
			t.Fatal(err)
		}
		golden, err := os.ReadFile(filepath.Join(root, "spec/golden", name+".xml"))
		if err != nil {
			t.Fatal(err)
		}
		if s.XML != string(golden) {
			a, b := s.XML, string(golden)
			n := 0
			for n < len(a) && n < len(b) && a[n] == b[n] {
				n++
			}
			lo := max(0, n-80)
			t.Fatalf("%s differs from golden at byte %d:\n got: %q\nwant: %q", name, n, a[lo:min(len(a), n+80)], b[lo:min(len(b), n+80)])
		}
		pih = s.InvoiceHash
	}
}

func TestValidationFields(t *testing.T) {
	raw, _ := os.ReadFile(filepath.Join(root, "spec/samples/invoice-basic.json"))
	var req SignRequest
	_ = json.Unmarshal(raw, &req)
	req.UUID = "nope"
	q := "0"
	req.Lines[0].Quantity = &q
	_, err := Calculate(&req)
	ve, ok := err.(*ValidationError)
	if !ok || len(ve.Errors) != 2 || ve.Errors[0].Field != "uuid" || ve.Errors[1].Field != "lines[0].quantity" {
		t.Fatalf("unexpected: %#v", err)
	}
}

func TestRounding(t *testing.T) {
	for _, tc := range []struct{ q, p, want string }{
		{"3.5", "12.99", "45.47"}, {"0.125", "8.00", "1.00"}, {"1", "0.005", ""}, {"0.000001", "0.50", "0.00"},
		{"2.5", "0.01", "0.03"}, {"999999999999.999999", "999999999999.99", "999999999999989999000000.00"},
	} {
		if tc.want == "" {
			continue
		}
		got := format(rescaleHalfUp(new(bigInt).Mul(parseDec(tc.q, 6), parseDec(tc.p, 2)), 6), 2)
		if got != tc.want {
			t.Errorf("%s x %s = %s, want %s", tc.q, tc.p, got, tc.want)
		}
	}
}

type bigInt = big.Int
