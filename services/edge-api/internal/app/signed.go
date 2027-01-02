package app

import (
	"errors"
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

// Refusal is why a request did not get through. The log takes its reason and its key id from here, and nothing from
// the request's headers.
type Refusal struct {
	// Reason is one of the fixed texts of this package.
	Reason string
	// KeyID is the id on the key's row. It is empty when no key was found.
	KeyID string
	cause error
}

func (r *Refusal) Error() string { return r.cause.Error() + ": " + r.Reason }

// Unwrap says which answer the caller gets.
func (r *Refusal) Unwrap() error { return r.cause }

// refused refuses a signature before any key was found.
func refused(reason string) error { return &Refusal{Reason: reason, cause: ErrInvalidSignature} }

// refusedKey refuses the signature of a key that was found.
func refusedKey(reason string, key KeyRecord) error {
	return &Refusal{Reason: reason, KeyID: key.KeyID, cause: ErrInvalidSignature}
}
