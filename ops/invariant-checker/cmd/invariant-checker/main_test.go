package main

import (
	"bytes"
	"context"
	"encoding/json"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"github.com/icrona/atlas/ops/invariant-checker/internal/checker"
)

type outcome struct {
	code           int
	stdout, stderr string
}

func invoke(env map[string]string, args ...string) outcome {
	var stdout, stderr bytes.Buffer
	code := run(context.Background(), args, func(name string) string { return env[name] }, &stdout, &stderr)
	return outcome{code, stdout.String(), stderr.String()}
}

func (d database) env() map[string]string {
	return map[string]string{dbURLVar: url(checker.Role, checkerPassword, d.name)}
}

func (d database) report(t *testing.T, env map[string]string, args ...string) (checker.Report, int) {
	t.Helper()
	got := invoke(env, append([]string{"--json"}, args...)...)
	var report checker.Report
	if err := json.Unmarshal([]byte(got.stdout), &report); err != nil {
		t.Fatalf("exit %d, not a report: %v\n%s%s", got.code, err, got.stdout, got.stderr)
	}
	return report, got.code
}

// onlyFails asserts that the run fails in exactly this check, and that its rows name each of the given values.
func (d database) onlyFails(t *testing.T, env map[string]string, check string, named ...string) checker.Result {
	t.Helper()
	report, code := d.report(t, env)
	if code != exitFailed || report.OK {
		t.Errorf("exit %d, ok %v: a violation must fail the run", code, report.OK)
	}
	var failed []string
	var result checker.Result
	for _, c := range report.Checks {
		if c.Status == checker.Fail {
			failed = append(failed, c.Name)
		}
		if c.Name == check {
			result = c
		}
	}
	if !slices.Equal(failed, []string{check}) {
		all, _ := json.MarshalIndent(report.Checks, "", " ")
		t.Fatalf("failed checks %v, want only %s:\n%s", failed, check, all)
	}
	rows, _ := json.Marshal(result.Rows)
	for _, value := range named {
		if !strings.Contains(string(rows), `"`+value+`"`) {
			t.Errorf("the rows do not name %s: %s", value, rows)
		}
	}
	return result
}

func TestACleanDatabasePasses(t *testing.T) {
	d := newDatabase(t)

	report, code := d.report(t, d.env())

	if code != exitPassed || !report.OK {
		t.Fatalf("exit %d: %+v", code, report.Checks)
	}
	if report.Read != (checker.Counts{Accounts: 8, Entries: 5, Postings: 11}) {
		t.Errorf("read %+v", report.Read)
	}
	for _, c := range report.Checks {
		want := checker.Pass
		if c.Name == "journal-history" {
			want = checker.Skipped
		}
		if c.Status != want {
			t.Errorf("%s is %s, want %s", c.Name, c.Status, want)
		}
	}
	t.Logf("took %d ms", report.DurationMS)
}

func TestEntryThatDoesNotBalance(t *testing.T) {
	d := newDatabase(t)
	// One more on each side of the same account, in two entries: its balance is still the sum of its postings.
	execute(t, d.admin, "UPDATE ledger.postings SET amount_minor = amount_minor + 1 WHERE account_id = $1 AND entry_id = ANY($2)",
		pending1, []string{entryUUID(closedMonth, payinClosedMonth), entryUUID(thisMonth, release)})

	d.onlyFails(t, d.env(), "entry-balance", entryUUID(closedMonth, payinClosedMonth), entryUUID(thisMonth, release))
}

func TestEntryWithoutPostings(t *testing.T) {
	d := newDatabase(t)
	e := entry{n: firstFree, month: thisMonth, marketplace: marketplace1}
	if err := post(context.Background(), d.admin, e); err != nil {
		t.Fatal(err)
	}

	d.onlyFails(t, d.env(), "entry-postings", e.id())
}

