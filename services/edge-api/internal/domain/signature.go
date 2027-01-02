package domain

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// The signature scheme of the design (system design, section 1). One signed string serves the marketplace, the bank
// and the webhooks; only the fourth part differs.

// SignatureWindow is how far t may be from Atlas's clock, on either side.
const SignatureWindow = 5 * time.Minute

// maxSignatures allows the two secrets of a rotation and no more work than that.
const maxSignatures = 2

// ErrInvalidSignature is every way a signature can fail. One error, so that a caller cannot probe which it was.
var ErrInvalidSignature = errors.New("invalid signature")

// slotPattern has no dot, so that the signed string can be split in one way only, from the right.
var slotPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{1,64}$`)

// ValidSlot says whether a value may fill the key's place in the signed string: an Idempotency-Key, a bank message id
// or an event id.
func ValidSlot(value string) bool {
	return slotPattern.MatchString(value)
}

// SignedMessage is what a signature covers besides its time.
type SignedMessage struct {
	Method string
	// PathWithQuery is the request target exactly as it was sent.
	PathWithQuery string
	// Slot is the Idempotency-Key, the bank's message id, or empty for a GET.
	Slot string
	Body []byte
}

// Signature is the parsed value of the Atlas-Signature header.
type Signature struct {
	// timestamp is kept as it was sent: it is what was signed.
	timestamp string
	at        time.Time
	values    []string
}

// ParseSignature reads "t=<unix time>,v1=<hex>", with a second v1 during a rotation. Nothing else is accepted.
func ParseSignature(header string) (Signature, error) {
	parts := strings.Split(header, ",")
	if len(parts) < 2 || len(parts) > 1+maxSignatures {
		return Signature{}, ErrInvalidSignature
	}
	timestamp, ok := strings.CutPrefix(parts[0], "t=")
	if !ok || !digits(timestamp) {
		return Signature{}, ErrInvalidSignature
	}
	seconds, err := strconv.ParseInt(timestamp, 10, 64)
	if err != nil {
		return Signature{}, ErrInvalidSignature
	}
	s := Signature{timestamp: timestamp, at: time.Unix(seconds, 0)}
	for _, part := range parts[1:] {
		value, ok := strings.CutPrefix(part, "v1=")
		if !ok || !lowerHex(value, 2*sha256.Size) {
			return Signature{}, ErrInvalidSignature
		}
		s.values = append(s.values, value)
	}
	return s, nil
}

// Fresh says whether the time of signing is within the window around now. It is counted in whole seconds, as t is.
func (s Signature) Fresh(now time.Time) bool {
	age := now.Unix() - s.at.Unix()
	// A t far outside the window could overflow the subtraction, so the range is checked and not the absolute value.
	limit := int64(SignatureWindow / time.Second)
	return age >= -limit && age <= limit
}

// Verify says whether one of the signatures is the message's. The comparison takes the same time wherever the two
// differ.
func (s Signature) Verify(secret []byte, m SignedMessage) bool {
	want := []byte(sign(secret, s.timestamp, m))
	matched := false
	for _, value := range s.values {
		if hmac.Equal(want, []byte(value)) {
			matched = true
		}
	}
	return matched
}

// Sign returns the header value for a message signed at t.
func Sign(secret []byte, t time.Time, m SignedMessage) string {
	timestamp := strconv.FormatInt(t.Unix(), 10)
	return "t=" + timestamp + ",v1=" + sign(secret, timestamp, m)
}

// sign is hex(HMAC-SHA256(secret, "{t}.{METHOD}.{path with query}.{slot}.{SHA-256 of the body, hex}")).
func sign(secret []byte, timestamp string, m SignedMessage) string {
	body := sha256.Sum256(m.Body)
	mac := hmac.New(sha256.New, secret)
	// A hash never fails to take bytes.
	_, _ = mac.Write([]byte(strings.Join(
		[]string{timestamp, m.Method, m.PathWithQuery, m.Slot, hex.EncodeToString(body[:])}, ".")))
	return hex.EncodeToString(mac.Sum(nil))
}

func digits(s string) bool {
	return s != "" && strings.Trim(s, "0123456789") == ""
}

func lowerHex(s string, length int) bool {
	return len(s) == length && strings.Trim(s, "0123456789abcdef") == ""
}
