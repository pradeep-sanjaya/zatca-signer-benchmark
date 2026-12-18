package zatca

import (
	"math/big"
	"strings"
)

// Fixed-point decimals as (big.Int, scale). Inputs are validated non-negative, so HALF_UP == round half away.

var bigTen = big.NewInt(10)

func pow10(n int) *big.Int { return new(big.Int).Exp(bigTen, big.NewInt(int64(n)), nil) }

// parseDec parses "123.45" (already regex-validated) into an integer scaled by 10^scale (scale >= fraction digits).
func parseDec(s string, scale int) *big.Int {
	intPart, frac, _ := strings.Cut(s, ".")
	frac += strings.Repeat("0", scale-len(frac))
	v, _ := new(big.Int).SetString(intPart+frac, 10)
	return v
}

// rescaleHalfUp divides a non-negative value by 10^drop, rounding half up.
func rescaleHalfUp(v *big.Int, drop int) *big.Int {
	if drop == 0 {
		return new(big.Int).Set(v)
	}
	d := pow10(drop)
	q, r := new(big.Int).QuoRem(v, d, new(big.Int))
	if r.Mul(r, big.NewInt(2)).Cmp(d) >= 0 {
		q.Add(q, big.NewInt(1))
	}
	return q
}

// format renders an integer scaled by 10^scale with exactly `scale` fraction digits.
func format(v *big.Int, scale int) string {
	s := v.String()
	if len(s) <= scale {
		s = strings.Repeat("0", scale-len(s)+1) + s
	}
	return s[:len(s)-scale] + "." + s[len(s)-scale:]
}

// decEqual compares a free-form decimal string with a scale-2 value (used for expectedTotals).
func decEqual(s string, v2 *big.Int) bool {
	if !reDecimal.MatchString(s) {
		return false
	}
	neg := strings.HasPrefix(s, "-")
	s = strings.TrimLeft(s, "+-")
	_, frac, _ := strings.Cut(s, ".")
	scale := len(frac)
	if scale < 2 {
		scale = 2
	}
	x := parseDec(s, scale)
	if neg {
		x.Neg(x)
	}
	y := new(big.Int).Mul(v2, pow10(scale-2))
	return x.Cmp(y) == 0
}