func TestPostingInAnotherCurrency(t *testing.T) {
	d := newDatabase(t)
	// The whole entry, so that it still balances in its one currency.
	execute(t, d.admin, "UPDATE ledger.postings SET currency = 'USD' WHERE entry_id = $1", entryUUID(thisMonth, release))

	d.onlyFails(t, d.env(), "posting-currency", entryUUID(thisMonth, release), "USD")
}

func TestStoredBalanceThatIsNotTheSumOfThePostings(t *testing.T) {
	d := newDatabase(t)
	// From one credit-normal account to another, so that the books still balance.
	execute(t, d.admin, "UPDATE ledger.accounts SET balance_minor = balance_minor + 5 WHERE id = $1", available1)
	execute(t, d.admin, "UPDATE ledger.accounts SET balance_minor = balance_minor - 5 WHERE id = $1", fees1)

	result := d.onlyFails(t, d.env(), "account-balance", available1, fees1, "9705", "9700")
	if result.Violations != 2 {
		t.Errorf("violations %d", result.Violations)
	}
}

func TestAccountBelowItsLimit(t *testing.T) {
	d := newDatabase(t)
	execute(t, d.admin, "ALTER TABLE ledger.accounts DROP CONSTRAINT accounts_balance_limit")
	// A balanced, complete entry that takes 500 more than the account holds.
	if err := post(context.Background(), d.admin, entry{firstFree, thisMonth, marketplace2, "",
		[]line{{pending2, "DEBIT", 2500}, {available2, "CREDIT", 2500}}}); err != nil {
		t.Fatal(err)
	}

	d.onlyFails(t, d.env(), "account-limit", pending2, "-500")
}

func TestAccountWithAnotherLimitThanItsType(t *testing.T) {
	d := newDatabase(t)
	execute(t, d.admin, "UPDATE ledger.accounts SET allow_negative = TRUE WHERE id = $1", pending1)

	d.onlyFails(t, d.env(), "account-definition", pending1)
}

func TestBooksThatDoNotBalance(t *testing.T) {
	d := newDatabase(t)
	// An account that is gone with its money: no check that starts from the accounts or joins them can see it.
	execute(t, d.admin, "SET session_replication_role = replica")
	execute(t, d.admin, "DELETE FROM ledger.accounts WHERE id = $1", fees1)

	d.onlyFails(t, d.env(), "books-balance", "SGD", "300")
}

func TestBankMovementWithAnotherNet(t *testing.T) {
	d := newDatabase(t)
	execute(t, d.admin, "UPDATE ledger.bank_movements SET net_minor = net_minor + 1 WHERE bank_reference = 'BANK-2'")

	d.onlyFails(t, d.env(), "bank-movement", "BANK-2", "2001", "2000")
}

// correct posts an entry as the ledger posts a correction: with its kind, and for a reversal the entry it reverses.
func (d database) correct(t *testing.T, e entry, kind string, reverses any) {
	t.Helper()
	d.post(t, e)
	execute(t, d.admin, "UPDATE ledger.journal_entries SET kind = $1, reverses_entry_id = $2 WHERE id = $3",
		kind, reverses, e.id())
	if reverses == nil {
		return
	}
	// Not through execute: a second reversal of one entry adds no row.
	if _, err := d.admin.Exec(context.Background(),
		"INSERT INTO ledger.reversed_entries (entry_id) VALUES ($1) ON CONFLICT DO NOTHING", reverses); err != nil {
		t.Fatal(err)
	}
}

func (d database) post(t *testing.T, e entry) {
	t.Helper()
	if err := post(context.Background(), d.admin, e); err != nil {
		t.Fatal(err)
	}
}

// reversalOf takes money off a seller's pending balance and the bank account, as a pay-in reversal does.
func reversalOf(n int, marketplace, bankReference, pending string, amount int64) entry {
	return entry{n, thisMonth, marketplace, bankReference,
		[]line{{pending, "DEBIT", amount}, {safeguarding, "CREDIT", amount}}}
}

