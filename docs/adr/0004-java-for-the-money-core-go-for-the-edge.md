# ADR-0004: Java for the money core, Go for the edge

- Status: Accepted
- Date: 2026-12-31

## Context

The services have two kinds of hard problem. Some are about the rules of money. Others are about moving bytes between
systems. The local setup must also run on a laptop within an 8 GB Docker limit.

## Decision

- Use Java 25 and Spring Boot for `ledger` and `payments`. They give rich domain modelling, mature transaction
  handling, typed SQL, property-based and mutation testing, and architecture tests.
- Use Go for `edge-api`, `webhook-dispatcher`, `recon` and `bank-sim`. It gives a small memory footprint, fast start,
  cheap concurrency for input and output fan-out, and one static binary.

Rule of thumb: if the hard part is the rules about money, use Java. If the hard part is moving bytes between systems,
use Go.

## Consequences

- Better: each service uses tools that suit its problem.
- Better: small Go programs should leave room in the memory budget.
- Cost: two toolchains.
- Cost: two sets of lint and test tooling.
- Cost: contracts must be language-neutral.

## Alternatives considered

- **All Java.** Not chosen: the services that only move data would need more memory and start more slowly.
- **All Go.** Possible. Not chosen because the money core benefits from the Java tooling above.
- **Kotlin.** Not chosen: a third language adds review and tooling cost and shows nothing that Java 25 does not.
