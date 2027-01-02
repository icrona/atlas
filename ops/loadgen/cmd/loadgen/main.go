// Command loadgen posts journal entries to the ledger as payments would, with a development key, and measures them.
//
// It exits with 0 when every answer was right, 1 when one was wrong or a status unexpected, and 2 when it could not
// run.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/icrona/atlas/ops/loadgen/internal/load"
)

const (
	exitPassed = 0
	exitFailed = 1
	exitError  = 2
)

// The environment variables.
const (
	ledgerAddrVar = "LOADGEN_LEDGER_ADDR"
	dbURLVar      = "LOADGEN_DB_URL"
	dbPasswordVar = "LOADGEN_DB_PASSWORD"            // #nosec G101 -- the name of a variable, not a password
	keyVar        = "PAYMENTS_DEV_TOKEN_PRIVATE_KEY" // #nosec G101 -- the name of a variable, not a key
)

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	// After the first signal the default returns, so a second one ends the program at once.
	context.AfterFunc(ctx, stop)
	code := run(ctx, os.Args[1:], os.Getenv, os.Stdout, os.Stderr)
	stop()
	os.Exit(code)
}

type options struct {
	settings load.Settings
	address  string
	asJSON   bool
	out      string
}

// parse reads the flags. "bench" as the first argument changes the defaults to the benchmark of the milestone 2
// brief: pay-ins at 1, 8 and 32 clients, 60 seconds each.
func parse(args []string, getenv func(string) string, stderr io.Writer) (options, error) {
	var o options
	name, clients, duration, warmup := "loadgen", "8", 30*time.Second, 5*time.Second
	if len(args) > 0 && args[0] == "bench" {
		name, clients, duration, warmup = "loadgen bench", "1,8,32", 60*time.Second, 10*time.Second
		args = args[1:]
	}
	s := &o.settings
	flags := flag.NewFlagSet(name, flag.ContinueOnError)
	flags.SetOutput(stderr)
	flags.StringVar(&o.address, "addr", getenv(ledgerAddrVar), "the ledger's gRPC address, host:port ("+ledgerAddrVar+")")
	flags.StringVar(&clients, "clients", clients, "concurrent clients; a comma-separated list runs one step for each")
	flags.DurationVar(&s.Duration, "duration", duration, "measured time of each step, after the warm-up")
	flags.DurationVar(&s.Warmup, "warmup", warmup, "time at the start of each step that is not measured")
	flags.Int64Var(&s.Count, "count", 0, "end each step after this many measured operations; 0: by duration only")
	flags.DurationVar(&s.Deadline, "deadline", 3*time.Second, "deadline of each attempt")
	flags.IntVar(&s.Retries, "retries", 1, "extra attempts, with the same key, after UNAVAILABLE")
	flags.IntVar(&s.Marketplaces, "marketplaces", 4, "marketplaces")
	flags.IntVar(&s.Sellers, "sellers", 25, "sellers of each marketplace")
	flags.Float64Var(&s.HotShare, "hot-share", 1,
		"share of entries on BANK_SAFEGUARDING (pay-ins, payout settlements); the rest are releases and reservations")
	flags.Float64Var(&s.ReplayShare, "replay-share", 0, "share of calls that repeat an answered request")
	flags.Float64Var(&s.RefusalShare, "refusal-share", 0, "share of calls that must answer INSUFFICIENT_FUNDS")
	flags.BoolVar(&o.asJSON, "json", false, "write the report as JSON to standard output, the table to standard error")
	flags.StringVar(&o.out, "out", "", "also write the JSON report to this file")
	if err := flags.Parse(args); err != nil {
		return o, err
	}
	if flags.NArg() > 0 {
		return o, fmt.Errorf("unknown arguments: %s", strings.Join(flags.Args(), " "))
	}
	for _, text := range strings.Split(clients, ",") {
		n, err := strconv.Atoi(strings.TrimSpace(text))
		if err != nil {
			return o, fmt.Errorf("--clients: %q is not a number", text)
		}
		s.Clients = append(s.Clients, n)
	}
	// A count alone ends the step.
	if s.Count > 0 {
		given := false
		flags.Visit(func(f *flag.Flag) { given = given || f.Name == "duration" })
		if !given {
			s.Duration = 0
		}
	}
	if o.address == "" {
		return o, fmt.Errorf("the ledger's address is required: --addr or %s, for example ledger:9090", ledgerAddrVar)
	}
	return o, s.Validate()
}

// run is the whole program.
func run(ctx context.Context, args []string, getenv func(string) string, stdout, stderr io.Writer) int {
	logf := func(format string, values ...any) { _, _ = fmt.Fprintf(stderr, "loadgen: "+format+"\n", values...) }
	o, err := parse(args, getenv, stderr)
	if errors.Is(err, flag.ErrHelp) {
		return exitPassed
	}
	var report load.Report
	if err == nil {
		report, err = measure(ctx, o, getenv, logf)
	}
	if err == nil {
		err = write(report, o, stdout, stderr)
	}
	if err != nil {
		logf("%v", err)
		return exitError
	}
	if !report.OK {
		return exitFailed
	}
	return exitPassed
}

func measure(ctx context.Context, o options, getenv func(string) string, logf func(string, ...any),
) (report load.Report, err error) {
	key, err := load.ParseKey(getenv(keyVar))
	if err != nil {
		return report, fmt.Errorf("%s is %w", keyVar, err)
	}
	conn, err := load.Dial(o.address)
	if err != nil {
		return report, err
	}
	defer func() { err = errors.Join(err, conn.Close()) }()
	runner := &load.Runner{
		Client:   load.NewClient(conn, key, o.settings.Deadline, o.settings.Retries),
		Settings: o.settings,
		Log:      logf,
	}
	if url := getenv(dbURLVar); url != "" {
		database, err := load.OpenDatabase(ctx, url, getenv(dbPasswordVar))
		if err != nil {
			return report, err
		}
		defer func() { _ = database.Close(context.WithoutCancel(ctx)) }()
		runner.Locks = database
	} else {
		logf("lock waits are not recorded: %s is not set", dbURLVar)
	}
	report, err = runner.Run(ctx)
	report.LedgerAddress = o.address
	return report, err
}

func write(report load.Report, o options, stdout, stderr io.Writer) error {
	encoded, err := json.MarshalIndent(report, "", "  ")
	if err != nil {
		return err
	}
	encoded = append(encoded, '\n')
	if o.asJSON {
		if err := report.WriteText(stderr); err != nil {
			return err
		}
		_, err = stdout.Write(encoded)
	} else {
		err = report.WriteText(stdout)
	}
	if err == nil && o.out != "" {
		err = os.WriteFile(o.out, encoded, 0o600) // #nosec G703 -- the person running it names the file
	}
	return err
}
