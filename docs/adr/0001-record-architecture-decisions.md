# ADR-0001: Record architecture decisions

- Status: Accepted
- Date: 2026-12-31

## Context

Atlas is a public showcase. A reader should see not only what is built but why. Work is done in milestones, often by
a new session that has no memory of earlier discussions.

## Decision

- Keep each architecture decision as a numbered ADR (architecture decision record) in `docs/adr/`.
- Each ADR has a status, context, decision, consequences and the alternatives rejected.
- An ADR is proposed until the pull request that adds it is merged. It is then accepted, and changed only by a later
  ADR.
- The one exception is an amendment that the ADR itself announces.

## Consequences

- Better: the reasons stay in the repository and are reviewed like code.
- Better: a change of mind is visible as a new record.
- Cost: writing an ADR is extra work for every change to the architecture.
- Cost: a reader may need to follow a chain of superseding records.

## Alternatives considered

- **A wiki.** Not chosen: it sits outside the repository and drifts from the code.
- **No record.** Not chosen: the reasons are lost, and settled questions are argued again.
