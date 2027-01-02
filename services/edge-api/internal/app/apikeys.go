package app

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/icrona/atlas/services/edge-api/internal/domain"
)

var (
	// ErrIdempotencyConflict is an idempotency key used again for a different request.
	ErrIdempotencyConflict = errors.New("the idempotency key belongs to another request")
	// ErrKeyLimit is a sixth active API key.
	ErrKeyLimit = errors.New("the marketplace has five active keys")
)

// APIKey is a key without its secret.
type APIKey struct {
	ID            string
	MarketplaceID string
	Name          string
	State         domain.KeyState
	CreatedBy     string
	CreatedAt     time.Time
}

// NewAPIKey is a key about to be stored.
type NewAPIKey struct {
	APIKey
	IdempotencyKey string
	RequestHash    []byte
	// SealedSecret is the secret, encrypted with the key id as additional data.
	SealedSecret []byte
}

// SecretBox encrypts a secret. The context is bound into the ciphertext: it opens only with the same one.
type SecretBox interface {
	Seal(ctx context.Context, secret []byte, context string) ([]byte, error)
	Open(ctx context.Context, sealed []byte, context string) ([]byte, error)
}

// KeyTransaction is the work of one transaction that creates a key.
type KeyTransaction interface {
	// LockMarketplace locks the marketplace's row, so that two transactions cannot both count four keys.
	LockMarketplace(ctx context.Context, marketplaceID string) (domain.MarketplaceState, error)
	// KeyByIdempotencyKey returns the key that an idempotency key created, with its request hash, or ErrNotFound.
	KeyByIdempotencyKey(ctx context.Context, marketplaceID, idempotencyKey string) (APIKey, []byte, error)
	CountActiveKeys(ctx context.Context, marketplaceID string) (int, error)
	InsertKey(ctx context.Context, key NewAPIKey) (APIKey, error)
	// ConfirmKey writes confirmed_at. It is committed before a repeat is answered.
	ConfirmKey(ctx context.Context, marketplaceID, keyID string) error
}

// KeyWriter runs a transaction that creates a key.
type KeyWriter interface {
	InKeyTransaction(ctx context.Context, work func(KeyTransaction) error) error
}

// CreateAPIKey makes a marketplace's credentials.
type CreateAPIKey struct {
	keys KeyWriter
	box  SecretBox
}

// NewCreateAPIKey wires the use case.
func NewCreateAPIKey(keys KeyWriter, box SecretBox) *CreateAPIKey {
	return &CreateAPIKey{keys: keys, box: box}
}

// CreateAPIKeyCommand is one instruction to create a key.
type CreateAPIKeyCommand struct {
	MarketplaceID  string
	IdempotencyKey string
	RequestHash    []byte
	Name           string
	CreatedBy      string
}

// CreatedAPIKey is the answer. Secret is shown once: a repeat has none.
type CreatedAPIKey struct {
	APIKey
	Secret string
}

// Do creates the key, or returns the one that this idempotency key already created.
func (c *CreateAPIKey) Do(ctx context.Context, command CreateAPIKeyCommand) (CreatedAPIKey, error) {
	if !domain.ValidSlot(command.IdempotencyKey) {
		return CreatedAPIKey{}, &SlotError{Header: "Idempotency-Key"}
	}
	if err := domain.ValidKeyName(command.Name); err != nil {
		return CreatedAPIKey{}, err
	}
	keyID, secret := domain.NewKeyID(), domain.NewSecret()
	// Before the transaction: no database connection is held while KMS is called.
	sealed, err := c.box.Seal(ctx, []byte(secret), keyID)
	if err != nil {
		return CreatedAPIKey{}, fmt.Errorf("encrypt the secret: %w", err)
	}

	var answer CreatedAPIKey
	err = c.keys.InKeyTransaction(ctx, func(tx KeyTransaction) error {
		state, err := tx.LockMarketplace(ctx, command.MarketplaceID)
		if err != nil {
			return err
		}
		if state == domain.MarketplaceSuspended {
			return ErrMarketplaceSuspended
		}
		existing, hash, err := tx.KeyByIdempotencyKey(ctx, command.MarketplaceID, command.IdempotencyKey)
		switch {
		case err == nil:
			if !bytes.Equal(hash, command.RequestHash) {
				return ErrIdempotencyConflict
			}
			answer = CreatedAPIKey{APIKey: existing}
			return tx.ConfirmKey(ctx, command.MarketplaceID, existing.ID)
		case !errors.Is(err, ErrNotFound):
			return err
		}
		active, err := tx.CountActiveKeys(ctx, command.MarketplaceID)
		if err != nil {
			return err
		}
		if active >= domain.MaxActiveKeys {
			return ErrKeyLimit
		}
		stored, err := tx.InsertKey(ctx, NewAPIKey{
			APIKey: APIKey{
				ID: keyID, MarketplaceID: command.MarketplaceID, Name: command.Name,
				State: domain.KeyActive, CreatedBy: command.CreatedBy,
			},
			IdempotencyKey: command.IdempotencyKey, RequestHash: command.RequestHash, SealedSecret: sealed,
		})
		answer = CreatedAPIKey{APIKey: stored, Secret: secret}
		return err
	})
	if err != nil {
		return CreatedAPIKey{}, err
	}
	return answer, nil
}
