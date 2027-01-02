// Package internaltoken signs the token that one Atlas service sends to another (architecture, section 3.2): a JWT
// signed with EdDSA over Ed25519. Signing is three lines of base64 and a signature, so the standard library does it.
package internaltoken

import (
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"time"
)

// Lifetime is short because a captured token is not bound to its request (threat 28).
const Lifetime = 60 * time.Second

const header = `{"alg":"EdDSA","typ":"JWT"}` //nolint:gosec // The public header of every token.

// Claims are what differs between two tokens of one service. The values are the service's: the library has no list of
// roles or receivers.
type Claims struct {
	// Audience is the one service that is called.
	Audience string
	Subject  string
	Role     string
	Scope    string
}

type payload struct {
	Issuer    string `json:"iss"`
	Audience  string `json:"aud"`
	Subject   string `json:"sub"`
	Role      string `json:"role"`
	Scope     string `json:"scope"`
	IssuedAt  int64  `json:"iat"`
	ExpiresAt int64  `json:"exp"`
}

// Signer signs the tokens of one service.
type Signer struct {
	issuer string
	key    ed25519.PrivateKey
}

// NewSigner returns the signer of the service named issuer.
func NewSigner(issuer string, key ed25519.PrivateKey) Signer {
	return Signer{issuer: issuer, key: key}
}

// Sign returns a new token, valid from now for Lifetime. Every claim must be set: a receiver refuses a token without
// one, and an empty value here is a mistake of the caller.
func (s Signer) Sign(c Claims, now time.Time) (string, error) {
	if s.issuer == "" || c.Audience == "" || c.Subject == "" || c.Role == "" || c.Scope == "" {
		return "", errors.New("token claims: issuer, audience, subject, role and scope are all required")
	}
	if len(s.key) != ed25519.PrivateKeySize {
		return "", errors.New("token key: not an Ed25519 private key")
	}
	issued := now.Unix()
	body, err := json.Marshal(payload{
		Issuer: s.issuer, Audience: c.Audience, Subject: c.Subject, Role: c.Role, Scope: c.Scope,
		IssuedAt: issued, ExpiresAt: issued + int64(Lifetime/time.Second),
	})
	if err != nil {
		return "", fmt.Errorf("token claims: %w", err)
	}
	encode := base64.RawURLEncoding.EncodeToString
	input := encode([]byte(header)) + "." + encode(body)
	return input + "." + encode(ed25519.Sign(s.key, []byte(input))), nil
}
