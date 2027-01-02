package app

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"testing"
	"testing/synctest"
	"time"

	"github.com/icrona/atlas/services/edge-api/internal/domain"
)

type oneKey struct {
	record  KeyRecord
	touched int
}

func (k *oneKey) FindKey(context.Context, string) (KeyRecord, error) { return k.record, nil }

func (k *oneKey) TouchKey(context.Context, string, string) error {
	k.touched++
	k.record.LastUsedAt = time.Now()
	return errors.New("not written")
}

// plainBox does not encrypt. It counts how often the secret was asked for.
type plainBox struct{ opened int }

func (b *plainBox) Seal(_ context.Context, secret []byte, _ string) ([]byte, error) {
	return secret, nil
}

func (b *plainBox) Open(_ context.Context, sealed []byte, _ string) ([]byte, error) {
	b.opened++
	return append([]byte(nil), sealed...), nil
}

// The clock and the timers of a synctest bubble are the test's.
func TestSlice8ADecryptedSecretStaysInMemoryForOneMinute(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		keys := &oneKey{record: KeyRecord{
			MarketplaceID: "m", State: domain.KeyActive, MarketplaceState: domain.MarketplaceActive,
			SealedSecret: []byte("secret"),
		}}
		box := &plainBox{}
		auth := NewAuthenticator(keys, box, time.Now, slog.New(slog.NewTextHandler(io.Discard, nil)))
		id := domain.NewKeyID()
		call := func() {
			t.Helper()
			keys.record.KeyID = id
			request := SignedRequest{Method: "GET", PathWithQuery: "/v1/sellers"}
			request.Signature = domain.Sign([]byte("secret"), time.Now(), request.message(""))
			// A failure to write last_used_at does not refuse a good request.
			if _, err := auth.Authenticate(context.Background(), id, "", request); err != nil {
				t.Fatal(err)
			}
		}
		cached := func() int {
			auth.mu.Lock()
			defer auth.mu.Unlock()
			return len(auth.secrets)
		}

		call()
		time.Sleep(59 * time.Second)
		call()
		if box.opened != 1 || keys.touched != 1 {
			t.Errorf("within a minute: %d decryptions, %d writes", box.opened, keys.touched)
		}
		// Nobody asks for it again: it leaves memory all the same.
		time.Sleep(2 * time.Second)
		synctest.Wait()
		if n := cached(); n != 0 {
			t.Errorf("%d secrets in memory after a minute", n)
		}
		call()
		if box.opened != 2 || keys.touched != 2 {
			t.Errorf("after a minute: %d decryptions, %d writes", box.opened, keys.touched)
		}
		time.Sleep(secretLife)
	})
}
