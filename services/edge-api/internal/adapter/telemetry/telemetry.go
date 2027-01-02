// Package telemetry sets up how edge-api reports what it does: traces, metrics and logs over OTLP, and trace ids
// in the log lines. The other adapters use the global OpenTelemetry providers, which do nothing until Start.
package telemetry

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"sync"

	"go.opentelemetry.io/contrib/bridges/otelslog"
	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/exporters/otlp/otlplog/otlploghttp"
	"go.opentelemetry.io/otel/exporters/otlp/otlpmetric/otlpmetrichttp"
	"go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracehttp"
	"go.opentelemetry.io/otel/propagation"
	sdklog "go.opentelemetry.io/otel/sdk/log"
	sdkmetric "go.opentelemetry.io/otel/sdk/metric"
	"go.opentelemetry.io/otel/sdk/resource"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	"go.opentelemetry.io/otel/trace"
)

const serviceName = "edge-api"

// Start returns the service's logger and the function that sends what is still buffered. The logger writes to
// stdout, with trace_id and span_id on a line written during a request.
//
// With export off nothing is sent and nothing is tried, so edge-api runs quietly without a Collector. Requests still
// get trace ids, because every response carries one. With export on,
// the exporters read their address and options from the standard OTEL_* variables.
func Start(ctx context.Context, export bool, stdout slog.Handler) (*slog.Logger, func(context.Context) error, error) {
	local := withTraceIDs{stdout}
	if !export {
		// No exporter: the spans make the ids and are then dropped.
		otel.SetTracerProvider(sdktrace.NewTracerProvider())
		return slog.New(local), func(context.Context) error { return nil }, nil
	}

	// OTEL_SERVICE_NAME and OTEL_RESOURCE_ATTRIBUTES win over the name here.
	res, err := resource.New(ctx,
		resource.WithAttributes(attribute.String("service.name", serviceName)),
		resource.WithTelemetrySDK(),
		resource.WithFromEnv(),
	)
	if err != nil {
		return nil, nil, fmt.Errorf("telemetry resource: %w", err)
	}

	// The exporters do not connect here. A Collector that is away costs telemetry, never the start.
	traceExporter, err := otlptracehttp.New(ctx)
	if err != nil {
		return nil, nil, fmt.Errorf("trace exporter: %w", err)
	}
	metricExporter, err := otlpmetrichttp.New(ctx)
	if err != nil {
		return nil, nil, fmt.Errorf("metric exporter: %w", err)
	}
	logExporter, err := otlploghttp.New(ctx)
	if err != nil {
		return nil, nil, fmt.Errorf("log exporter: %w", err)
	}

	// Export problems go to stdout only. Sending them through the log exporter could feed itself.
	otel.SetErrorHandler(otel.ErrorHandlerFunc(func(err error) {
		slog.New(local).Warn("telemetry export", "error", err.Error())
	}))

	// The default sampler keeps every trace that starts here.
	tracers := sdktrace.NewTracerProvider(sdktrace.WithResource(res), sdktrace.WithBatcher(traceExporter))
	meters := sdkmetric.NewMeterProvider(sdkmetric.WithResource(res),
		sdkmetric.WithReader(sdkmetric.NewPeriodicReader(metricExporter)))
	loggers := sdklog.NewLoggerProvider(sdklog.WithResource(res),
		sdklog.WithProcessor(sdklog.NewBatchProcessor(logExporter)))

	otel.SetTracerProvider(tracers)
	otel.SetMeterProvider(meters)
	// Trace context only. A caller's baggage is not passed on to internal services.
	otel.SetTextMapPropagator(propagation.TraceContext{})

	logger := slog.New(slog.NewMultiHandler(local, otelslog.NewHandler(serviceName,
		otelslog.WithLoggerProvider(loggers))))
	shutdown := func(ctx context.Context) error {
		return together(ctx, tracers.Shutdown, meters.Shutdown, loggers.Shutdown)
	}
	return logger, shutdown, nil
}

// together runs the shutdowns at the same time, so that one slow signal does not use up the time of the others.
func together(ctx context.Context, shutdowns ...func(context.Context) error) error {
	errs := make([]error, len(shutdowns))
	var done sync.WaitGroup
	for i, shutdown := range shutdowns {
		done.Go(func() { errs[i] = shutdown(ctx) })
	}
	done.Wait()
	return errors.Join(errs...)
}

// withTraceIDs adds the ids of the current span to a log line. edge-api does not group log attributes; in a group
// the ids would move into it.
type withTraceIDs struct{ slog.Handler }

func (h withTraceIDs) Handle(ctx context.Context, r slog.Record) error {
	if span := trace.SpanContextFromContext(ctx); span.IsValid() {
		r = r.Clone()
		r.AddAttrs(slog.String("trace_id", span.TraceID().String()), slog.String("span_id", span.SpanID().String()))
	}
	return h.Handler.Handle(ctx, r)
}

func (h withTraceIDs) WithAttrs(attrs []slog.Attr) slog.Handler {
	return withTraceIDs{h.Handler.WithAttrs(attrs)}
}

func (h withTraceIDs) WithGroup(name string) slog.Handler {
	return withTraceIDs{h.Handler.WithGroup(name)}
}
