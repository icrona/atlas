package domain

import (
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"regexp"
	"unicode/utf8"
)

// A marketplace's credentials are a key id and a signing secret. The secret is never sent in a request: the caller
// signs with the bytes of the string shown at creation.

// The prefixes let a person and a secret scanner tell the two apart.
const (
	keyIDPrefix  = "atlak_"
	secretPrefix = "atlsk_"
)

// MaxActiveKeys is how many active keys a marketplace may have. Rotation needs two.
const MaxActiveKeys = 5

const maxKeyName = 200

var keyIDPattern = regexp.MustCompile("^" + keyIDPrefix + "[0-9a-f]{32}$")

// ErrInvalidKeyName is a name outside 1 to 200 characters.
var ErrInvalidKeyName = errors.New("the name of a key has 1 to 200 characters")

// ValidKeyID says whether a value has the form of a key id. Only such a value is looked up or logged: a caller who
// puts a secret in the header by mistake does not get it into a log.
func ValidKeyID(id string) bool {
	return keyIDPattern.MatchString(id)
}

// ValidKeyName checks the name a person gives a key.
func ValidKeyName(name string) error {
	if !utf8.ValidString(name) {
		return ErrInvalidKeyName
	}
	if n := utf8.RuneCountInString(name); n < 1 || n > maxKeyName {
		return ErrInvalidKeyName
	}
	return nil
}

// NewKeyID returns a random key id: 128 bits, so that ids cannot be guessed.
func NewKeyID() string {
	return keyIDPrefix + hex.EncodeToString(random(16))
}

// NewSecret returns a random signing secret of 256 bits, as text without a dot.
func NewSecret() string {
	return secretPrefix + base64.RawURLEncoding.EncodeToString(random(32))
}

// random reads n bytes. rand.Read never returns an error: it ends the process instead.
func random(n int) []byte {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return b
}
