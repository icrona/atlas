package tracing

import (
	"bytes"
	"context"
	"log/slog"
	"strings"
	"testing"

	"go.opentelemetry.io/otel/trace"
)

func TestSlice8LogLinesCarryTheIdsOfTheSpan(t *testing.T) {
	var out bytes.Buffer
	logger := slog.New(LogHandler(slog.NewJSONHandler(&out, nil))).With("service", "x")
	span := trace.NewSpanContext(trace.SpanContextConfig{TraceID: trace.TraceID{1}, SpanID: trace.SpanID{2}})
	ctx := trace.ContextWithSpanContext(context.Background(), span)

	logger.InfoContext(ctx, "in a span")
	line := out.String()
	for _, want := range []string{`"trace_id":"01000000000000000000000000000000"`, `"span_id":"0200000000000000"`} {
		if !strings.Contains(line, want) {
			t.Errorf("%s is not in %s", want, line)
		}
	}
	if TraceID(ctx) != "01000000000000000000000000000000" {
		t.Errorf("TraceID is %q", TraceID(ctx))
	}

	out.Reset()
	logger.Info("outside")
	if strings.Contains(out.String(), "trace_id") || TraceID(context.Background()) != "" {
		t.Errorf("an id outside a span: %s", out.String())
	}
}
