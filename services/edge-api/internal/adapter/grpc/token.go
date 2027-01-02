package grpcadapter

import (
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"time"
)

// The internal token (architecture, section 3.2): a JWT signed with EdDSA over Ed25519. Signing one is three lines of
// base64 and a signature, so the standard library does it: edge-api never reads a token, which is where a library
// earns its place.
const (
	tokenHeader   = `{"alg":"EdDSA","typ":"JWT"}` //nolint:gosec // The public header of every token.
	tokenIssuer   = "edge-api"
	tokenAudience = "ledger"
	tokenLifetime = 60 * time.Second
)

// The dev route has no signed-in user. It is an operator's route (architecture, section 2.4), so it reads with the
// platform scope and the role that the route will require.
const (
	devSubject = "dev-route"
	devRole    = "ops_admin"
	scopeAll   = "platform"
)

type claims struct {
	Issuer    string `json:"iss"`
	Audience  string `json:"aud"`
	Subject   string `json:"sub"`
	Role      string `json:"role"`
	Scope     string `json:"scope"`
	IssuedAt  int64  `json:"iat"`
	ExpiresAt int64  `json:"exp"`
}

// signToken returns a new token for one call of the dev route.
func signToken(key ed25519.PrivateKey, now time.Time) (string, error) {
	issued := now.Unix()
	payload, err := json.Marshal(claims{
		Issuer:    tokenIssuer,
		Audience:  tokenAudience,
		Subject:   devSubject,
		Role:      devRole,
		Scope:     scopeAll,
		IssuedAt:  issued,
		ExpiresAt: issued + int64(tokenLifetime/time.Second),
	})
	if err != nil {
		return "", fmt.Errorf("token claims: %w", err)
	}
	encode := base64.RawURLEncoding.EncodeToString
	input := encode([]byte(tokenHeader)) + "." + encode(payload)
	return input + "." + encode(ed25519.Sign(key, []byte(input))), nil
}
