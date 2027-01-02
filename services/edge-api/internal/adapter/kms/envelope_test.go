package kms

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"testing"

	"github.com/aws/aws-sdk-go-v2/aws"
	awskms "github.com/aws/aws-sdk-go-v2/service/kms"

	"github.com/icrona/atlas/services/edge-api/internal/app"
)

// fake keeps the data keys it gave out and wraps each as its number.
type fake struct {
	keys [][]byte
	down bool
}

func (f *fake) GenerateDataKey(_ context.Context, in *awskms.GenerateDataKeyInput, _ ...func(*awskms.Options),
) (*awskms.GenerateDataKeyOutput, error) {
	if f.down || aws.ToString(in.KeyId) != "alias/x" {
		return nil, errors.New("down")
	}
	key := make([]byte, 32)
	_, _ = rand.Read(key)
	f.keys = append(f.keys, bytes.Clone(key))
	return &awskms.GenerateDataKeyOutput{Plaintext: key, CiphertextBlob: []byte{byte(len(f.keys) - 1)}}, nil //nolint:gosec // A test makes a handful.
}

func (f *fake) Decrypt(_ context.Context, in *awskms.DecryptInput, _ ...func(*awskms.Options),
) (*awskms.DecryptOutput, error) {
	if f.down || aws.ToString(in.KeyId) != "alias/x" {
		return nil, errors.New("down, or not the configured key")
	}
	return &awskms.DecryptOutput{Plaintext: bytes.Clone(f.keys[in.CiphertextBlob[0]])}, nil
}

func TestSlice8AStoredSecretOpensOnlyWithItsContextAndUnchanged(t *testing.T) {
	ctx := context.Background()
	kms := &fake{}
	envelope := New(kms, "alias/x")
	secret := []byte("a signing secret")

	sealed, err := envelope.Seal(ctx, secret, "key-1")
	if err != nil {
		t.Fatal(err)
	}
	again, err := envelope.Seal(ctx, secret, "key-1")
	if err != nil || bytes.Equal(sealed, again) || sealed[0] != formatVersion || bytes.Contains(sealed, secret) {
		t.Fatalf("stored form: %x, %v", sealed, err)
	}
	if len(kms.keys) != 2 || bytes.Equal(kms.keys[0], kms.keys[1]) {
		t.Error("two values share a data key")
	}
	if got, err := envelope.Open(ctx, sealed, "key-1"); err != nil || !bytes.Equal(got, secret) {
		t.Errorf("Open = %q, %v", got, err)
	}
	if _, err := envelope.Open(ctx, sealed, "key-2"); err == nil {
		t.Error("another context opens it")
	}
	changed := bytes.Clone(sealed)
	changed[len(changed)-1] ^= 1
	for name, bad := range map[string][]byte{
		"changed": changed, "another version": append([]byte{9}, sealed[1:]...), "empty": nil, "cut": sealed[:4],
		"cut after the key": sealed[:6],
	} {
		if _, err := envelope.Open(ctx, bad, "key-1"); err == nil {
			t.Errorf("%s opens", name)
		}
	}
	kms.down = true
	if _, err := envelope.Seal(ctx, secret, "key-1"); !errors.Is(err, app.ErrUnavailable) {
		t.Errorf("Seal with KMS down: %v", err)
	}
	if _, err := envelope.Open(ctx, sealed, "key-1"); !errors.Is(err, app.ErrUnavailable) {
		t.Errorf("Open with KMS down: %v", err)
	}
}
