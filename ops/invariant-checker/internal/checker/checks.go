package checker

import (
	"context"

	"github.com/jackc/pgx/v5"
)

// check is one promise, or one structural rule that a promise rests on.
type check struct {
	name        string
	promise     string
	description string
	run         func(context.Context, pgx.Tx, *run) (found, error)
}

// found is what a check returns: at most MaxRows offending rows and the number of all of them.
type found struct {
	columns []string
	rows    []Row
	total   int
	// skipped says why nothing was checked.
	skipped string
}

// query is a check that one statement answers: every row it returns is a violation.
func query(sql string) func(context.Context, pgx.Tx, *run) (found, error) {
	return func(ctx context.Context, tx pgx.Tx, _ *run) (found, error) {
		return offenders(ctx, tx, sql)
	}
}

// checks is the list, in the order of the report. Promises are those of docs/00-problem.md.
var checks = []check{
	{"entry-balance", "I1", "every entry's debits equal its credits, per currency", query(entryBalance)},
	{"entry-postings", "I1", "every entry has at least two postings", query(entryPostings)},
	{"posting-currency", "I1", "every posting has its account's currency", query(postingCurrency)},
	{"journal-history", "I2", "no row of a past month's partition was changed, added or removed", journalHistory},
	{"reversal-pointer", "I2", "every reversal points at its recording, and no entry is reversed twice", query(reversalPointer)},
	{"reversed-entry", "I2", "reversed_entries lists the entries that a reversal points at, each once", query(reversedEntry)},
	{"account-balance", "I3", "every stored balance equals the sum of the account's postings", query(accountBalance)},
	{"account-limit", "I3", "no account that may not go below zero is below zero", query(accountLimit)},
	{"account-definition", "I3 I4", "every account has its type's normal side and limit", query(accountDefinition)},
	{"books-balance", "I4", "BANK_SAFEGUARDING equals all other accounts, per currency", query(booksBalance)},
	{"bank-movement", "I4", "every bank reference's net equals its postings on BANK_SAFEGUARDING", query(bankMovement)},
	{"bank-recording", "I5", "every recording finds its bank reference with a net of zero", query(bankRecording)},
	{"posting-marketplace", "structure", "every posting has its entry's and its account's marketplace", query(postingMarketplace)},
	{"entry-answer", "structure", "every entry has exactly one stored answer, with its key and hash", query(entryAnswer)},
	{"entry-outbox", "structure", "every entry has exactly one outbox row", entryOutbox},
	{"partition-month", "structure", "every entry id lies in the month of its partition", query(partitionMonth)},
	{"account-last-entry", "structure", "every account's last entry is the greatest of its postings", query(accountLastEntry)},
}

// Names lists the checks that --check accepts.
func Names() []string {
	names := make([]string, len(checks))
	for i, c := range checks {
		names[i] = c.name
	}
	return names
}

const entryBalance = `
SELECT entry_id, currency,
       coalesce(sum(amount_minor) FILTER (WHERE side = 'DEBIT'), 0) AS debits_minor,
       coalesce(sum(amount_minor) FILTER (WHERE side = 'CREDIT'), 0) AS credits_minor
FROM ledger.postings
GROUP BY entry_id, currency
HAVING sum(CASE side WHEN 'DEBIT' THEN amount_minor ELSE -amount_minor END) <> 0
ORDER BY entry_id, currency`

const entryPostings = `
SELECT e.id AS entry_id, count(p.id) AS postings
FROM ledger.journal_entries e
LEFT JOIN ledger.postings p ON p.entry_id = e.id
GROUP BY e.id
HAVING count(p.id) < 2
ORDER BY e.id`

const postingCurrency = `
SELECT p.entry_id, p.id AS posting_id, p.account_id, p.currency AS posting_currency, a.currency AS account_currency
FROM ledger.postings p
JOIN ledger.accounts a ON a.id = p.account_id
WHERE p.currency <> a.currency
ORDER BY p.entry_id, p.id`

// The sum is signed by the account's normal side: a posting on that side raises the balance.
const accountBalance = `
SELECT a.id AS account_id, a.type, a.balance_minor AS stored_minor,
       coalesce(CASE a.normal_side WHEN 'DEBIT' THEN s.debit_net ELSE -s.debit_net END, 0) AS postings_minor
FROM ledger.accounts a
LEFT JOIN (
    SELECT account_id, sum(CASE side WHEN 'DEBIT' THEN amount_minor ELSE -amount_minor END) AS debit_net
    FROM ledger.postings
    GROUP BY account_id
) s ON s.account_id = a.id
WHERE a.balance_minor <> coalesce(CASE a.normal_side WHEN 'DEBIT' THEN s.debit_net ELSE -s.debit_net END, 0)
ORDER BY a.id`

// The types that may go below zero are named here, from the chart of accounts, so that a wrong flag on a row does
// not excuse it.
const accountLimit = `
SELECT id AS account_id, type, balance_minor, allow_negative
FROM ledger.accounts
WHERE balance_minor < 0 AND (NOT allow_negative OR type NOT IN ('BANK_SAFEGUARDING', 'SUSPENSE'))
ORDER BY id`

