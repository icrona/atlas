# ADR-0002: Build a marketplace wallet

- Status: Accepted
- Date: 2026-12-31

## Context

The project needs one product that shows a payments platform with a double-entry ledger at its core. It must be small
enough for one person to build, with little that has to be faked.

## Decision

Build a wallet and payout platform for marketplaces. It takes a buyer's bank transfer, holds it, releases it to the
seller minus a fee, pays out, and reconciles with the bank. The reasons are in [the problem](../00-problem.md).

## Consequences

- Better: the ledger is at the centre.
- Better: only one external system, a bank, has to be simulated.
- Better: it raises three hard problems worth measuring: hot accounts, exactly-once effects and reconciliation.
- Cost: a bank simulator must be built.
- Cost: no routing between payment providers is shown.

## Alternatives considered

- **A merchant payment gateway.** Not chosen: the ledger becomes a supporting part, and several payment providers
  would have to be simulated.
- **Cross-border QR payments.** Not chosen: two national payment schemes and a foreign-exchange desk would have to be
  simulated, which is more to fake than to build.