// recordingOf is a pay-in of the first marketplace's seller.
func recordingOf(n int, bankReference string, amount int64) entry {
	return entry{n, thisMonth, marketplace1, bankReference,
		[]line{{safeguarding, "DEBIT", amount}, {pending1, "CREDIT", amount}}}
}

func TestSecondRecordingOfALiveBankReference(t *testing.T) {
	d := newDatabase(t)
	// Balances, net, answer and event are all as the ledger writes them. Only the rule of the recording is broken.
	second := recordingOf(firstFree, "BANK-3", 5000)
	d.post(t, second)

	result := d.onlyFails(t, d.env(), "bank-recording", "BANK-3", second.id(), "5000")
	if result.Violations != 1 {
		t.Errorf("violations %d", result.Violations)
	}
}

func TestRecordingAfterACorrection(t *testing.T) {
	d := newDatabase(t)
	d.correct(t, reversalOf(firstFree, marketplace1, "BANK-3", pending1, 5000), "payin-reverse",
		entryUUID(thisMonth, payinSecond))
	d.post(t, recordingOf(firstFree+1, "BANK-3", 5000))
	// An unmatched credit has no marketplace, and the one it was assigned to reverses it.
	d.correct(t, reversalOf(firstFree+2, marketplace1, "BANK-4", pending1, 700), "payin-reverse",
		entryUUID(thisMonth, unmatched))

	if report, code := d.report(t, d.env()); code != exitPassed {
		t.Fatalf("exit %d: %+v", code, report.Checks)
	}
}

func TestReversalWithAWrongPointer(t *testing.T) {
	for name, c := range map[string]struct {
		reversal entry
		reverses any
		problem  string
	}{
		"no pointer": {reversalOf(firstFree, marketplace1, "BANK-3", pending1, 5000), nil,
			"it points at no entry"},
		"not a recording": {reversalOf(firstFree, marketplace1, "BANK-3", pending1, 5000),
			entryUUID(thisMonth, release), "the entry it points at is not a recording"},
		"another bank reference": {reversalOf(firstFree, marketplace1, "BANK-3", pending1, 5000),
			entryUUID(closedMonth, payinClosedMonth), "the recording has another bank reference"},
		// One marketplace takes back another's pay-in out of its own seller's balance.
		"another marketplace": {reversalOf(firstFree, marketplace1, "BANK-2", pending1, 2000),
			entryUUID(closedMonth, payinOtherMarketplace), "the recording has another marketplace"},
	} {
		t.Run(name, func(t *testing.T) {
			d := newDatabase(t)
			d.correct(t, c.reversal, "payin-reverse", c.reverses)

			d.onlyFails(t, d.env(), "reversal-pointer", c.reversal.id(), c.problem)
		})
	}
}

func TestEntryReversedTwice(t *testing.T) {
	d := newDatabase(t)
	reversed := entryUUID(thisMonth, payinSecond)
	first := reversalOf(firstFree, marketplace1, "BANK-3", pending1, 5000)
	second := reversalOf(firstFree+2, marketplace1, "BANK-3", pending1, 5000)
	d.correct(t, first, "payin-reverse", reversed)
	d.post(t, recordingOf(firstFree+1, "BANK-3", 5000))
	d.correct(t, second, "payin-reverse", reversed)

	result := d.onlyFails(t, d.env(), "reversal-pointer", first.id(), second.id(), reversed,
		"the recording is reversed more than once")
	if result.Violations != 2 {
		t.Errorf("violations %d", result.Violations)
	}
}

// What a build from before the table leaves behind.
func TestReversedEntryThatIsNotListed(t *testing.T) {
	d := newDatabase(t)
	reversed := entryUUID(thisMonth, payinSecond)
	d.correct(t, reversalOf(firstFree, marketplace1, "BANK-3", pending1, 5000), "payin-reverse", reversed)
	execute(t, d.admin, "DELETE FROM ledger.reversed_entries WHERE entry_id = $1", reversed)

	d.onlyFails(t, d.env(), "reversed-entry", reversed, "it was reversed and is not listed")
}

