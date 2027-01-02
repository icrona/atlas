package main

import (
	"context"
	"net/http"
	"slices"
	"testing"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/propagation"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	"go.opentelemetry.io/otel/sdk/trace/tracetest"
	"go.opentelemetry.io/otel/trace"
	"go.opentelemetry.io/otel/trace/noop"
	"google.golang.org/grpc/metadata"
)

// edge-api starts the trace, keeps the caller's as a link, and hands its own on to the ledger (ADR-0015).
func TestACallersTraceIsLinkedAndOursReachesTheLedger(t *testing.T) {
	spans := tracetest.NewSpanRecorder()
	provider := sdktrace.NewTracerProvider(sdktrace.WithSpanProcessor(spans))
	otel.SetTracerProvider(provider)
	otel.SetTextMapPropagator(propagation.TraceContext{})
	t.Cleanup(func() {
		otel.SetTracerProvider(noop.NewTracerProvider())
		otel.SetTextMapPropagator(propagation.NewCompositeTextMapPropagator())
	})

	received := make(chan []string, 1)
	_, addr := startLedger(t, &ledgerServer{seen: func(ctx context.Context) {
		md, _ := metadata.FromIncomingContext(ctx)
		received <- md.Get("traceparent")
	}})
	in := start(context.Background(), t, addr)

	const callersTrace = "0af7651916cd43dd8448eb211c80319c"
	req, err := http.NewRequestWithContext(context.Background(), http.MethodGet, balanceURL(in, knownID), nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("traceparent", "00-"+callersTrace+"-b7ad6b7169203331-01")
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	_ = res.Body.Close()
	sent := <-received

	var server, client sdktrace.ReadOnlySpan
	// The server span ends just after the answer is written.
	eventually(t, "both spans end", func() bool {
		for _, span := range spans.Ended() {
			switch span.SpanKind() {
			case trace.SpanKindServer:
				server = span
			case trace.SpanKindClient:
				client = span
			}
		}
		return server != nil && client != nil
	})

	traceID := server.SpanContext().TraceID()
	if traceID.String() == callersTrace || server.Parent().IsValid() {
		t.Errorf("the caller's context became the parent: trace %s", traceID)
	}
	if links := server.Links(); len(links) != 1 || links[0].SpanContext.TraceID().String() != callersTrace {
		t.Errorf("links: %+v", links)
	}
	if client.Parent().SpanID() != server.SpanContext().SpanID() {
		t.Errorf("the ledger call is not a child of the request")
	}
	want := "00-" + traceID.String() + "-" + client.SpanContext().SpanID().String() + "-01"
	if len(sent) != 1 || sent[0] != want {
		t.Errorf("the ledger received %v, want %s", sent, want)
	}
	if want := "GET /dev/v1/accounts/{accountId}/balance"; server.Name() != want {
		t.Errorf("span name %q, want %q", server.Name(), want)
	}
	// The trace check searches for the route.
	if want := attribute.String("http.route", "/dev/v1/accounts/{accountId}/balance"); !slices.Contains(server.Attributes(), want) {
		t.Errorf("no %s on the server span: %v", want.Key, server.Attributes())
	}
}
