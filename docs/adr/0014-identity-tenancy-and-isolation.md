# ADR-0014: Identity, tenancy and isolation

- Status: Accepted
- Date: 2026-12-31

## Context

Atlas serves several marketplaces. No request may read or move another marketplace's money: promise I8
([the promises](../00-problem.md#the-promises)). Marketplace backends, console users, the bank and the internal
services all need to be identified.

## Decision

**One signature scheme** for signed messages in all three directions. HMAC is a keyed hash made with a shared secret.

`v1 = hex(HMAC-SHA256(secret, "{t}.{METHOD}.{path with query}.{idempotency key}.{SHA-256 of the body, hex}"))`

`t` is the time of signing.

| Direction | What fills the idempotency key slot |
|---|---|
| Marketplace to Atlas | The `Idempotency-Key` header, or empty for a `GET` |
| Bank to Atlas | The bank's message id |
| Atlas to a marketplace (webhooks) | The event id |

Calls into Atlas are accepted when their time is within five minutes of Atlas's clock.

**Marketplace API**
- A key id and a signing secret.
- Every mutating request carries `Idempotency-Key`, and the signature covers it. A captured request cannot be replayed
  under a new key.
- An `Idempotency-Key` is 1 to 64 characters from letters, digits, `-` and `_`. Otherwise the request is refused with
  `VALIDATION_FAILED`. The bank's message id and Atlas's event ids follow the same rule. With no dot in the key or in
  the hash, the signed string cannot be split two ways.
- The request hash, which tells a repeat from a different request, covers the method, the path with query and the body.
- An API key may call `/v1`, except API keys, staff, the access log and changes to webhook endpoints (register, delete,
  rotate a secret, send a test event). About webhooks it may list endpoints, list deliveries and replay a delivery.
- So a leaked key cannot create a key, or silence or redirect the `seller.payout_destination_changed` event.
- A `marketplace_admin` creates and revokes keys in the console, after a fresh sign-in. The secret is stored encrypted
  and shown once, to that person.
- An operator with `ops_admin` can revoke a key in an emergency. An operator's own session can never create or read a
  secret. The takeover path below is the limit of that.
- A marketplace has at most five active keys. Rotation is: create a second key, switch, revoke the first.
- `edge-api` keeps a decrypted secret in memory for at most 60 seconds, so a revocation takes effect within that time.

**Console**

[ADR-0022](0022-console-sign-in-with-a-second-factor.md) decides sign-in, second factor, step-up and roles. Keycloak is
the identity provider. It replaced Dex, which has no second factor. It has one client for each console, and `edge-api`
checks the token's audience.

**Staff**
- Which marketplace a person belongs to is stored in `edge`. Operator roles come from the token.
- A `marketplace_admin` binds, lists and unbinds their marketplace's staff (`/v1/staff`, console only; binding and
  unbinding need step-up). They cannot unbind its last `marketplace_admin` (`INVALID_STATE`).
- An `ops_admin` binds only when the marketplace has no `marketplace_admin`: the first one, or recovery. Otherwise
  `INVALID_STATE`. They may unbind anyone, with a reason.
- A binding is only ever inserted, and only with a marketplace role. A subject already bound anywhere is refused
  (`SUBJECT_ALREADY_BOUND`). An unbind must name a binding of that marketplace.
- One person serves one marketplace. There is no invitation flow, so a binding typed for the wrong person gives that
  person access.
- Unbinding takes effect at once, because `edge-api` reads the binding on every request. Removing an operator role at
  the identity provider takes effect within the 5-minute life of a token.
- After an unbind the console lists the API keys that person created and the webhook endpoints they registered or
  rotated, and asks the admin to revoke or rotate. A copied secret works until then.
- Alerts: an operator binds an admin to a marketplace that already has an API key; an operator unbinds a marketplace's
  last admin.
- Limit: an `ops_admin` can still take over a marketplace. They unbind its admins, bind an account they control, and
  that account creates a key. It is audited and alerted, not prevented. A real deployment would require a second
  operator.

**Marketplaces**
- A marketplace is `PENDING` (its ledger accounts are being opened), `ACTIVE` or `SUSPENDED`.
- An `ops_admin` suspends and resumes, with a written reason. `edge-api` then refuses commands from its keys and its
  console, within 60 seconds. Reads still work. Payouts and refunds already reserved are not stopped.
- To contain a compromised marketplace an `ops_admin`, with a reason, can list its webhook endpoints (no secrets) and
  delete one: `GET /ops/v1/marketplaces/{id}/webhook-endpoints` and
  `DELETE /ops/v1/marketplaces/{id}/webhook-endpoints/{endpointId}`.
- Before a resume, the operator console shows its keys, endpoints and staff, with what changed in the 30 days before
  the suspension.

**Inside Atlas**
- Every internal call carries a signed token (JWT, EdDSA) that lives 60 seconds. It names the issuer, the one service
  being called, the actor, the role, and a marketplace id or the scope `platform`. For a console caller the role is
  one of the five console roles. For a call made with an API key it is `marketplace_api`. A
  call that a service starts itself carries `service`.
- Each service that makes calls (`edge-api`, `payments`, `recon`) has its own key pair. The private key is in Secrets
  Manager, for that service only. Public keys are configuration given to every receiver.
- `ledger` and `webhook-dispatcher` call no other service and hold no signing key.
- Every receiver checks signature, issuer, audience and expiry, then [an allow-list](../03-architecture.md#32-synchronous-calls)
  of callers, methods and scopes.
- The tenant is taken only from the token, never from a request body or path.
- `ledger` refuses an entry whose accounts are not all owned by the token's marketplace or by the platform.
- The [table of who may use which secret](../03-architecture.md#46-database-roles) covers the KMS keys, webhook
  secrets, bank secrets and signing keys. The policies will be written in Terraform and checked by the policy scan.
- Limit: LocalStack's free plan does not enforce those policies. In every environment of this project a compromised
  service could read another's secret. The isolation is designed and reviewed, not demonstrated.

**Data**
- Every tenant-owned row carries `marketplace_id`. `bank_credits.marketplace_id` is empty until the credit is matched.
- `ledger` and `payments` use PostgreSQL row-level security with four
  [database roles](../03-architecture.md#46-database-roles):
  - a migrator, which owns the schema and is used only by the migration job;
  - a tenant role. Each transaction sets the marketplace id as a transaction-local setting, and policies compare the
    row's `marketplace_id` with it. With no setting, no row is visible;
  - a platform role, for named paths with no single marketplace. In `ledger`: posting an entry (it touches a
    marketplace's account and a platform account), the trial balance and operator queries. In `payments`: bank
    ingestion before a credit is matched, the schedulers and operator actions;
  - a `checker` role, read-only, which sees every marketplace. Only the invariant checker uses it. It is present in
    every database.
- The tables use `FORCE ROW LEVEL SECURITY`, and the tenant role does not own them.
- Posting an entry runs under the platform role. It will be one small code path with its own tests.
- `edge`, `recon` and `webhooks` have no row-level security. `recon` holds no marketplace data. `edge` and `webhooks`
  filter by marketplace in every query, with a cross-tenant test per endpoint.

Mutual TLS between services is a stretch goal in milestone 6.

## Consequences

- Better: a captured request cannot be changed, and can be replayed only briefly, with no second effect.
- Better: a missing tenant filter in tenant work is still caught by row-level security in the two core services.
- Better: by design a compromised dispatcher cannot forge an internal token. This relies on the secret policies, which
  are not enforced in this project.
- Cost: paths under the platform role are not protected by row-level security. They are kept to a named list.
- Cost: the `checker` credential can read every marketplace's rows. No service holds it.
- Cost: an `ops_admin` can take over a marketplace with audited commands.
- Cost: integrators must implement request signing.
- Cost: every service must verify the token, and tests must cover each endpoint.

## Alternatives considered

- **Bearer API keys.** Not chosen: replayable, and no body integrity.
- **OAuth client credentials for marketplaces.** A fair alternative. Not chosen: a bearer token does not sign the
  request body.
- **One signing key shared by the services.** Not chosen: any holder could pose as any other.
- **Trusting a tenant id in the request.** Not chosen: any caller could name another tenant.
- **A schema or database per tenant.** Not chosen: operational weight not needed at this scale.
