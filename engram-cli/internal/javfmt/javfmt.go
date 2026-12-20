// Package javfmt renders numbers exactly as the Java CLI does: String.format
// %g, Double.toString, Float.toString and the exporters' Json.number. Go's
// %g differs (it strips trailing zeros and uses "+Inf"), so the Java forms
// are reimplemented from the shortest round-trip decimal digits.
package javfmt

import (
	"math"
	"math/big"
	"strconv"
	"strings"
)

// shortestDigits returns the shortest decimal digit string that round-trips,
// plus the decimal exponent of its first digit (value = d[0].d[1:] x 10^exp)
// and the sign. bitSize selects float32 vs float64 shortest digits.
func shortestDigits(f float64, bitSize int) (digits string, exp int, neg bool) {
	// Java renders the smallest subnormal with two digits (4.9E-324 /
	// 1.4E-45) where Go's shortest form is a single digit (5E-324 / 1E-45).
	if bitSize == 64 && math.Abs(f) == math.SmallestNonzeroFloat64 {
		return "49", -324, math.Signbit(f)
	}
	if bitSize == 32 && float32(math.Abs(f)) == math.SmallestNonzeroFloat32 {
		return "14", -45, math.Signbit(f)
	}
	s := strconv.FormatFloat(f, 'e', -1, bitSize)
	if strings.HasPrefix(s, "-") {
		neg = true
		s = s[1:]
	}
	ePos := strings.IndexByte(s, 'e')
	exp, _ = strconv.Atoi(s[ePos+1:])
	digits = strings.Replace(s[:ePos], ".", "", 1)
	return digits, exp, neg
}

func roundSigHalfUp(digits string, exp int, prec int) (string, int) {
	if len(digits) > prec {
		if digits[prec] >= '5' {
			keep := []byte(digits[:prec])
			i := prec - 1
			for i >= 0 && keep[i] == '9' {
				keep[i] = '0'
				i--
			}
			if i < 0 {
				return "1" + strings.Repeat("0", prec-1), exp + 1
			}
			keep[i]++
			return string(keep), exp
		}
		digits = digits[:prec]
	}
	if len(digits) < prec {
		digits += strings.Repeat("0", prec-len(digits))
	}
	return digits, exp
}

// FormatG renders f like Java's String.format("%.<prec>g", f): prec
// significant digits (half-up), trailing zeros kept, exponent form when the
// decimal exponent is < -4 or >= prec, with a signed at-least-two-digit
// exponent.
func FormatG(f float64, prec int) string {
	if math.IsNaN(f) {
		return "NaN"
	}
	if math.IsInf(f, 1) {
		return "Infinity"
	}
	if math.IsInf(f, -1) {
		return "-Infinity"
	}
	neg := math.Signbit(f)
	var d string
	var exp int
	if f == 0 {
		d, exp = strings.Repeat("0", prec), 0
	} else {
		digits, e, _ := shortestDigits(f, 64)
		d, exp = roundSigHalfUp(digits, e, prec)
	}
	var b strings.Builder
	if neg {
		b.WriteByte('-')
	}
	if exp < -4 || exp >= prec {
		b.WriteByte(d[0])
		b.WriteByte('.')
		b.WriteString(d[1:])
		b.WriteByte('e')
		if exp >= 0 {
			b.WriteByte('+')
		} else {
			b.WriteByte('-')
		}
		es := strconv.Itoa(abs(exp))
		if len(es) < 2 {
			es = "0" + es
		}
		b.WriteString(es)
		return b.String()
	}
	if exp >= 0 {
		intLen := exp + 1
		b.WriteString(d[:intLen])
		if intLen < len(d) {
			b.WriteByte('.')
			b.WriteString(d[intLen:])
		}
	} else {
		b.WriteString("0.")
		b.WriteString(strings.Repeat("0", -exp-1))
		b.WriteString(d)
	}
	return b.String()
}

