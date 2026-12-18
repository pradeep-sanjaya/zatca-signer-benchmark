package zatca

import (
	"encoding/base64"
	"fmt"
)

// QR encodes the ZATCA TLV payload (1-byte tag, 1-byte length) and base64s it.
func QR(values ...[]byte) (string, error) {
	n := 0
	for _, v := range values {
		n += 2 + len(v)
	}
	out := make([]byte, 0, n)
	for i, v := range values {
		if len(v) > 255 {
			return "", fmt.Errorf("QR tag %d exceeds 255 bytes", i+1)
		}
		out = append(out, byte(i+1), byte(len(v)))
		out = append(out, v...)
	}
	return base64.StdEncoding.EncodeToString(out), nil
}
