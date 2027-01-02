// Package bank holds what the simulated bank knows: a buyer's transfer, the credit notification it causes, and the
// faults the bank can inject. It uses the standard library only.
package bank

import (
	"errors"
	"fmt"
	"regexp"
	"strings"
	"time"
)

// Currency is the only currency of the contract.
const Currency = "SGD"

// MaxDelaySeconds bounds the delay fault, so that a typing mistake cannot hold a notification for days.
const MaxDelaySeconds = 3600

// Money is a whole number of minor units and its currency, as in the contract.
type Money struct {
	Amount   int64  `json:"amount"`
	Currency string `json:"currency"`
}

// Transfer is a buyer's transfer in, as a caller of the simulator asks for it.
type Transfer struct {
	VirtualAccount string     `json:"virtual_account"`
	Amount         Money      `json:"amount"`
	SenderAccount  string     `json:"sender_account"`
	BankReference  string     `json:"bank_reference,omitempty"`
	ValueAt        *time.Time `json:"value_at,omitempty"`
	// RepeatReference is for tests of Atlas only. It sends a notification with a bank reference the bank has already
	// used, which a correct bank does not do.
	RepeatReference bool `json:"test_only_repeat_reference,omitempty"`
}

// CreditNotification is the body of POST /bank/v1/credit-notifications.
type CreditNotification struct {
	BankReference  string    `json:"bank_reference"`
	VirtualAccount string    `json:"virtual_account"`
	Amount         Money     `json:"amount"`
	SenderAccount  string    `json:"sender_account"`
	ValueAt        time.Time `json:"value_at"`
}

// Faults change how notifications are sent. They apply to notifications created while they are on.
type Faults struct {
	Duplicate    bool `json:"duplicate"`
	DelaySeconds int  `json:"delay_seconds"`
	ReverseOrder bool `json:"reverse_order"`
}

// InvalidError says which field is wrong. It never repeats the value: a value can be an account number.
type InvalidError struct{ Field, Reason string }

func (e InvalidError) Error() string { return fmt.Sprintf("%s %s", e.Field, e.Reason) }

var (
	// ErrReferenceConflict says that a bank reference already stands for another transfer.
	ErrReferenceConflict = errors.New("the bank reference belongs to a transfer with another body")
	// ErrUnknownReference says that there is no transfer whose bank reference could be repeated.
	ErrUnknownReference = errors.New("no transfer has this bank reference, so it cannot be repeated")

	referencePattern = regexp.MustCompile(`^[A-Za-z0-9-]{1,64}$`)
	// The contract asks for digits. The length is the longest account number of the international format.
	senderPattern = regexp.MustCompile(`^[0-9]{1,34}$`)
	digits16      = regexp.MustCompile(`^[0-9]{16}$`)
)

// Validate checks a transfer.
func (t Transfer) Validate() error {
	switch {
	case !ValidVirtualAccount(t.VirtualAccount):
		return InvalidError{"virtual_account", "must be 16 digits, start with 9900 and end with its check digit"}
	case t.Amount.Amount <= 0:
		return InvalidError{"amount.amount", "must be above zero, in minor units"}
	case t.Amount.Currency != Currency:
		return InvalidError{"amount.currency", "must be " + Currency}
	case !senderPattern.MatchString(t.SenderAccount):
		return InvalidError{"sender_account", "must be 1 to 34 digits"}
	case t.BankReference != "" && !referencePattern.MatchString(t.BankReference):
		return InvalidError{"bank_reference", "must be 1 to 64 letters, digits and -"}
	case t.RepeatReference && t.BankReference == "":
		return InvalidError{"bank_reference", "is needed with test_only_repeat_reference"}
	}
	return nil
}

// Same says whether two requests ask for the same transfer.
func (t Transfer) Same(other Transfer) bool {
	sameTime := t.ValueAt == nil && other.ValueAt == nil ||
		t.ValueAt != nil && other.ValueAt != nil && t.ValueAt.Equal(*other.ValueAt)
	return sameTime && t.VirtualAccount == other.VirtualAccount && t.Amount == other.Amount &&
		t.SenderAccount == other.SenderAccount && t.BankReference == other.BankReference
}

// Validate checks a set of faults.
func (f Faults) Validate() error {
	if f.DelaySeconds < 0 || f.DelaySeconds > MaxDelaySeconds {
		return InvalidError{"delay_seconds", fmt.Sprintf("must be from 0 to %d", MaxDelaySeconds)}
	}
	return nil
}

// ValidVirtualAccount says whether the number is well formed: 16 digits, the prefix 9900 and a Luhn check digit.
// Atlas assigns the numbers, so the bank knows no more about them than their form.
func ValidVirtualAccount(number string) bool {
	if !digits16.MatchString(number) || !strings.HasPrefix(number, "9900") {
		return false
	}
	sum := 0
	for i := range len(number) {
		d := int(number[len(number)-1-i] - '0')
		if i%2 == 1 {
			d *= 2
			if d > 9 {
				d -= 9
			}
		}
		sum += d
	}
	return sum%10 == 0
}
