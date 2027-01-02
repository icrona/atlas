package app

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"log/slog"
	"sync"
	"time"

	"github.com/icrona/atlas/services/edge-api/internal/domain"
)

const (
	// secretLife is how long a decrypted secret stays in memory (ADR-0014).
	secretLife = 60 * time.Second
	// lastUsedStep keeps a busy key from writing its row on every request.
	lastUsedStep = time.Minute
)

// KeyRecord is what a signed request needs to know about its key.
type KeyRecord struct {
	KeyID            string
	MarketplaceID    string
	State            domain.KeyState
	MarketplaceState domain.MarketplaceState
	SealedSecret     []byte
	// LastUsedAt is the zero time for a key that was never used.
	LastUsedAt time.Time
}

// KeyReader reads keys for the signature check.
type KeyReader interface {
	// FindKey returns ErrNotFound for an unknown id.
	FindKey(ctx context.Context, keyID string) (KeyRecord, error)
	TouchKey(ctx context.Context, marketplaceID, keyID string) error
}

// Caller is who signed a request. The tenant comes from here and from nowhere else.
type Caller struct {
	MarketplaceID string
	KeyID         string
	// IdempotencyKey is the one that was signed. It is empty for a GET.
	IdempotencyKey string
}

// Authenticator checks the signature of a marketplace's request.
//
// The row of the key is read on every request, so that a revocation or a suspension counts at once. Only the decrypted
// secret is kept, and for no more than a minute.
type Authenticator struct {
	keys   KeyReader
	box    SecretBox
	now    func() time.Time
	logger *slog.Logger

	mu      sync.Mutex
	secrets map[string]*cachedSecret
}

type cachedSecret struct {
	sealed, secret []byte
	until          time.Time
	evict          *time.Timer
}

// NewAuthenticator wires the signature check. The clock is the instance's.
func NewAuthenticator(keys KeyReader, box SecretBox, now func() time.Time, logger *slog.Logger) *Authenticator {
	return &Authenticator{keys: keys, box: box, now: now, logger: logger, secrets: map[string]*cachedSecret{}}
}

// Authenticate checks a signed request of the marketplace that keyID names, and says who it is.
//
// idempotencyKey is the Idempotency-Key header. It is signed, except on a GET, whose place in the string is empty.
func (a *Authenticator) Authenticate(ctx context.Context, keyID, idempotencyKey string, r SignedRequest,
) (Caller, error) {
	command := r.Method != "GET" && r.Method != "HEAD"
	slot := ""
	if command {
		slot = idempotencyKey
	}

	signature, err := r.parse(a.now())
	if err != nil {
		return Caller{}, err
	}
	// A command without a key is signed with an empty place. Asking for the key is the next check, not this one.
	if slot != "" && !domain.ValidSlot(slot) {
		return Caller{}, &SlotError{Header: "Idempotency-Key"}
	}
	if !domain.ValidKeyID(keyID) {
		return Caller{}, refused("no key id")
	}
	key, err := a.keys.FindKey(ctx, keyID)
	if errors.Is(err, ErrNotFound) {
		return Caller{}, refused("unknown key")
	}
	if err != nil {
		return Caller{}, err
	}
	if key.State != domain.KeyActive {
		a.forget(keyID)
		return Caller{}, refused("revoked key")
	}
	secret, err := a.secret(ctx, key)
	if err != nil {
		return Caller{}, err
	}
	if !signature.Verify(secret, r.message(slot)) {
		return Caller{}, refused("the signature does not match")
	}
	// After the signature, so that only the holder of the secret learns of a suspension.
	if command && key.MarketplaceState == domain.MarketplaceSuspended {
		return Caller{}, ErrMarketplaceSuspended
	}
	if a.now().Sub(key.LastUsedAt) >= lastUsedStep {
		// The request is good whether or not this is written.
		if err := a.keys.TouchKey(ctx, key.MarketplaceID, keyID); err != nil {
			a.logger.WarnContext(ctx, "writing when a key was last used", "key_id", keyID, "error", err.Error())
		}
	}
	return Caller{MarketplaceID: key.MarketplaceID, KeyID: keyID, IdempotencyKey: slot}, nil
}

// secret returns a copy of the key's secret, from memory or from KMS.
func (a *Authenticator) secret(ctx context.Context, key KeyRecord) ([]byte, error) {
	a.mu.Lock()
	if c, ok := a.secrets[key.KeyID]; ok && a.now().Before(c.until) && bytes.Equal(c.sealed, key.SealedSecret) {
		secret := bytes.Clone(c.secret)
		a.mu.Unlock()
		return secret, nil
	}
	a.mu.Unlock()

	secret, err := a.box.Open(ctx, key.SealedSecret, key.KeyID)
	if err != nil {
		return nil, fmt.Errorf("decrypt the secret of %s: %w", key.KeyID, err)
	}

	a.mu.Lock()
	defer a.mu.Unlock()
	a.drop(key.KeyID)
	entry := &cachedSecret{sealed: key.SealedSecret, secret: bytes.Clone(secret), until: a.now().Add(secretLife)}
	// A timer as well as the check above: a secret that is not asked for again must leave memory too.
	entry.evict = time.AfterFunc(secretLife, func() {
		a.mu.Lock()
		defer a.mu.Unlock()
		if a.secrets[key.KeyID] == entry {
			a.drop(key.KeyID)
		}
	})
	a.secrets[key.KeyID] = entry
	return secret, nil
}

func (a *Authenticator) forget(keyID string) {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.drop(keyID)
}

// drop removes and overwrites a cached secret. The caller holds the lock.
func (a *Authenticator) drop(keyID string) {
	c, ok := a.secrets[keyID]
	if !ok {
		return
	}
	c.evict.Stop()
	clear(c.secret)
	delete(a.secrets, keyID)
}
