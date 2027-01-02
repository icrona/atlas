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
	// touchTimeout bounds that write, which no request waits for.
	touchTimeout = time.Second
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
	// opening holds the decryptions under way, so that a burst for one key makes one call to KMS.
	opening map[string]*opening
	// touching holds the keys whose last use is being written.
	touching map[string]bool
}

type opening struct {
	done chan struct{}
	err  error
}

type cachedSecret struct {
	sealed, secret []byte
	until          time.Time
	evict          *time.Timer
}

// NewAuthenticator wires the signature check. The clock is the instance's.
func NewAuthenticator(keys KeyReader, box SecretBox, now func() time.Time, logger *slog.Logger) *Authenticator {
	return &Authenticator{
		keys: keys, box: box, now: now, logger: logger,
		secrets: map[string]*cachedSecret{}, opening: map[string]*opening{}, touching: map[string]bool{},
	}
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
		return Caller{}, refusedKey("revoked key", key)
	}
	secret, err := a.secret(ctx, key)
	if err != nil {
		return Caller{}, err
	}
	// The copy of this request. The one in memory has its own minute.
	defer clear(secret)
	if !signature.Verify(secret, r.message(slot)) {
		return Caller{}, refusedKey("the signature does not match", key)
	}
	// After the signature, so that only the holder of the secret learns of a suspension.
	if command && key.MarketplaceState == domain.MarketplaceSuspended {
		return Caller{}, &Refusal{
			Reason: "the marketplace is suspended", KeyID: key.KeyID, cause: ErrMarketplaceSuspended,
		}
	}
	if a.now().Sub(key.LastUsedAt) >= lastUsedStep {
		a.touch(ctx, key.MarketplaceID, key.KeyID)
	}
	return Caller{MarketplaceID: key.MarketplaceID, KeyID: key.KeyID, IdempotencyKey: slot}, nil
}

// touch writes when a key was last used, beside the request: the request is good whether or not this is written, and
// does not wait for it.
func (a *Authenticator) touch(ctx context.Context, marketplaceID, keyID string) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.touching[keyID] {
		return
	}
	a.touching[keyID] = true
	ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), touchTimeout)
	go func() {
		defer cancel()
		if err := a.keys.TouchKey(ctx, marketplaceID, keyID); err != nil {
			a.logger.WarnContext(ctx, "writing when a key was last used", "key_id", keyID, "error", err.Error())
		}
		a.mu.Lock()
		defer a.mu.Unlock()
		delete(a.touching, keyID)
	}()
}

// secret returns a copy of the key's secret, from memory or from KMS.
func (a *Authenticator) secret(ctx context.Context, key KeyRecord) ([]byte, error) {
	for {
		a.mu.Lock()
		if c, ok := a.secrets[key.KeyID]; ok && a.now().Before(c.until) && bytes.Equal(c.sealed, key.SealedSecret) {
			secret := bytes.Clone(c.secret)
			a.mu.Unlock()
			return secret, nil
		}
		o, under := a.opening[key.KeyID]
		if !under {
			o = &opening{done: make(chan struct{})}
			a.opening[key.KeyID] = o
			// Others wait for this call, so the caller who started it cannot cancel it.
			shared, cancel := context.WithTimeout(context.WithoutCancel(ctx), RequestDeadline)
			go func() {
				defer cancel()
				a.open(shared, key, o)
			}()
		}
		a.mu.Unlock()

		select {
		case <-o.done:
			if o.err != nil {
				return nil, o.err
			}
		case <-ctx.Done():
			return nil, fmt.Errorf("%w: waiting for KMS: %w", ErrUnavailable, ctx.Err())
		}
	}
}

// open decrypts a secret into memory and wakes whoever waits for it.
func (a *Authenticator) open(ctx context.Context, key KeyRecord, o *opening) {
	secret, err := a.box.Open(ctx, key.SealedSecret, key.KeyID)

	a.mu.Lock()
	defer a.mu.Unlock()
	defer close(o.done)
	delete(a.opening, key.KeyID)
	if err != nil {
		o.err = fmt.Errorf("decrypt the secret of %s: %w", key.KeyID, err)
		return
	}
	a.drop(key.KeyID)
	entry := &cachedSecret{sealed: key.SealedSecret, secret: bytes.Clone(secret), until: a.now().Add(secretLife)}
	clear(secret)
	// A timer as well as the check above: a secret that is not asked for again must leave memory too.
	entry.evict = time.AfterFunc(secretLife, func() {
		a.mu.Lock()
		defer a.mu.Unlock()
		if a.secrets[key.KeyID] == entry {
			a.drop(key.KeyID)
		}
	})
	a.secrets[key.KeyID] = entry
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
