# ADR-0015: Observability with OpenTelemetry and Grafana

- Status: Accepted
- Date: 2026-12-31

## Context

A payment crosses several services, a message broker and a bank. Someone must be able to follow one payment, see when
the system is unhealthy and see when the money does not add up. It must run on a laptop. Details are in the
[operations view](../05-operations-view.md).

## Decision

- **Traces:** W3C trace context across REST, gRPC and Kafka headers. The context is stored with the outbox row, so a
  trace continues across the asynchronous hop. Payment id and payout id are span attributes.
- **Metrics:** rate, errors and duration per endpoint; runtime metrics; Kafka consumer lag; outbox age; database pool.
  Business metrics include the trial-balance difference, which must always be zero.
- **Logs:** structured JSON with trace id and marketplace id. No personal data. Account numbers masked.
- **Pipeline:** OpenTelemetry SDK or agent in each service, sending OTLP to the Collector, then Tempo, Prometheus and
  Loki, shown in Grafana.
- **Alerts:** go to a local webhook sink. Each links to a runbook in `ops/`.
- **Objectives:** service-level objectives for availability, latency and correctness, with multi-window burn-rate
  alerts.
- Dashboards, alert rules and Collector configuration are code in `infra/observability/`.

## Consequences

- Better: one payment can be followed across services.
- Better: services depend on an open protocol, not on one backend.
- Better: the dashboards and alerts are reviewed like code.
- Cost: about 1,000 MB of the memory budget (estimate).
- Cost: instrumentation and runbooks must be kept up with each change.

## Alternatives considered

- **A hosted observability service.** Not chosen: cost, and an account for everyone who clones.
- **Separate log and trace stacks.** Not chosen: heavier.
- **Logs only.** Not chosen: no traces across services and no metrics to alert on.
