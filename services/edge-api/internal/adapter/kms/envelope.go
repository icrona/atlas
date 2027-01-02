// Package kms encrypts secrets before they are stored: a data key per value from KMS, and AES-256-GCM.
package kms

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"

	"github.com/aws/aws-sdk-go-v2/aws"
	awskms "github.com/aws/aws-sdk-go-v2/service/kms"
	"github.com/aws/aws-sdk-go-v2/service/kms/types"

	"github.com/icrona/atlas/services/edge-api/internal/app"
)

// The stored form: one byte of format version, two bytes with the length of the wrapped data key, the wrapped data
// key, the nonce, then the ciphertext with its tag.
const formatVersion = 1

// API is what the adapter needs of KMS.
type API interface {
	GenerateDataKey(context.Context, *awskms.GenerateDataKeyInput, ...func(*awskms.Options),
	) (*awskms.GenerateDataKeyOutput, error)
	Decrypt(context.Context, *awskms.DecryptInput, ...func(*awskms.Options)) (*awskms.DecryptOutput, error)
}

// Envelope is the secret box of app.SecretBox.
type Envelope struct {
	client API
	keyID  string
}

// New encrypts under the KMS key that keyID names: an id, an ARN or an alias.
func New(client API, keyID string) *Envelope {
	return &Envelope{client: client, keyID: keyID}
}

// Seal encrypts a secret. The context is the additional data: the result opens only with the same one.
func (e *Envelope) Seal(ctx context.Context, secret []byte, additional string) ([]byte, error) {
	key, err := e.client.GenerateDataKey(ctx, &awskms.GenerateDataKeyInput{
		KeyId: aws.String(e.keyID), KeySpec: types.DataKeySpecAes256,
	})
	if err != nil {
		return nil, fmt.Errorf("%w: KMS data key: %w", app.ErrUnavailable, err)
	}
	defer clear(key.Plaintext)
	gcm, err := newGCM(key.Plaintext)
	if err != nil {
		return nil, err
	}
	if len(key.CiphertextBlob) > 0xffff {
		return nil, errors.New("the wrapped data key is too long")
	}
	sealed := []byte{formatVersion}
	sealed = binary.BigEndian.AppendUint16(sealed, uint16(len(key.CiphertextBlob))) //nolint:gosec // Checked above.
	sealed = append(sealed, key.CiphertextBlob...)
	nonce := make([]byte, gcm.NonceSize())
	// rand.Read never returns an error. A data key encrypts one value, so a random nonce cannot repeat for it.
	_, _ = rand.Read(nonce)
	sealed = append(sealed, nonce...)
	return gcm.Seal(sealed, nonce, secret, []byte(additional)), nil
}

// Open decrypts what Seal made.
func (e *Envelope) Open(ctx context.Context, sealed []byte, additional string) ([]byte, error) {
	if len(sealed) < 3 || sealed[0] != formatVersion {
		return nil, errors.New("the stored secret has an unknown format")
	}
	wrapped := int(binary.BigEndian.Uint16(sealed[1:3]))
	rest := sealed[3:]
	if len(rest) < wrapped {
		return nil, errors.New("the stored secret is cut short")
	}
	key, err := e.client.Decrypt(ctx, &awskms.DecryptInput{CiphertextBlob: rest[:wrapped], KeyId: aws.String(e.keyID)})
	if err != nil {
		return nil, fmt.Errorf("%w: KMS decrypt: %w", app.ErrUnavailable, err)
	}
	defer clear(key.Plaintext)
	gcm, err := newGCM(key.Plaintext)
	if err != nil {
		return nil, err
	}
	rest = rest[wrapped:]
	if len(rest) < gcm.NonceSize() {
		return nil, errors.New("the stored secret is cut short")
	}
	secret, err := gcm.Open(nil, rest[:gcm.NonceSize()], rest[gcm.NonceSize():], []byte(additional))
	if err != nil {
		return nil, fmt.Errorf("decrypt the stored secret: %w", err)
	}
	return secret, nil
}

func newGCM(key []byte) (cipher.AEAD, error) {
	if len(key) != 32 {
		return nil, fmt.Errorf("the data key has %d bytes, not 32", len(key))
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(block)
}
