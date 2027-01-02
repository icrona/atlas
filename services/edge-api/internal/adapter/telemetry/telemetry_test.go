package telemetry

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"testing"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/trace"
)

func TestALogLineDuringARequestCarriesTheTraceAndSpanIDs(t *testing.T) {
	var out bytes.Buffer
	logger, shutdown, err := Start(context.Background(), false, slog.NewJSONHandler(&out, nil))
	if err != nil {
		t.Fatal(err)
	}
	ctx := trace.ContextWithSpanContext(context.Background(), trace.NewSpanContext(trace.SpanContextConfig{
		TraceID: trace.TraceID{1}, SpanID: trace.SpanID{2},
	}))

	logger.With("a", "b").InfoContext(ctx, "during")

	var line map[string]any
	if err := json.Unmarshal(out.Bytes(), &line); err != nil {
		t.Fatal(err)
	}
	if line["trace_id"] != "01000000000000000000000000000000" || line["span_id"] != "0200000000000000" {
		t.Errorf("got %v", line)
	}
	if err := shutdown(context.Background()); err != nil {
		t.Fatal(err)
	}
}

func TestALogLineOutsideARequestHasNoIDs(t *testing.T) {
	var out bytes.Buffer
	logger, _, err := Start(context.Background(), false, slog.NewJSONHandler(&out, nil))
	if err != nil {
		t.Fatal(err)
	}

	logger.Info("outside")

	if bytes.Contains(out.Bytes(), []byte("trace_id")) {
		t.Errorf("got %s", out.String())
	}
}

// Every response carries a trace id, also when nothing is exported.
func TestWithExportOffSpansStillHaveTraceIDs(t *testing.T) {
	if _, _, err := Start(context.Background(), false, slog.NewJSONHandler(io.Discard, nil)); err != nil {
		t.Fatal(err)
	}

	_, span := otel.Tracer("test").Start(context.Background(), "request")
	defer span.End()

	if !span.SpanContext().IsValid() {
		t.Error("no trace id")
	}
}
