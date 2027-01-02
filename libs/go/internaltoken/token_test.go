package internaltoken

import (
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestSlice8SignedTokenCarriesTheClaimsAndVerifies(t *testing.T) {
	public, private, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Unix(1_800_000_000, 0)
	token, err := NewSigner("svc-a", private).Sign(
		Claims{Audience: "svc-b", Subject: "someone", Role: "a-role", Scope: "a-scope"}, now)
	if err != nil {
		t.Fatal(err)
	}
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		t.Fatalf("token has %d parts", len(parts))
	}
	signature, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil || !ed25519.Verify(public, []byte(parts[0]+"."+parts[1]), signature) {
		t.Fatal("the signature does not verify")
	}
	body, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		t.Fatal(err)
	}
	var claims map[string]any
	if err := json.Unmarshal(body, &claims); err != nil {
		t.Fatal(err)
	}
	want := map[string]any{"iss": "svc-a", "aud": "svc-b", "sub": "someone", "role": "a-role", "scope": "a-scope",
		"iat": float64(1_800_000_000), "exp": float64(1_800_000_060)}
	for name, value := range want {
		if claims[name] != value {
			t.Errorf("%s is %v, want %v", name, claims[name], value)
		}
	}
}

func TestSlice8SignRefusesAnEmptyClaim(t *testing.T) {
	_, private, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	full := Claims{Audience: "a", Subject: "s", Role: "r", Scope: "c"}
	for name, claims := range map[string]Claims{
		"audience": {Subject: "s", Role: "r", Scope: "c"},
		"subject":  {Audience: "a", Role: "r", Scope: "c"},
		"role":     {Audience: "a", Subject: "s", Scope: "c"},
		"scope":    {Audience: "a", Subject: "s", Role: "r"},
	} {
		if _, err := NewSigner("i", private).Sign(claims, time.Now()); err == nil {
			t.Errorf("a token without %s was signed", name)
		}
	}
	if _, err := NewSigner("", private).Sign(full, time.Now()); err == nil {
		t.Error("a token without an issuer was signed")
	}
	if _, err := NewSigner("i", nil).Sign(full, time.Now()); err == nil {
		t.Error("a token was signed with no key")
	}
}
