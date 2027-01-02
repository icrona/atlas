package bank

import "testing"

func TestSlice11VirtualAccountNumbers(t *testing.T) {
	for number, want := range map[string]bool{
		"9900000000000010":  true,
		"9900123456789017":  true,
		"9900000000000011":  false, // wrong check digit
		"9800000000000012":  false, // wrong prefix, right check digit
		"990000000000010":   false,
		"99000000000000100": false,
		"99000000000000a0":  false,
		"":                  false,
	} {
		if got := ValidVirtualAccount(number); got != want {
			t.Errorf("%q: %v, want %v", number, got, want)
		}
	}
}
