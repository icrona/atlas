package load

import (
	"crypto/ed25519"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"time"
)

// The internal token (architecture, section 3.2), signed as edge-api signs it. The load tool stands in for payments,
// which does not exist yet.
const (
	tokenHeader   = `{"alg":"EdDSA","typ":"JWT"}` //nolint:gosec // The public header of every token.
	tokenIssuer   = "payments"
	tokenAudience = "ledger"
	tokenSubject  = "loadgen"
	// A call that a service starts itself.
	tokenRole     = "service"
	tokenLifetime = 60 * time.Second
	platformScope = "platform"
)

type claims struct {
	Issuer        string `json:"iss"`
	Audience      string `json:"aud"`
	Subject       string `json:"sub"`
	Role          string `json:"role"`
	MarketplaceID string `json:"marketplace_id,omitempty"`
	Scope         string `json:"scope,omitempty"`
	IssuedAt      int64  `json:"iat"`
	ExpiresAt     int64  `json:"exp"`
}

// signToken returns a new token for one attempt of one call. With no marketplace it has the platform scope: the
// ledger accepts exactly one of the two.
func signToken(key ed25519.PrivateKey, marketplaceID string, now time.Time) (string, error) {
	issued := now.Unix()
	c := claims{
		Issuer:        tokenIssuer,
		Audience:      tokenAudience,
		Subject:       tokenSubject,
		Role:          tokenRole,
		MarketplaceID: marketplaceID,
		IssuedAt:      issued,
		ExpiresAt:     issued + int64(tokenLifetime/time.Second),
	}
	if marketplaceID == "" {
		c.Scope = platformScope
	}
	payload, err := json.Marshal(c)
	if err != nil {
		return "", fmt.Errorf("token claims: %w", err)
	}
	encode := base64.RawURLEncoding.EncodeToString
	input := encode([]byte(tokenHeader)) + "." + encode(payload)
	return input + "." + encode(ed25519.Sign(key, []byte(input))), nil
}

// ParseKey reads an Ed25519 private key, base64 of the DER (PKCS#8) form. The error never repeats the value.
func ParseKey(value string) (ed25519.PrivateKey, error) {
	der, err := base64.StdEncoding.DecodeString(value)
	if err == nil {
		var parsed any
		parsed, err = x509.ParsePKCS8PrivateKey(der)
		if key, ok := parsed.(ed25519.PrivateKey); err == nil && ok {
			return key, nil
		}
	}
	return nil, errors.New("not an Ed25519 private key in base64 DER")
}
