// Package app holds the use cases of edge-api and the ports they call.
package app

import (
	"context"
	"errors"
	"time"

	"github.com/icrona/atlas/services/edge-api/internal/domain"
)

// RequestDeadline is the time edge-api gives a request, and with it each call to another service.
const RequestDeadline = 3 * time.Second

// The ways a call to the ledger can fail that a caller can act on. Any other error is a defect.
var (
	ErrNotFound         = errors.New("not found")
	ErrInvalidArgument  = errors.New("invalid argument")
	ErrUnavailable      = errors.New("unavailable")
	ErrDeadlineExceeded = errors.New("deadline exceeded")
	ErrOverloaded       = errors.New("overloaded")
)

// Ledger is the port to the ledger service.
type Ledger interface {
	Balance(ctx context.Context, accountID string) (domain.Account, error)
}

// Balances reads account balances.
type Balances struct {
	ledger Ledger
}

// NewBalances returns the use case on top of a ledger.
func NewBalances(ledger Ledger) *Balances {
	return &Balances{ledger: ledger}
}

// Get returns one account. The deadline travels with the call, so the ledger can refuse work nobody waits for.
func (b *Balances) Get(ctx context.Context, accountID string) (domain.Account, error) {
	ctx, cancel := context.WithTimeout(ctx, RequestDeadline)
	defer cancel()
	return b.ledger.Balance(ctx, accountID)
}
