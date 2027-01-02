package grpcadapter

import (
	"crypto/ed25519"
	"time"

	"github.com/icrona/atlas/libs/go/internaltoken"
)

// The dev route has no signed-in user. It is an operator's route (architecture, section 2.4), so it reads with the
// platform scope and the role that the route will require.
const (
	tokenIssuer   = "edge-api"
	tokenAudience = "ledger"
	devSubject    = "dev-route"
	devRole       = "ops_admin"
	scopeAll      = "platform"
)

// signToken returns a new token for one call of the dev route.
func signToken(key ed25519.PrivateKey, now time.Time) (string, error) {
	return internaltoken.NewSigner(tokenIssuer, key).Sign(internaltoken.Claims{
		Audience: tokenAudience, Subject: devSubject, Role: devRole, Scope: scopeAll,
	}, now)
}