// The chart of accounts (domain model, section 6), repeated on purpose.
const accountDefinition = `
SELECT a.id AS account_id, a.type, a.normal_side, a.allow_negative
FROM ledger.accounts a
LEFT JOIN (VALUES ('BANK_SAFEGUARDING', 'DEBIT', TRUE),
                  ('SELLER_PENDING', 'CREDIT', FALSE),
                  ('SELLER_AVAILABLE', 'CREDIT', FALSE),
                  ('MARKETPLACE_FEES', 'CREDIT', FALSE),
                  ('PAYOUTS_IN_TRANSIT', 'CREDIT', FALSE),
                  ('REFUNDS_IN_TRANSIT', 'CREDIT', FALSE),
                  ('SUSPENSE', 'CREDIT', TRUE)) AS chart(type, normal_side, allow_negative) ON chart.type = a.type
WHERE chart.type IS NULL OR a.normal_side <> chart.normal_side OR a.allow_negative <> chart.allow_negative
ORDER BY a.id`

// With this chart, "debit-normal totals equal credit-normal totals" (the trial balance) and I4 are one equation. The
// others are summed by normal side: credit-normal adds, debit-normal takes away.
const booksBalance = `
SELECT currency, safeguarding_minor, others_minor, safeguarding_minor - others_minor AS difference_minor
FROM (
    SELECT currency,
           coalesce(sum(balance_minor) FILTER (WHERE type = 'BANK_SAFEGUARDING'), 0) AS safeguarding_minor,
           coalesce(sum(CASE normal_side WHEN 'CREDIT' THEN balance_minor ELSE -balance_minor END)
                    FILTER (WHERE type <> 'BANK_SAFEGUARDING'), 0) AS others_minor
    FROM ledger.accounts
    GROUP BY currency
) totals
WHERE safeguarding_minor <> others_minor
ORDER BY currency`

// A full join, so that a movement with no row and a row with no movement both show.
const bankMovement = `
WITH moved AS (
    SELECT e.bank_reference,
           sum(CASE p.side WHEN 'DEBIT' THEN p.amount_minor ELSE -p.amount_minor END) AS net_minor
    FROM ledger.postings p
    JOIN ledger.accounts a ON a.id = p.account_id AND a.type = 'BANK_SAFEGUARDING'
    JOIN ledger.journal_entries e ON e.id = p.entry_id
    GROUP BY e.bank_reference
)
SELECT coalesce(b.bank_reference, m.bank_reference) AS bank_reference,
       b.net_minor AS stored_net_minor, coalesce(m.net_minor, 0) AS postings_net_minor
FROM moved m
FULL JOIN ledger.bank_movements b ON b.bank_reference = m.bank_reference
WHERE b.bank_reference IS NULL OR b.net_minor <> coalesce(m.net_minor, 0)
ORDER BY 1`

// The corrections of the domain model (section 7), repeated on purpose. An entry that touches BANK_SAFEGUARDING and is
// none of these is a recording, so an unknown kind is held to the stricter rule.
const corrections = `('payin-reverse', 'settle-reverse', 'recon-writeoff')`

// A bank reference is live while its net is not zero, and only a reference that is not live takes a recording. The
// entries of a reference all lock BANK_SAFEGUARDING, so their ids are in the order they were posted.
const bankRecording = `
WITH moved AS (
    SELECT e.id AS entry_id, e.bank_reference, e.kind,
           sum(CASE p.side WHEN 'DEBIT' THEN p.amount_minor ELSE -p.amount_minor END) AS moved_minor
    FROM ledger.journal_entries e
    JOIN ledger.postings p ON p.entry_id = e.id
    JOIN ledger.accounts a ON a.id = p.account_id AND a.type = 'BANK_SAFEGUARDING'
    GROUP BY e.id, e.bank_reference, e.kind
), walked AS (
    SELECT moved.*, coalesce(sum(moved_minor) OVER (
               PARTITION BY bank_reference ORDER BY entry_id ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING
           ), 0) AS net_before_minor
    FROM moved
)
SELECT bank_reference, entry_id, kind, net_before_minor
FROM walked
WHERE kind NOT IN ` + corrections + ` AND net_before_minor <> 0
ORDER BY bank_reference, entry_id`

