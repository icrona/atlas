// Package store keeps the bank's state in one bbolt file: the transfers, the notifications that are not yet
// acknowledged, and the faults. Every change is one transaction that is on disk when the call returns.
package store

import (
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"strings"
	"time"

	bolt "go.etcd.io/bbolt"

	"github.com/icrona/atlas/sim/bank-sim/internal/bank"
)

var (
	transfersBucket = []byte("transfers") // bank reference -> transfer record
	queueBucket     = []byte("queue")     // position, big endian -> notification
	faultsBucket    = []byte("faults")
	faultsKey       = []byte("faults")
)

// Notification is a message that Atlas has not acknowledged yet.
type Notification struct {
	// Position orders the first attempts. It is the key in the file.
	Position      uint64    `json:"position"`
	MessageID     string    `json:"message_id"`
	BankReference string    `json:"bank_reference"`
	Body          []byte    `json:"body"` // the exact bytes of every attempt
	Attempts      int       `json:"attempts"`
	NextAt        time.Time `json:"next_at"`
	Held          bool      `json:"held"` // waiting for the reverse-order fault to be cleared
}

// Receipt names a transfer and its notification.
type Receipt struct {
	BankReference string `json:"bank_reference"`
	MessageID     string `json:"message_id"`
}

type record struct {
	Request bank.Transfer `json:"request"`
	Receipt Receipt       `json:"receipt"`
}

// Store is the open database file.
type Store struct{ db *bolt.DB }

