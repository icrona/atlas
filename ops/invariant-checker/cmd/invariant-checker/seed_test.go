package main

import (
	"context"
	"crypto/sha256"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
	"google.golang.org/protobuf/encoding/protowire"
)

// The rows that the ledger would have written for a few entries, in a closed month and in this one. The closed month
// is two back, because the month just ended is closed only an hour after it.

const (
	marketplace1 = "11111111-1111-4111-8111-111111111111"
	marketplace2 = "22222222-2222-4222-8222-222222222222"

	safeguarding = "00000000-0000-7000-8000-000000000001"
	suspense     = "00000000-0000-7000-8000-000000000002"
	pending1     = "aaaaaaaa-0000-7000-8000-000000000001"
	available1   = "aaaaaaaa-0000-7000-8000-000000000002"
	fees1        = "aaaaaaaa-0000-7000-8000-000000000003"
	pending2     = "bbbbbbbb-0000-7000-8000-000000000001"
	available2   = "bbbbbbbb-0000-7000-8000-000000000002"
)

// The entries of the seed, by the number in their id.
const (
	payinClosedMonth = iota + 1
	release
	payinOtherMarketplace
	payinSecond
	unmatched
	// firstFree is for entries that a test adds.
	firstFree = 100
)

var (
	now         = time.Now().UTC()
	thisMonth   = time.Date(now.Year(), now.Month(), 1, 0, 0, 0, 0, time.UTC)
	closedMonth = thisMonth.AddDate(0, -2, 0)
)

// entryUUID is a UUID version 7 in the given month, readable by its number.
func entryUUID(month time.Time, n int) string {
	millis := fmt.Sprintf("%012x", month.UnixMilli()+int64(n))
	return fmt.Sprintf("%s-%s-7000-8000-%012d", millis[:8], millis[8:], n)
}

func partitionName(table string, month time.Time) string {
	return table + month.Format("_y2006m01")
}

type line struct {
	account, side string
	amount        int64
}

type entry struct {
	n             int
	month         time.Time
	marketplace   string // empty for platform accounts alone
	bankReference string
	lines         []line
}

func (e entry) id() string { return entryUUID(e.month, e.n) }

func payload(entryID string) []byte {
	var inner []byte
	inner = protowire.AppendTag(inner, 1, protowire.BytesType)
	inner = protowire.AppendString(inner, entryID)
	var event []byte
	event = protowire.AppendTag(event, 1, protowire.BytesType)
	event = protowire.AppendString(event, entryID)
	event = protowire.AppendTag(event, 2, protowire.BytesType)
	event = protowire.AppendBytes(event, inner)
	event = protowire.AppendTag(event, 3, protowire.VarintType)
	return protowire.AppendVarint(event, 1)
}

// post writes an entry as the ledger does: the journal, the balances, the net, the answer and the event.
func post(ctx context.Context, conn *pgx.Conn, e entry) error {
	id := e.id()
	key := fmt.Sprintf("test:%d", e.n)
	hash := sha256.Sum256([]byte(key))
	var marketplace, bankReference *string
	if e.marketplace != "" {
		marketplace = &e.marketplace
	}
	if e.bankReference != "" {
		bankReference = &e.bankReference
	}

	batch := &pgx.Batch{}
	batch.Queue(`INSERT INTO ledger.journal_entries
		(id, idempotency_key, request_hash, marketplace_id, kind, bank_reference, effective_at)
		VALUES ($1, $2, $3, $4, 'test', $5, now())`, id, key, hash[:], marketplace, bankReference)
	for i, l := range e.lines {
		batch.Queue(`INSERT INTO ledger.postings (entry_id, id, marketplace_id, account_id, side, amount_minor, currency)
			VALUES ($1, $2, $3, $4, $5, $6, 'SGD')`,
			id, entryUUID(e.month, e.n*1000+i), marketplace, l.account, l.side, l.amount)
		// GREATEST, because the seed does not post in id order.
		batch.Queue(`UPDATE ledger.accounts SET version = version + 1,
			last_entry_id = GREATEST(last_entry_id, $4),
			balance_minor = balance_minor + CASE WHEN normal_side = $2 THEN $3::bigint ELSE -$3::bigint END
			WHERE id = $1`, l.account, l.side, l.amount, id)
		if l.account == safeguarding {
			moved := l.amount
			if l.side == "CREDIT" {
				moved = -moved
			}
			batch.Queue(`INSERT INTO ledger.bank_movements AS m (bank_reference, net_minor) VALUES ($1, $2)
				ON CONFLICT (bank_reference) DO UPDATE SET net_minor = m.net_minor + excluded.net_minor`,
				bankReference, moved)
		}
	}
	batch.Queue(`INSERT INTO ledger.entry_answers (idempotency_key, request_hash, entry_id) VALUES ($1, $2, $3)`,
		key, hash[:], id)
	batch.Queue(`INSERT INTO ledger.outbox (event_id, payload) VALUES (gen_random_uuid(), $1)`, payload(id))
	return conn.SendBatch(ctx, batch).Close()
}

