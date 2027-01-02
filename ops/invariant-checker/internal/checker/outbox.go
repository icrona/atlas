package checker

import (
	"context"
	"errors"
	"fmt"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgtype"
	"google.golang.org/protobuf/encoding/protowire"
)

// The field numbers of atlas.ledger.events.v1.EntryPosted.entry and atlas.ledger.v1.Entry.id (contracts/).
const (
	eventEntry = 2
	entryID    = 1
)

// The outbox has no entry id column: the entry is inside the protobuf payload. So the ids are read out here and sent
// back to the database as one array, which keeps the comparison set-based.
const outboxOfEntries = `
SELECT coalesce(e.id, o.id) AS entry_id, e.id IS NOT NULL AS entry_exists, coalesce(o.n, 0) AS outbox_rows
FROM ledger.journal_entries e
FULL JOIN (SELECT id, count(*) AS n FROM unnest($1::uuid[]) AS id GROUP BY id) o ON o.id = e.id
WHERE e.id IS NULL OR o.n IS DISTINCT FROM 1
ORDER BY 1`

func entryOutbox(ctx context.Context, tx pgx.Tx, _ *run) (found, error) {
	rows, err := tx.Query(ctx, "SELECT event_id::text, payload FROM ledger.outbox ORDER BY seq")
	if err != nil {
		return found{}, err
	}
	var ids []pgtype.UUID
	var unreadable []Row
	var eventID string
	var payload []byte
	bad := 0
	_, err = pgx.ForEachRow(rows, []any{&eventID, &payload}, func() error {
		id, err := entryIDOf(payload)
		if err != nil {
			bad++
			if len(unreadable) < MaxRows {
				unreadable = append(unreadable, Row{"event_id": eventID, "problem": err.Error()})
			}
			return nil
		}
		ids = append(ids, id)
		return nil
	})
	if err != nil {
		return found{}, err
	}
	f, err := offenders(ctx, tx, outboxOfEntries, ids)
	if err != nil {
		return found{}, err
	}
	f.total += bad
	f.columns = append(f.columns, "event_id", "problem")
	f.rows = append(unreadable, f.rows...)
	f.rows = f.rows[:min(len(f.rows), MaxRows)]
	return f, nil
}

// entryIDOf reads the entry id of an EntryPosted message.
func entryIDOf(event []byte) (pgtype.UUID, error) {
	var id pgtype.UUID
	entry, err := field(event, eventEntry)
	if err != nil {
		return id, fmt.Errorf("the payload has no entry: %w", err)
	}
	value, err := field(entry, entryID)
	if err != nil {
		return id, fmt.Errorf("the entry has no id: %w", err)
	}
	if err := id.Scan(string(value)); err != nil {
		return id, errors.New("the entry id is not a UUID")
	}
	return id, nil
}

// field returns the bytes of a length-delimited field of a protobuf message.
func field(message []byte, wanted protowire.Number) ([]byte, error) {
	for len(message) > 0 {
		number, kind, n := protowire.ConsumeTag(message)
		if n < 0 {
			return nil, protowire.ParseError(n)
		}
		message = message[n:]
		if number == wanted && kind == protowire.BytesType {
			value, n := protowire.ConsumeBytes(message)
			if n < 0 {
				return nil, protowire.ParseError(n)
			}
			return value, nil
		}
		n = protowire.ConsumeFieldValue(number, kind, message)
		if n < 0 {
			return nil, protowire.ParseError(n)
		}
		message = message[n:]
	}
	return nil, errors.New("the field is missing")
}
