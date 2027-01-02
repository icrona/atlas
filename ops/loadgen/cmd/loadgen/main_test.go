package main

import (
	"context"
	"io"
	"slices"
	"strings"
	"testing"
	"time"
)

func env(values map[string]string) func(string) string {
	return func(name string) string { return values[name] }
}

var address = env(map[string]string{ledgerAddrVar: "ledger:9090"})

func TestBenchIsTheBenchmarkOfTheBrief(t *testing.T) {
	o, err := parse([]string{"bench"}, address, io.Discard)
	if err != nil {
		t.Fatal(err)
	}
	s := o.settings
	if !slices.Equal(s.Clients, []int{1, 8, 32}) || s.Duration != time.Minute || s.Warmup != 10*time.Second ||
		s.HotShare != 1 || s.ReplayShare != 0 || s.RefusalShare != 0 || o.address != "ledger:9090" {
		t.Fatalf("%+v", o)
	}
}

func TestACountAloneEndsTheStep(t *testing.T) {
	o, err := parse([]string{"--count", "10"}, address, io.Discard)
	if err != nil || o.settings.Duration != 0 || o.settings.Count != 10 {
		t.Fatalf("%v %+v", err, o.settings)
	}
}

func TestWrongSettingsAreRefused(t *testing.T) {
	for _, args := range [][]string{
		{"--clients", "0"}, {"--clients", "many"}, {"--hot-share", "2"}, {"--replay-share", "0.6", "--refusal-share", "0.4"},
		{"--deadline", "0s"}, {"--duration", "0s"}, {"--sellers", "0"}, {"stray"},
	} {
		if _, err := parse(args, address, io.Discard); err == nil {
			t.Errorf("%v was accepted", args)
		}
	}
	if _, err := parse(nil, env(nil), io.Discard); err == nil {
		t.Error("no address was accepted")
	}
}

func TestWithoutAKeyNothingRuns(t *testing.T) {
	var stderr strings.Builder
	code := run(context.Background(), nil, address, io.Discard, &stderr)
	if code != exitError || !strings.Contains(stderr.String(), keyVar) {
		t.Fatal(code, stderr.String())
	}
}
