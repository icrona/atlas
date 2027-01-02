package httpadapter

import (
	"context"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"regexp"
	"testing"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/propagation"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	"go.opentelemetry.io/otel/sdk/trace/tracetest"
	"go.opentelemetry.io/otel/trace"
	"go.opentelemetry.io/otel/trace/noop"

	"github.com/icrona/atlas/services/edge-api/internal/app"
	"github.com/icrona/atlas/services/edge-api/internal/config"
	"github.com/icrona/atlas/services/edge-api/internal/domain"
)

var hexTraceID = regexp.MustCompile(`^[0-9a-f]{32}$`)

// recordSpans sets the global tracer provider for one test.
func recordSpans(t *testing.T) *tracetest.SpanRecorder {
	t.Helper()
	spans := tracetest.NewSpanRecorder()
	otel.SetTracerProvider(sdktrace.NewTracerProvider(sdktrace.WithSpanProcessor(spans)))
	otel.SetTextMapPropagator(propagation.TraceContext{})
	t.Cleanup(func() {
		otel.SetTracerProvider(noop.NewTracerProvider())
		otel.SetTextMapPropagator(propagation.NewCompositeTextMapPropagator())
	})
	return spans
}

// serverTraceID is the trace id of the only server span.
func serverTraceID(t *testing.T, spans *tracetest.SpanRecorder) string {
	t.Helper()
	ended := spans.Ended()
	if len(ended) != 1 || ended[0].SpanKind() != trace.SpanKindServer {
		t.Fatalf("spans: %v", ended)
	}
	return ended[0].SpanContext().TraceID().String()
}

func TestEveryResponseCarriesTheTraceIDOfItsSpan(t *testing.T) {
	account := domain.Account{ID: accountID, Type: "BANK_SAFEGUARDING", Balance: domain.Money{Currency: "SGD"}}
	cases := map[string]struct {
		ledger app.Ledger
		target string
		status int
	}{
		"found":              {&fakeLedger{account: account}, path, 200},
		"malformed id":       {&fakeLedger{}, "/dev/v1/accounts/not-a-uuid/balance", 400},
		"refused argument":   {&fakeLedger{err: app.ErrInvalidArgument}, path, 400},
		"unknown account":    {&fakeLedger{err: app.ErrNotFound}, path, 404},
		"unknown path":       {&fakeLedger{}, "/nothing/here", 404},
		"defect":             {&fakeLedger{err: io.ErrUnexpectedEOF}, path, 500},
		"panic":              {panicking{}, path, 500},
		"ledger unreachable": {&fakeLedger{err: app.ErrUnavailable}, path, 503},
		"deadline":           {&fakeLedger{err: app.ErrDeadlineExceeded}, path, 504},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			spans := recordSpans(t)

			res := get(t, tc.ledger, config.Local, tc.target)

			if res.Code != tc.status {
				t.Fatalf("status %d, want %d", res.Code, tc.status)
			}
			id := res.Header().Get("X-Trace-Id")
			if !hexTraceID.MatchString(id) || id != serverTraceID(t, spans) {
				t.Errorf("X-Trace-Id %q, span %q", id, serverTraceID(t, spans))
			}
			if res.Code != http.StatusOK && body(t, res)["trace_id"] != id {
				t.Errorf("trace_id %v, header %q", body(t, res)["trace_id"], id)
			}
		})
	}
}

func TestACallerDoesNotChooseTheTraceID(t *testing.T) {
	spans := recordSpans(t)
	const callers = "0af7651916cd43dd8448eb211c80319c"
	handler := NewAPI(app.NewBalances(&fakeLedger{}), true, Guards{}, slog.New(slog.NewJSONHandler(io.Discard, nil)))
	req := httptest.NewRequestWithContext(context.Background(), http.MethodGet, path, nil)
	req.Header.Set("traceparent", "00-"+callers+"-b7ad6b7169203331-01")
	res := httptest.NewRecorder()

	handler.ServeHTTP(res, req)

	if id := res.Header().Get("X-Trace-Id"); id == callers || id != serverTraceID(t, spans) {
		t.Errorf("X-Trace-Id %q", id)
	}
}
