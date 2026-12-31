# ADR-0006: Money as integer minor units

- Status: Proposed
- Date: 2026-12-31

## Context

Atlas must never create or lose a cent (promise I6, [the promises](../00-problem.md#the-promises)). Money will cross
Java, Go, PostgreSQL, protobuf and JSON. Each has its own
number types, and a mismatch between any two can change an amount.

## Decision

- Money is a whole number of minor units (64-bit) plus an ISO 4217 currency code. A minor unit is the smallest unit of
  a currency, for example a cent.
- The same shape is used in the domain, the database (`BIGINT`, `CHAR(3)`) and on the wire.
- `BigDecimal` appears only inside the fee calculation, with explicit half-up rounding, and is converted back at once.
- The fee is computed once and stored. The seller's share is the amount minus the fee. It is never computed separately.
- No floating point anywhere. An architecture test on the domain packages will enforce it.
- Adding two currencies is an error.

## Consequences

Better:
- Addition and subtraction are exact.
- Seller share plus fee always equals the amount.
- The wire form is unambiguous.

Costs:
- People read `10000` and must know it means 100.00. The console has to format amounts.
- Code that handles a currency must know how many minor units it has.
- Anything with fractions of a cent needs an explicit rounding rule.

## Alternatives considered

- **Decimals everywhere.** Not chosen: scales can mismatch between systems, and serialisation is ambiguous.
- **Decimal strings on the wire.** Not chosen: every consumer must parse and check them, and can choose a different
  scale.
- **Floating point.** Not chosen: it cannot represent most cent values exactly.