func TestListedEntryThatNothingReversed(t *testing.T) {
	d := newDatabase(t)
	listed := entryUUID(thisMonth, payinSecond)
	execute(t, d.admin, "INSERT INTO ledger.reversed_entries (entry_id) VALUES ($1)", listed)

	d.onlyFails(t, d.env(), "reversed-entry", listed, "it is listed and no reversal points at it")
}

func TestPostingWithoutItsEntrysMarketplace(t *testing.T) {
	d := newDatabase(t)
	// The database accepts this: a foreign key with a null column checks nothing.
	execute(t, d.admin, "UPDATE ledger.postings SET marketplace_id = NULL WHERE entry_id = $1 AND account_id = $2",
		entryUUID(thisMonth, payinSecond), pending1)

	d.onlyFails(t, d.env(), "posting-marketplace", entryUUID(thisMonth, payinSecond), pending1)
}

func TestEntryWithoutAnAnswer(t *testing.T) {
	d := newDatabase(t)
	execute(t, d.admin, "DELETE FROM ledger.entry_answers WHERE entry_id = $1", entryUUID(thisMonth, release))

	d.onlyFails(t, d.env(), "entry-answer", entryUUID(thisMonth, release))
}

func TestAnswerWhoseEntryIsGone(t *testing.T) {
	d := newDatabase(t)
	gone := entryUUID(thisMonth, firstFree)
	execute(t, d.admin, `INSERT INTO ledger.entry_answers (idempotency_key, request_hash, entry_id)
		VALUES ('test:gone', '\x00', $1)`, gone)

	d.onlyFails(t, d.env(), "entry-answer", gone)
}

func TestEntryWithoutAnOutboxRow(t *testing.T) {
	d := newDatabase(t)
	execute(t, d.admin, "DELETE FROM ledger.outbox WHERE payload = $1", payload(entryUUID(thisMonth, release)))

	d.onlyFails(t, d.env(), "entry-outbox", entryUUID(thisMonth, release))
}

func TestEntryWithTwoOutboxRows(t *testing.T) {
	d := newDatabase(t)
	execute(t, d.admin, "INSERT INTO ledger.outbox (event_id, payload) VALUES (gen_random_uuid(), $1)",
		payload(entryUUID(thisMonth, release)))

	d.onlyFails(t, d.env(), "entry-outbox", entryUUID(thisMonth, release), "2")
}

func TestOutboxRowThatCannotBeRead(t *testing.T) {
	d := newDatabase(t)
	execute(t, d.admin, `INSERT INTO ledger.outbox (event_id, payload)
		VALUES ('cccccccc-0000-4000-8000-000000000001', '\xff')`)

	d.onlyFails(t, d.env(), "entry-outbox", "cccccccc-0000-4000-8000-000000000001")
}

func TestEntryInThePartitionOfAnotherMonth(t *testing.T) {
	d := newDatabase(t)
	// A partition whose name and bounds disagree. Its rows are still reached through the parent.
	execute(t, d.admin, "ALTER TABLE ledger."+partitionName("journal_entries", closedMonth)+
		" RENAME TO journal_entries_y2001m01")

	result := d.onlyFails(t, d.env(), "partition-month",
		entryUUID(closedMonth, payinClosedMonth), "journal_entries_y2001m01", closedMonth.Format("2006-01"))
	if result.Violations != 2 {
		t.Errorf("violations %d", result.Violations)
	}
}

func TestAccountWithAnotherLastEntry(t *testing.T) {
	d := newDatabase(t)
	// One account behind its postings, and one that says it has none.
	execute(t, d.admin, "UPDATE ledger.accounts SET last_entry_id = $1 WHERE id = $2",
		entryUUID(closedMonth, payinClosedMonth), pending1)
	execute(t, d.admin, "UPDATE ledger.accounts SET last_entry_id = NULL WHERE id = $1", suspense)

	result := d.onlyFails(t, d.env(), "account-last-entry", pending1, suspense,
		entryUUID(closedMonth, payinClosedMonth), entryUUID(thisMonth, payinSecond), entryUUID(thisMonth, unmatched))
	if result.Violations != 2 {
		t.Errorf("violations %d", result.Violations)
	}
}

