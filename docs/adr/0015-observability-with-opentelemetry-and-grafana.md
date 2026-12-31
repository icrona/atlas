# ADR-0015: Observability with OpenTelemetry and Grafana

- Status: Proposed
- Date: 2026-12-31

## Context

A payment crosses several services, a message broker and a bank. Someone must be able to follow one payment, see when
the system is unhealthy and see when the money does not add up. It must run on a laptop. Details are in the
[operations view](../05-operations-view.md).

## Decision

- **Traces:** W3C trace context across REST, gRPC and Kafka headers, and on calls to the bank and webhook requests.
  - The trace id is returned to the caller in `X-Trace-Id` and in every error body. A caller's own `traceparent` is
    recorded as a link, not used as the parent.
  - The context is stored with work that happens later: the outbox row, the claim, the bank instruction, the delivery.
    The first attempt continues the trace. A later attempt starts a new trace that links to it.
  - A payment is many traces. Every span carries the ids it concerns, and state changes, the audit trail, journal
    entries and attention items keep the trace id that produced them.
  - The rules are in the [operations view](../05-operations-view.md#traces).
- **Metrics:** rate, errors and duration per endpoint; runtime metrics; Kafka consumer lag; outbox age; database pool.
  Business metrics include `atlas_trial_balance_difference_minor` (must always be zero), `atlas_payin_hold_seconds`
  and `atlas_webhook_first_attempt_seconds`.
- **Logs:** structured JSON with trace id, span id and marketplace id. No personal data. Request and response bodies are never
  logged.
  - Sign-in events from the identity provider are collected with the logs. As security records, they are the one
    exception: they say who signed in and from which address.
- **Pipeline:** OpenTelemetry SDK or agent in each service, sending OTLP to the Collector, then Tempo, Prometheus and
  Loki, shown in Grafana.
- **Alerts:** go to a local webhook sink. Each links to a runbook in `ops/`. Among them:
  - A payout or refund instruction is not final 24 hours after its money was reserved.
  - `SUSPENSE` (money whose owner is not yet known) does not equal open unmatched credits minus open unmatched debits
    plus the net of write-offs not cancelled by a restore
    ([the figures](../05-operations-view.md#the-shortfall-figures)).
  - An unmatched debit (money that left the bank unexplained) is open for 24 hours, unless the write-off of a
    settle cancelled it.
  - The net of write-offs changes.
- **Access:** Grafana signs in through the identity provider with an operator role. Prometheus, Loki and Tempo are not
  exposed outside the cluster or the Compose network.
- **Objectives:** service-level objectives for availability, latency and correctness. Nothing is hosted, so they are
  judged over a run: a load test, a game day (a planned session of injected faults) or the nightly run.
- **Burn-rate alerts** (how fast the allowed failures are used up) look at windows of 5 minutes and 1 hour, so a game
  day can trip them.
- Dashboards, alert rules and Collector configuration are code in `infra/observability/`.

## Consequences

- Better: one payment can be followed across services.
- Better: services depend on an open protocol, not on one backend.
- Better: the dashboards and alerts are reviewed like code.
- Cost: about 1,000 MB of the memory budget (estimate).
- Cost: instrumentation and runbooks must be kept up with each change.
- Cost: signing in to Grafana depends on the identity provider being up.

## Alternatives considered

- **A hosted observability service.** Not chosen: cost, and an account for everyone who clones.
- **Separate log and trace stacks.** Not chosen: heavier.
- **Logs only.** Not chosen: no traces across services and no metrics to alert on.
