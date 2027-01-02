// Command invariant-checker recomputes the ledger's promises from the rows of its database. It reads only.
//
// It exits with 0 when every check passes, 1 when one fails, and 2 when it could not check.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"os"
	"os/signal"
	"strings"
	"syscall"

	"github.com/icrona/atlas/ops/invariant-checker/internal/checker"
)

const (
	exitPassed = 0
	exitFailed = 1
	exitError  = 2
)

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	code := run(ctx, os.Args[1:], os.Getenv, os.Stdout, os.Stderr)
	stop()
	os.Exit(code)
}

// run is the whole program. The report goes to stdout and the logs to stderr, so that --json stays readable.
func run(ctx context.Context, args []string, getenv func(string) string, stdout, stderr io.Writer) int {
	logger := slog.New(slog.NewJSONHandler(stderr, nil))

	var names []string
	flags := flag.NewFlagSet("invariant-checker", flag.ContinueOnError)
	flags.SetOutput(stderr)
	asJSON := flags.Bool("json", false, "write the report as JSON")
	flags.Func("check", "run only these checks, comma separated; may be repeated: "+strings.Join(checker.Names(), ", "),
		func(value string) error {
			names = append(names, strings.Split(value, ",")...)
			return nil
		})
	if err := flags.Parse(args); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return exitPassed
		}
		return exitError
	}

	report, err := check(ctx, flags.Args(), names, getenv, logger)
	if err == nil {
		err = write(stdout, report, *asJSON)
	}
	if err != nil {
		logger.Error("the invariants were not checked", "error", err.Error())
		return exitError
	}
	if !report.OK {
		return exitFailed
	}
	return exitPassed
}

func check(ctx context.Context, extra, names []string, getenv func(string) string, logger *slog.Logger,
) (report checker.Report, err error) {
	if len(extra) > 0 {
		return report, fmt.Errorf("unknown arguments: %s", strings.Join(extra, " "))
	}
	if err := checker.Validate(names); err != nil {
		return report, err
	}
	config, err := load(getenv)
	if err != nil {
		return report, err
	}
	conn, err := checker.Connect(ctx, config.database)
	if err != nil {
		return report, err
	}
	defer func() { err = errors.Join(err, conn.Close(context.WithoutCancel(ctx))) }()
	return checker.Run(ctx, conn, checker.Options{Checks: names, StateFile: config.stateFile}, logger)
}

func write(w io.Writer, report checker.Report, asJSON bool) error {
	if !asJSON {
		return report.WriteText(w)
	}
	encoder := json.NewEncoder(w)
	encoder.SetIndent("", "  ")
	return encoder.Encode(report)
}
