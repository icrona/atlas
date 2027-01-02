package app

import (
	"errors"
	"fmt"
	"time"

	"github.com/icrona/atlas/services/edge-api/internal/domain"
)

var (
	// ErrInvalidSignature is a missing, wrong or stale signature, or an unknown or revoked key. The text that wraps
	// it says which, for the log only: the caller gets one answer.
	ErrInvalidSignature = domain.ErrInvalidSignature
	// ErrMarketplaceSuspended refuses a command of a suspended marketplace.
	ErrMarketplaceSuspended = errors.New("the marketplace is suspended")
)

// SlotError is a header that may not fill the key's place in the signed string.
type SlotError struct{ Header string }

func (e *SlotError) Error() string {
	return e.Header + " must be 1 to 64 letters, digits, - and _"
}

// SignedRequest is what a signed call brought. Everything is as it was sent.
type SignedRequest struct {
	Method        string
	PathWithQuery string
	Signature     string
	Body          []byte
}

// parse reads the signature and checks its time, before anything is looked up.
func (r SignedRequest) parse(now time.Time) (domain.Signature, error) {
	signature, err := domain.ParseSignature(r.Signature)
	if err != nil {
		return signature, refused("no readable signature")
	}
	if !signature.Fresh(now) {
		return signature, refused("outside the time window")
	}
	return signature, nil
}

func (r SignedRequest) message(slot string) domain.SignedMessage {
	return domain.SignedMessage{Method: r.Method, PathWithQuery: r.PathWithQuery, Slot: slot, Body: r.Body}
}

// refused keeps why a signature was refused, for the log.
func refused(reason string) error {
	return fmt.Errorf("%w: %s", ErrInvalidSignature, reason)
}
