# ADR-0014: Identity, tenancy and isolation

- Status: Accepted
- Date: 2026-12-31

## Context

Atlas serves several marketplaces. No request may read or move another marketplace's money (I8). Marketplace backends,
console users, the bank and the internal services all need to be identified.

## Decision

**Marketplace API**
- A key id and a signing secret. Requests are signed with HMAC (a keyed hash) and accepted within a five-minute window.
- Every mutating request carries `Idempotency-Key`, and the signature covers it. A captured request cannot be replayed
  under a new key.
- The secret is stored encrypted and shown once.

**Console**
- OpenID Connect authorisation-code flow with PKCE (a proof that protects the login code), against Dex.
- Roles: `operator`, and `marketplace_staff` bound to one marketplace.

**Bank**
- Bank calls into Atlas are HMAC-signed.

**Inside Atlas**
- For work that starts from a request, `edge-api` issues a short-lived signed internal token carrying marketplace,
  actor and role.
- For work that starts from a scheduler or an event, the calling service issues a service token. It names the service
  and the marketplace the work is for, and each receiver lists which services may call which methods.
- Every service verifies the token and takes the tenant only from it, never from a request body or path.

**Data**
- Every tenant-owned row carries `marketplace_id`.
- PostgreSQL row-level security in `ledger` and `payments` is the second line of defence. It guards every query made
  on behalf of a marketplace.
- Platform accounts, such as `BANK_SAFEGUARDING`, cannot be read through a marketplace's queries. Operators can read
  them.
- Posting an entry runs under its own database role, which may also update platform accounts, because one entry
  touches a marketplace's account and a platform account together. It is one small, heavily tested code path.

Mutual TLS between services is a stretch goal in milestone 6.

## Consequences

- Better: a captured request cannot be changed, and can be replayed only briefly, with no second effect.
- Better: a missing tenant filter in code is still caught by row-level security in the two core services.
- Cost: integrators must implement request signing.
- Cost: every service must verify the token, and tests must cover each endpoint.

## Alternatives considered

- **Bearer API keys.** Not chosen: replayable, and no body integrity.
- **OAuth client credentials for marketplaces.** A fair alternative, but heavier for integrators.
- **Keycloak.** Not chosen: too heavy for the memory budget.
- **Trusting a tenant id in the request.** Not chosen: any caller could name another tenant.
- **A schema or database per tenant.** Not chosen: operational weight not needed at this scale.