func TestChangeToAClosedMonth(t *testing.T) {
	d := newDatabase(t)
	env := d.env()
	env[stateFileVar] = filepath.Join(t.TempDir(), "journal.json")

	// The first run records, and has nothing to compare with. The next finds the same. A change to an open month is
	// not history.
	for _, want := range []checker.Status{checker.Skipped, checker.Pass} {
		report, code := d.report(t, env, "--check", "journal-history")
		if code != exitPassed || report.Checks[0].Status != want {
			t.Fatalf("exit %d, want %s: %+v", code, want, report.Checks)
		}
		execute(t, d.admin, "UPDATE ledger.journal_entries SET reason = 'x' WHERE id = $1", entryUUID(thisMonth, release))
	}

	execute(t, d.admin, "UPDATE ledger.journal_entries SET reason = 'x' WHERE id = $1",
		entryUUID(closedMonth, payinClosedMonth))
	// Twice: a failed run does not take the change as the new truth.
	for range 2 {
		d.onlyFails(t, env, "journal-history", partitionName("journal_entries", closedMonth), "a row was changed")
	}
}

func TestNoClosedMonthToCompare(t *testing.T) {
	d := newDatabase(t)
	env := d.env()
	env[stateFileVar] = filepath.Join(t.TempDir(), "journal.json")
	execute(t, d.admin, "TRUNCATE ledger."+partitionName("journal_entries", closedMonth)+", ledger."+
		partitionName("postings", closedMonth)+" CASCADE")

	// Also the second run: the first left a record, and the record holds no month.
	for range 2 {
		report, code := d.report(t, env, "--check", "journal-history")
		if code != exitPassed || !report.OK || report.Checks[0].Status != checker.Skipped ||
			!strings.Contains(report.Checks[0].Note, "nothing was compared") {
			t.Fatalf("exit %d: %+v", code, report.Checks)
		}
	}
	got := invoke(env, "--check", "journal-history")
	if !strings.Contains(got.stdout, "No check failed: 0 passed, 0 failed, 1 skipped.") {
		t.Errorf("summary:\n%s", got.stdout)
	}
}

func TestOnlyTheFirstRowsAreNamed(t *testing.T) {
	d := newDatabase(t)
	execute(t, d.admin, `INSERT INTO ledger.bank_movements (bank_reference, net_minor)
		SELECT 'LOST-' || n, 1 FROM generate_series(1, 25) n`)

	result := d.onlyFails(t, d.env(), "bank-movement")

	if result.Violations != 25 || len(result.Rows) != checker.MaxRows {
		t.Errorf("violations %d, rows %d", result.Violations, len(result.Rows))
	}
}

func TestCheckRunsASubset(t *testing.T) {
	d := newDatabase(t)
	execute(t, d.admin, "UPDATE ledger.bank_movements SET net_minor = 0")

	report, code := d.report(t, d.env(), "--check", "entry-balance,account-balance", "--check", "books-balance")

	var names []string
	for _, c := range report.Checks {
		names = append(names, c.Name)
	}
	if code != exitPassed || !slices.Equal(names, []string{"entry-balance", "account-balance", "books-balance"}) {
		t.Errorf("exit %d, ran %v", code, names)
	}
}

func TestTextReport(t *testing.T) {
	d := newDatabase(t)
	execute(t, d.admin, "UPDATE ledger.bank_movements SET net_minor = 1 WHERE bank_reference = 'BANK-1'")

	got := invoke(d.env())

	for _, want := range []string{"FAIL", "bank-movement", `bank_reference="BANK-1"`, "AT LEAST ONE CHECK FAILED"} {
		if !strings.Contains(got.stdout, want) {
			t.Errorf("no %q in:\n%s", want, got.stdout)
		}
	}
}