func seed(ctx context.Context) error {
	conn, err := pgx.Connect(ctx, url("postgres", superuserPassword, "ledger"))
	if err != nil {
		return err
	}
	// A database with an open connection cannot be copied.
	defer func() { _ = conn.Close(ctx) }()

	// The migrations make partitions from the current month on. A database that has run for longer has older ones.
	for _, table := range []string{"journal_entries", "postings"} {
		_, err := conn.Exec(ctx, fmt.Sprintf(`CREATE TABLE ledger.%s PARTITION OF ledger.%s
			FOR VALUES FROM ('%s') TO ('%s')`, partitionName(table, closedMonth), table,
			entryUUIDBound(closedMonth), entryUUIDBound(thisMonth)))
		if err != nil {
			return err
		}
	}

	for _, a := range []struct{ id, marketplace, kind string }{
		{pending1, marketplace1, "SELLER_PENDING"},
		{available1, marketplace1, "SELLER_AVAILABLE"},
		{fees1, marketplace1, "MARKETPLACE_FEES"},
		{pending2, marketplace2, "SELLER_PENDING"},
		{available2, marketplace2, "SELLER_AVAILABLE"},
	} {
		if _, err := conn.Exec(ctx, `INSERT INTO ledger.accounts
			(id, marketplace_id, type, currency, normal_side, allow_negative) VALUES ($1, $2, $3, 'SGD', 'CREDIT', FALSE)`,
			a.id, a.marketplace, a.kind); err != nil {
			return err
		}
	}

	for _, e := range []entry{
		{payinClosedMonth, closedMonth, marketplace1, "BANK-1",
			[]line{{safeguarding, "DEBIT", 10000}, {pending1, "CREDIT", 10000}}},
		{release, thisMonth, marketplace1, "",
			[]line{{pending1, "DEBIT", 10000}, {available1, "CREDIT", 9700}, {fees1, "CREDIT", 300}}},
		{payinOtherMarketplace, closedMonth, marketplace2, "BANK-2",
			[]line{{safeguarding, "DEBIT", 2000}, {pending2, "CREDIT", 2000}}},
		{payinSecond, thisMonth, marketplace1, "BANK-3",
			[]line{{safeguarding, "DEBIT", 5000}, {pending1, "CREDIT", 5000}}},
		{unmatched, thisMonth, "", "BANK-4",
			[]line{{safeguarding, "DEBIT", 700}, {suspense, "CREDIT", 700}}},
	} {
		if err := post(ctx, conn, e); err != nil {
			return fmt.Errorf("entry %d: %w", e.n, err)
		}
	}
	return nil
}

// entryUUIDBound is the smallest id of a month, as ledger.first_uuid_of makes it.
func entryUUIDBound(month time.Time) string {
	millis := fmt.Sprintf("%012x", month.UnixMilli())
	return fmt.Sprintf("%s-%s-0000-0000-000000000000", millis[:8], millis[8:])
}
