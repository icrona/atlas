package app

import (
	"time"

	"github.com/icrona/atlas/services/edge-api/internal/domain"
)

// BankSignature checks the bank's calls. The bank signs as a marketplace does, with its own secret and its message id
// in the key's place.
type BankSignature struct {
	secret []byte
	now    func() time.Time
}

// NewBankSignature checks against the secret shared with the bank.
func NewBankSignature(secret []byte, now func() time.Time) *BankSignature {
	return &BankSignature{secret: secret, now: now}
}

// Verify checks a call of the bank over its raw bytes. A message id with a dot is refused before the signature: the
// signed string could then be read two ways.
func (b *BankSignature) Verify(r SignedRequest, messageID string) error {
	signature, err := r.parse(b.now())
	if err != nil {
		return err
	}
	if !domain.ValidSlot(messageID) {
		return &SlotError{Header: "Bank-Message-Id"}
	}
	if len(b.secret) == 0 || !signature.Verify(b.secret, r.message(messageID)) {
		return refused("the signature does not match")
	}
	return nil
}