// Open opens the file, and makes it when there is none.
func Open(path string) (*Store, error) {
	// A second process on the same file fails here instead of waiting for ever.
	db, err := bolt.Open(path, 0o600, &bolt.Options{Timeout: time.Second})
	if err != nil {
		return nil, fmt.Errorf("database %s: %w", path, err)
	}
	err = db.Update(func(tx *bolt.Tx) error {
		for _, name := range [][]byte{transfersBucket, queueBucket, faultsBucket} {
			if _, err := tx.CreateBucketIfNotExists(name); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("database %s: %w", path, err)
	}
	return &Store{db}, nil
}

// Close closes the file.
func (s *Store) Close() error { return s.db.Close() }

// Ping reads from the database.
func (s *Store) Ping() error {
	return s.db.View(func(tx *bolt.Tx) error {
		if tx.Bucket(queueBucket) == nil {
			return errors.New("the database has no queue")
		}
		return nil
	})
}

// CreateTransfer stores a validated transfer and the notifications it causes, under the faults that are on.
// A repeat of a request with its own bank reference changes nothing and answers as the first did.
func (s *Store) CreateTransfer(request bank.Transfer, now time.Time) (Receipt, error) {
	var receipt Receipt
	err := s.db.Update(func(tx *bolt.Tx) error {
		transfers := tx.Bucket(transfersBucket)
		stored := request
		// The flag is not part of the transfer.
		stored.RepeatReference = false

		reference := request.BankReference
		isNew := true
		if reference != "" {
			if raw := transfers.Get([]byte(reference)); raw != nil {
				var existing record
				if err := json.Unmarshal(raw, &existing); err != nil {
					return err
				}
				if !request.RepeatReference {
					if !existing.Request.Same(stored) {
						return bank.ErrReferenceConflict
					}
					receipt = existing.Receipt
					return nil
				}
				isNew = false
			} else if request.RepeatReference {
				return bank.ErrUnknownReference
			}
		}
		for reference == "" {
			reference = "BS-" + strings.ToUpper(randomHex(10))
			if transfers.Get([]byte(reference)) != nil {
				reference = ""
			}
		}

		valueAt := now.Truncate(time.Second)
		if request.ValueAt != nil {
			valueAt = *request.ValueAt
		}
		body, err := json.Marshal(bank.CreditNotification{
			BankReference:  reference,
			VirtualAccount: request.VirtualAccount,
			Amount:         request.Amount,
			SenderAccount:  request.SenderAccount,
			ValueAt:        valueAt.UTC(),
		})
		if err != nil {
			return err
		}

		faults, err := readFaults(tx)
		if err != nil {
			return err
		}
		copies := 1
		if faults.Duplicate {
			copies = 2
		}
		for i := range copies {
			n := Notification{
				MessageID:     "msg-" + randomHex(16),
				BankReference: reference,
				Body:          body,
				NextAt:        now.Add(time.Duration(faults.DelaySeconds) * time.Second),
				Held:          faults.ReverseOrder,
			}
			if err := enqueue(tx.Bucket(queueBucket), n); err != nil {
				return err
			}
			if i == 0 {
				receipt = Receipt{BankReference: reference, MessageID: n.MessageID}
			}
		}
		if !isNew {
			return nil // the first transfer stays what the reference stands for
		}
		raw, err := json.Marshal(record{Request: stored, Receipt: receipt})
		if err != nil {
			return err
		}
		return transfers.Put([]byte(reference), raw)
	})
	if err != nil {
		return Receipt{}, err
	}
	return receipt, nil
}

// Queue lists the notifications that are not acknowledged, in the order of their first attempts.
func (s *Store) Queue() ([]Notification, error) {
	var queue []Notification
	err := s.db.View(func(tx *bolt.Tx) error {
		return tx.Bucket(queueBucket).ForEach(func(_, raw []byte) error {
			var n Notification
			if err := json.Unmarshal(raw, &n); err != nil {
				return err
			}
			queue = append(queue, n)
			return nil
		})
	})
	return queue, err
}

// Acknowledged removes a notification that Atlas has taken.
func (s *Store) Acknowledged(position uint64) error {
	return s.db.Update(func(tx *bolt.Tx) error { return tx.Bucket(queueBucket).Delete(key(position)) })
}

// Failed records an attempt that was not acknowledged, and when the next one is due.
func (s *Store) Failed(n Notification, nextAt time.Time) error {
	n.Attempts++
	n.NextAt = nextAt
	return s.db.Update(func(tx *bolt.Tx) error { return put(tx.Bucket(queueBucket), n) })
}

// Faults reads the faults that are on.
func (s *Store) Faults() (bank.Faults, error) {
	var faults bank.Faults
	err := s.db.View(func(tx *bolt.Tx) error {
		var err error
		faults, err = readFaults(tx)
		return err
	})
	return faults, err
}

// SetFaults replaces the faults. When the reverse-order fault goes off, the notifications it held are released in the
// same transaction, newest first, behind everything that is already queued.
func (s *Store) SetFaults(faults bank.Faults) error {
	return s.db.Update(func(tx *bolt.Tx) error {
		raw, err := json.Marshal(faults)
		if err != nil {
			return err
		}
		if err := tx.Bucket(faultsBucket).Put(faultsKey, raw); err != nil {
			return err
		}
		if faults.ReverseOrder {
			return nil
		}
		queue := tx.Bucket(queueBucket)
		var held []Notification
		err = queue.ForEach(func(_, raw []byte) error {
			var n Notification
			if err := json.Unmarshal(raw, &n); err != nil {
				return err
			}
			if n.Held {
				held = append(held, n)
			}
			return nil
		})
		if err != nil {
			return err
		}
		// A bucket is not changed while it is read.
		for _, n := range slices.Backward(held) {
			if err := queue.Delete(key(n.Position)); err != nil {
				return err
			}
			n.Held = false
			if err := enqueue(queue, n); err != nil {
				return err
			}
		}
		return nil
	})
}

func readFaults(tx *bolt.Tx) (bank.Faults, error) {
	var faults bank.Faults
	raw := tx.Bucket(faultsBucket).Get(faultsKey)
	if raw == nil {
		return faults, nil
	}
	return faults, json.Unmarshal(raw, &faults)
}

// enqueue puts a notification behind all others.
func enqueue(queue *bolt.Bucket, n Notification) error {
	position, err := queue.NextSequence()
	if err != nil {
		return err
	}
	n.Position = position
	return put(queue, n)
}

func put(queue *bolt.Bucket, n Notification) error {
	raw, err := json.Marshal(n)
	if err != nil {
		return err
	}
	return queue.Put(key(n.Position), raw)
}

func key(position uint64) []byte { return binary.BigEndian.AppendUint64(nil, position) }

func randomHex(bytes int) string {
	b := make([]byte, bytes)
	// Never fails: the program stops when the system has no randomness.
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}
