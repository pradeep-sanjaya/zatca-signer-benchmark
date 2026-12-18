package zatca

import (
	"encoding/base64"
	"os"
	"strings"
	"testing"
)

// TestQRMatchesRealDeviceSample re-encodes the fields of a QR payload produced by another system and
// checks our encoder yields the identical bytes. Opt-in: ZATCA_QR_SAMPLE=/path/to/payload.txt
// (base64 text as scanned from the QR). Real payloads are never committed.
func TestQRMatchesRealDeviceSample(t *testing.T) {
	path := os.Getenv("ZATCA_QR_SAMPLE")
	if path == "" {
		t.Skip("set ZATCA_QR_SAMPLE to a scanned QR payload file")
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	want := strings.TrimSpace(string(raw))
	tlv, err := base64.StdEncoding.DecodeString(want)
	if err != nil {
		t.Fatal(err)
	}
	var values [][]byte
	for p := 0; p < len(tlv); {
		tag, n := int(tlv[p]), int(tlv[p+1])
		if tag != len(values)+1 {
			t.Fatalf("unexpected tag %d at offset %d", tag, p)
		}
		values = append(values, tlv[p+2:p+2+n])
		p += 2 + n
	}
	got, err := QR(values...)
	if err != nil {
		t.Fatal(err)
	}
	if got != want {
		t.Fatalf("re-encoded payload differs:\n got %s\nwant %s", got, want)
	}
	t.Logf("identical: %d tags, %d bytes", len(values), len(tlv))
}