// A reversal kind without a pointer is a reversal too. The entry it points at has no marketplace when it is an
// unmatched credit, which can be assigned to one later.
const reversalPointer = `
WITH reversals AS (
    SELECT id AS entry_id, reverses_entry_id, bank_reference, marketplace_id,
           count(reverses_entry_id) OVER (PARTITION BY reverses_entry_id) AS times
    FROM ledger.journal_entries
    WHERE reverses_entry_id IS NOT NULL OR kind IN ('payin-reverse', 'settle-reverse')
), judged AS (
    SELECT r.entry_id, r.reverses_entry_id, CASE
        WHEN r.reverses_entry_id IS NULL THEN 'it points at no entry'
        WHEN o.id IS NULL THEN 'the entry it points at is not in the journal'
        WHEN o.kind IN ` + corrections + ` OR NOT EXISTS (
            SELECT 1 FROM ledger.postings p
            JOIN ledger.accounts a ON a.id = p.account_id AND a.type = 'BANK_SAFEGUARDING'
            WHERE p.entry_id = o.id) THEN 'the entry it points at is not a recording'
        WHEN o.bank_reference IS DISTINCT FROM r.bank_reference THEN 'the recording has another bank reference'
        WHEN o.marketplace_id IS NOT NULL AND o.marketplace_id IS DISTINCT FROM r.marketplace_id
            THEN 'the recording has another marketplace'
        WHEN r.times > 1 THEN 'the recording is reversed more than once'
    END AS problem
    FROM reversals r
    LEFT JOIN ledger.journal_entries o ON o.id = r.reverses_entry_id
)
SELECT entry_id, reverses_entry_id, problem
FROM judged
WHERE problem IS NOT NULL
ORDER BY entry_id`

// The ledger refuses a second reversal by this table, so an entry that is missing from it can be reversed again.
const reversedEntry = `
WITH reversed AS (
    SELECT DISTINCT reverses_entry_id AS entry_id
    FROM ledger.journal_entries
    WHERE kind IN ('payin-reverse', 'settle-reverse') AND reverses_entry_id IS NOT NULL
), listed AS (
    SELECT entry_id, count(*) AS times
    FROM ledger.reversed_entries
    GROUP BY entry_id
)
SELECT entry_id, CASE
    WHEN listed.times IS NULL THEN 'it was reversed and is not listed'
    WHEN reversed.entry_id IS NULL THEN 'it is listed and no reversal points at it'
    ELSE 'it is listed more than once'
END AS problem
FROM reversed
FULL JOIN listed USING (entry_id)
WHERE reversed.entry_id IS NULL OR listed.times IS DISTINCT FROM 1
ORDER BY entry_id`

// A platform account has no marketplace and takes the postings of any entry.
const postingMarketplace = `
SELECT p.entry_id, p.id AS posting_id, p.account_id, p.marketplace_id AS posting_marketplace_id,
       e.marketplace_id AS entry_marketplace_id, a.marketplace_id AS account_marketplace_id
FROM ledger.postings p
JOIN ledger.journal_entries e ON e.id = p.entry_id
JOIN ledger.accounts a ON a.id = p.account_id
WHERE p.marketplace_id IS DISTINCT FROM e.marketplace_id
   OR (a.marketplace_id IS NOT NULL AND a.marketplace_id IS DISTINCT FROM p.marketplace_id)
ORDER BY p.entry_id, p.id`

// A refusal has no entry id and is not an answer for an entry. An answer whose entry is gone shows too.
const entryAnswer = `
WITH answered AS (
    SELECT entry_id, count(*) AS answers, min(idempotency_key) AS key, min(encode(request_hash, 'hex')) AS hash
    FROM ledger.entry_answers
    WHERE entry_id IS NOT NULL
    GROUP BY entry_id
)
SELECT coalesce(e.id, a.entry_id) AS entry_id, e.id IS NOT NULL AS entry_exists, coalesce(a.answers, 0) AS answers,
       e.idempotency_key AS entry_key, a.key AS answer_key
FROM ledger.journal_entries e
FULL JOIN answered a ON a.entry_id = e.id
WHERE e.id IS NULL
   OR a.answers IS DISTINCT FROM 1
   OR a.key IS DISTINCT FROM e.idempotency_key
   OR a.hash IS DISTINCT FROM encode(e.request_hash, 'hex')
ORDER BY 1`

// The first 48 bits of a UUID version 7 are its time in Unix milliseconds. A partition is named after its month.
const partitionMonth = `
SELECT t.entry_id, c.relname AS partition,
       to_char(to_timestamp(('x' || left(replace(t.entry_id::text, '-', ''), 12))::bit(48)::bigint / 1000.0)
               AT TIME ZONE 'UTC', 'YYYY-MM') AS id_month
FROM (
    SELECT id AS entry_id, tableoid FROM ledger.journal_entries
    UNION ALL
    SELECT entry_id, tableoid FROM ledger.postings
) t
JOIN pg_class c ON c.oid = t.tableoid
WHERE right(c.relname, 9) <> to_char(
    to_timestamp(('x' || left(replace(t.entry_id::text, '-', ''), 12))::bit(48)::bigint / 1000.0)
    AT TIME ZONE 'UTC', '"_y"YYYY"m"MM')
ORDER BY t.entry_id`

// The ledger keeps the id of a new entry above this one, so a wrong value lets a reader who pages by account miss an
// entry.
const accountLastEntry = `
SELECT a.id AS account_id, a.last_entry_id AS stored_entry_id, p.entry_id AS postings_entry_id
FROM ledger.accounts a
LEFT JOIN LATERAL (
    SELECT entry_id FROM ledger.postings WHERE account_id = a.id ORDER BY entry_id DESC LIMIT 1
) p ON TRUE
WHERE a.last_entry_id IS DISTINCT FROM p.entry_id
ORDER BY a.id`
