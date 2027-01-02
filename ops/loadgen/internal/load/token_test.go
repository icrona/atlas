package load

import (
	"os"
	"strings"
	"testing"
)

func TestTheDevelopmentKeyOfPaymentsCanBeRead(t *testing.T) {
	raw, err := os.ReadFile("../../../../infra/compose/dev.env")
	if err != nil {
		t.Fatal(err)
	}
	_, value, ok := strings.Cut(string(raw), "\nPAYMENTS_DEV_TOKEN_PRIVATE_KEY=")
	if !ok {
		t.Fatal("no key")
	}
	value, _, _ = strings.Cut(value, "\n")
	if _, err := ParseKey(value); err != nil {
		t.Fatal(err)
	}
}

func TestABadKeyIsNotRepeatedInTheError(t *testing.T) {
	_, err := ParseKey("c2VjcmV0")
	if err == nil || strings.Contains(err.Error(), "c2VjcmV0") {
		t.Fatal(err)
	}
}
