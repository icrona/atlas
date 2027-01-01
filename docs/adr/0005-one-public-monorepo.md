# ADR-0005: One public monorepo

- Status: Proposed
- Date: 2026-12-31

## Context

Atlas will have several services, a console, contracts, infrastructure and documents. One person maintains them. Readers
should be able to see the whole system.

## Decision

- Keep all of it in one public repository (a monorepo).
- Keep exercise lists and notes about the owner's own learning outside this repository.
- Issues the owner builds by hand are labelled `owner-built` and reviewed like any other pull request.

## Consequences

- Better: a contract change and both sides of it land in one pull request.
- Better: there is one pipeline, with path filtering inside the workflow.
- Better: one link shows the whole system.
- Cost: CI must filter by path.
- Cost: there is one version for everything.

## Alternatives considered

- **A repository per service.** Not chosen: coordinating releases across repositories is too much overhead for one
  person.
- **A separate infrastructure repository.** Useful with long-lived environments, which do not exist here.
