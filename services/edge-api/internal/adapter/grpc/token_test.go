package grpcadapter

import (
	"crypto/ed25519"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"os"
	"reflect"
	"strings"
	"testing"
	"time"
)

var testPublic, testKey, _ = ed25519.GenerateKey(nil)

// read checks the signature and returns the header and the claims.
func read(t *testing.T, public ed25519.PublicKey, token string) (map[string]any, map[string]any) {
	t.Helper()
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		t.Fatalf("not a compact token: %q", token)
	}
	decoded := make([][]byte, 3)
	for i, part := range parts {
		raw, err := base64.RawURLEncoding.DecodeString(part)
		if err != nil {
			t.Fatal(err)
		}
		decoded[i] = raw
	}
	if !ed25519.Verify(public, []byte(parts[0]+"."+parts[1]), decoded[2]) {
		t.Fatal("bad signature")
	}
	var header, body map[string]any
	if err := json.Unmarshal(decoded[0], &header); err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(decoded[1], &body); err != nil {
		t.Fatal(err)
	}
	return header, body
}

func TestTheTokenSaysWhoCallsAndLivesSixtySeconds(t *testing.T) {
	token, err := signToken(testKey, time.Unix(1_800_000_000, 900_000_000))
	if err != nil {
		t.Fatal(err)
	}

	header, body := read(t, testPublic, token)

	if want := map[string]any{"alg": "EdDSA", "typ": "JWT"}; !reflect.DeepEqual(header, want) {
		t.Errorf("header %v", header)
	}
	want := map[string]any{
		"iss": "edge-api", "aud": "ledger", "sub": "dev-route", "role": "ops_admin", "scope": "platform",
		"iat": 1_800_000_000.0, "exp": 1_800_000_060.0,
	}
	if !reflect.DeepEqual(body, want) {
		t.Errorf("claims %v", body)
	}
}

// devEnv reads one value of the committed development settings.
func devEnv(t *testing.T, name string) string {
	t.Helper()
	raw, err := os.ReadFile("../../../../../infra/compose/dev.env")
	if err != nil {
		t.Fatal(err)
	}
	for _, line := range strings.Split(string(raw), "\n") {
		if value, ok := strings.CutPrefix(line, name+"="); ok {
			return value
		}
	}
	t.Fatalf("no %s", name)
	return ""
}

// The ledger's TokenVerifierTest accepts this same text with the public key of dev.env: the two services agree on the
// form of a token and the two halves of the committed pair belong together. Ed25519 signs the same input the same way.
const goldenToken = "eyJhbGciOiJFZERTQSIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJlZGdlLWFwaSIsImF1ZCI6ImxlZGdlciIsInN1YiI6ImRldi1yb3V0ZSIsInJvbGUiOiJvcHNfYWRtaW4iLCJzY29wZSI6InBsYXRmb3JtIiwiaWF0IjoxODAwMDAwMDAwLCJleHAiOjE4MDAwMDAwNjB9.uwc1rjqzmNDA5fN8dNWvwXVeCN8yEKNVjpdilW3vbnZGTshTxSy1vTVGu580XKY1g3LRth1P0XCdzg2IkhPlCw" //nolint:gosec // A token of a past day, signed with the public development key.

func TestTheTokenIsTheOneTheLedgerAccepts(t *testing.T) {
	der, err := base64.StdEncoding.DecodeString(devEnv(t, "EDGE_API_TOKEN_PRIVATE_KEY"))
	if err != nil {
		t.Fatal(err)
	}
	key, err := x509.ParsePKCS8PrivateKey(der)
	if err != nil {
		t.Fatal(err)
	}

	token, err := signToken(key.(ed25519.PrivateKey), time.Unix(1_800_000_000, 0))
	if err != nil {
		t.Fatal(err)
	}

	if token != goldenToken {
		t.Errorf("got %s", token)
	}
}
