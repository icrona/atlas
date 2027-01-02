package app

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"sync/atomic"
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
			// The write of last_used_at is beside the request.
			synctest.Wait()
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

// stuckKeys never finishes the write of last_used_at by itself.
type stuckKeys struct {
	record   KeyRecord
	deadline chan time.Duration
}

func (k stuckKeys) FindKey(context.Context, string) (KeyRecord, error) { return k.record, nil }

func (k stuckKeys) TouchKey(ctx context.Context, _, _ string) error {
	end, _ := ctx.Deadline()
	k.deadline <- time.Until(end)
	<-ctx.Done()
	return ctx.Err()
}

// slowBox decrypts when the test says so.
type slowBox struct {
	opened  atomic.Int64
	release chan struct{}
}

func (b *slowBox) Seal(context.Context, []byte, string) ([]byte, error) { return nil, nil }

func (b *slowBox) Open(context.Context, []byte, string) ([]byte, error) {
	b.opened.Add(1)
	<-b.release
	return []byte("secret"), nil
}

func activeKey() KeyRecord {
	return KeyRecord{
		KeyID: domain.NewKeyID(), MarketplaceID: "m", State: domain.KeyActive, MarketplaceState: domain.MarketplaceActive,
		SealedSecret: []byte("sealed"),
	}
}

func read(auth *Authenticator, keyID string) error {
	request := SignedRequest{Method: "GET", PathWithQuery: "/v1/sellers"}
	request.Signature = domain.Sign([]byte("secret"), time.Now(), request.message(""))
	_, err := auth.Authenticate(context.Background(), keyID, "", request)
	return err
}

func TestSlice8ARequestDoesNotWaitForLastUsedAt(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		keys := stuckKeys{record: activeKey(), deadline: make(chan time.Duration, 2)}
		box := &slowBox{release: make(chan struct{})}
		close(box.release)
		auth := NewAuthenticator(keys, box, time.Now, slog.New(slog.NewTextHandler(io.Discard, nil)))

		start := time.Now()
		for range 2 {
			if err := read(auth, keys.record.KeyID); err != nil {
				t.Fatal(err)
			}
			synctest.Wait()
		}
		if waited := time.Since(start); waited != 0 {
			t.Errorf("the requests waited %s", waited)
		}
		// One write at a time for a key, with a short time of its own.
		if n := len(keys.deadline); n != 1 {
			t.Fatalf("%d writes under way", n)
		}
		if got := <-keys.deadline; got != touchTimeout {
			t.Errorf("the write has %s", got)
		}
		time.Sleep(secretLife)
	})
}

func TestSlice8ABurstForOneKeyDecryptsOnce(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		record := activeKey()
		record.LastUsedAt = time.Now()
		box := &slowBox{release: make(chan struct{})}
		auth := NewAuthenticator(&oneKey{record: record}, box, time.Now, slog.New(slog.NewTextHandler(io.Discard, nil)))

		results := make(chan error, 20)
		for range 20 {
			go func() { results <- read(auth, record.KeyID) }()
		}
		synctest.Wait()
		close(box.release)
		for range 20 {
			if err := <-results; err != nil {
				t.Error(err)
			}
		}
		if n := box.opened.Load(); n != 1 {
			t.Errorf("%d calls to KMS", n)
		}
		time.Sleep(secretLife)
	})
}