func TestJSONShape(t *testing.T) {
	d := newDatabase(t)
	execute(t, d.admin, "UPDATE ledger.bank_movements SET net_minor = 1 WHERE bank_reference = 'BANK-1'")

	got := invoke(d.env(), "--json", "--check", "bank-movement")

	var report map[string]any
	if err := json.Unmarshal([]byte(got.stdout), &report); err != nil {
		t.Fatal(err)
	}
	for _, key := range []string{"ok", "checkedAt", "durationMs", "read", "checks"} {
		if _, ok := report[key]; !ok {
			t.Errorf("no %q", key)
		}
	}
	check, err := json.Marshal(report["checks"])
	if err != nil {
		t.Fatal(err)
	}
	want := `[{"description":"every bank reference's net equals its postings on BANK_SAFEGUARDING","name":"bank-movement",` +
		`"promise":"I4","rows":[{"bank_reference":"BANK-1","postings_net_minor":"10000","stored_net_minor":"1"}],` +
		`"status":"fail","violations":1}]`
	if string(check) != want {
		t.Errorf("checks are\n%s\nwant\n%s", check, want)
	}
}

func TestTheCheckerCannotWrite(t *testing.T) {
	d := newDatabase(t)
	ctx := context.Background()
	config, err := load(func(name string) string { return d.env()[name] })
	if err != nil {
		t.Fatal(err)
	}
	conn, err := checker.Connect(ctx, config.database)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = conn.Close(ctx) }()
	const insert = "INSERT INTO ledger.bank_movements (bank_reference, net_minor) VALUES ('X', 1)"

	if _, err := conn.Exec(ctx, insert); err == nil || !strings.Contains(err.Error(), "read-only transaction") {
		t.Errorf("by default: %v", err)
	}
	// The role can switch its default off. What stops it then is that it has no right to write.
	execute(t, conn, "SET default_transaction_read_only = off")
	if _, err := conn.Exec(ctx, insert); err == nil || !strings.Contains(err.Error(), "permission denied") {
		t.Errorf("read-write: %v", err)
	}
}

func TestAnotherRoleIsRefused(t *testing.T) {
	d := newDatabase(t)
	// The migrator sees no row under row-level security, so every check would pass.
	for user, password := range map[string]string{"ledger_migrator": migratorPassword, "ledger_platform": platformPassword} {
		env := map[string]string{dbURLVar: url(user, "", d.name), dbPasswordVar: password}
		got := invoke(env)
		if got.code != exitError || !strings.Contains(got.stderr, "the checker runs as") {
			t.Errorf("%s: exit %d: %s", user, got.code, got.stderr)
		}
	}
}

func TestUsageAndConnectionErrors(t *testing.T) {
	const secret = "secret-value" // #nosec G101 -- the test looks for it in the log
	unreachable := map[string]string{dbURLVar: "postgres://ledger_checker:" + secret + "@127.0.0.1:1/ledger"}
	for name, c := range map[string]struct {
		env  map[string]string
		args []string
		says string
	}{
		"no URL":           {nil, nil, dbURLVar + " is required"},
		"not a URL":        {map[string]string{dbURLVar: "postgres://x:" + secret + "@["}, nil, "not a PostgreSQL"},
		"unknown check":    {unreachable, []string{"--check", "nope"}, "unknown check"},
		"unknown flag":     {unreachable, []string{"--nope"}, "not defined"},
		"unknown argument": {unreachable, []string{"now"}, "unknown arguments"},
		"no server":        {unreachable, nil, "connect"},
	} {
		got := invoke(c.env, c.args...)
		if got.code != exitError || !strings.Contains(got.stderr, c.says) {
			t.Errorf("%s: exit %d: %s", name, got.code, got.stderr)
		}
		if strings.Contains(got.stderr, secret) {
			t.Errorf("%s: the password is in the log: %s", name, got.stderr)
		}
	}
}