// DoubleToString renders f like Java's Double.toString.
func DoubleToString(f float64) string {
	return floatToString(f, 64)
}

// FloatToString renders f like Java's Float.toString.
func FloatToString(f float32) string {
	return floatToString(float64(f), 32)
}

func floatToString(f float64, bitSize int) string {
	if math.IsNaN(f) {
		return "NaN"
	}
	if math.IsInf(f, 1) {
		return "Infinity"
	}
	if math.IsInf(f, -1) {
		return "-Infinity"
	}
	neg := math.Signbit(f)
	if f == 0 {
		if neg {
			return "-0.0"
		}
		return "0.0"
	}
	digits, exp, _ := shortestDigits(f, bitSize)
	var b strings.Builder
	if neg {
		b.WriteByte('-')
	}
	if exp >= -3 && exp <= 6 {
		// Decimal notation: 1e-3 <= |value| < 1e7.
		if exp >= 0 {
			if exp+1 >= len(digits) {
				b.WriteString(digits)
				b.WriteString(strings.Repeat("0", exp+1-len(digits)))
				b.WriteString(".0")
			} else {
				b.WriteString(digits[:exp+1])
				b.WriteByte('.')
				b.WriteString(digits[exp+1:])
			}
		} else {
			b.WriteString("0.")
			b.WriteString(strings.Repeat("0", -exp-1))
			b.WriteString(digits)
		}
		return b.String()
	}
	b.WriteByte(digits[0])
	b.WriteByte('.')
	if len(digits) > 1 {
		b.WriteString(digits[1:])
	} else {
		b.WriteByte('0')
	}
	b.WriteByte('E')
	b.WriteString(strconv.Itoa(exp))
	return b.String()
}

// JsonNumber renders a double like the Java exporters' Json.number(double):
// null for non-finite, integral values with abs < 1e15 as "<long>.0",
// otherwise Double.toString.
func JsonNumber(d float64) string {
	if math.IsNaN(d) || math.IsInf(d, 0) {
		return "null"
	}
	if d == math.RoundToEven(d) && math.Abs(d) < 1e15 {
		return strconv.FormatInt(int64(d), 10) + ".0"
	}
	return DoubleToString(d)
}

// FormatF renders f like Java's String.format("%rates.<prec>f", f): the
// canonical (shortest) decimal value rounded half-up to prec places --
// which differs from Go's %f on exact-half cases such as 2.675.
func FormatF(f float64, prec int) string {
	if math.IsNaN(f) {
		return "NaN"
	}
	if math.IsInf(f, 1) {
		return "Infinity"
	}
	if math.IsInf(f, -1) {
		return "-Infinity"
	}
	neg := math.Signbit(f)
	digits := "0"
	exp := 0
	if f != 0 {
		var e int
		digits, e, _ = shortestDigits(f, 64)
		exp = e
	}
	// value = digits * 10^(exp - len(digits) + 1); scale by 10^prec.
	mant, _ := new(big.Int).SetString(digits, 10)
	shift := exp - len(digits) + 1 + prec
	scaled := new(big.Int)
	if shift >= 0 {
		pow := new(big.Int).Exp(big.NewInt(10), big.NewInt(int64(shift)), nil)
		scaled.Mul(mant, pow)
	} else {
		div := new(big.Int).Exp(big.NewInt(10), big.NewInt(int64(-shift)), nil)
		q, r := new(big.Int).QuoRem(mant, div, new(big.Int))
		if new(big.Int).Mul(r, big.NewInt(2)).Cmp(div) >= 0 {
			q.Add(q, big.NewInt(1))
		}
		scaled = q
	}
	s := scaled.String()
	for len(s) <= prec {
		s = "0" + s
	}
	if prec > 0 {
		s = s[:len(s)-prec] + "." + s[len(s)-prec:]
	}
	if neg {
		return "-" + s
	}
	return s
}

func abs(i int) int {
	if i < 0 {
		return -i
	}
	return i
}
