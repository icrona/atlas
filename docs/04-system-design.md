# System design

> Status: design. As of milestone 2, the ledger's part is built: posting an entry (section 3), its tables and its
> gRPC methods. The public API, `payments`, events on Kafka and the flows are not built yet. `edge-api` has only a
> development route that reads a balance.

This document answers how Atlas behaves: its API, how one instruction takes effect exactly once, how money is posted,
what can go wrong in each flow, and what each service stores. It uses the words of the [domain model](02-domain-model.md).

## Contents

1. [Public API](#1-public-api)
2. [Exactly once](#2-exactly-once), with [bank facts](#bank-facts) and the [outbox and inbox](#outbox-and-inbox)
3. [How an entry is posted](#3-how-an-entry-is-posted)
4. [State machines](#4-state-machines)
5. [Flows](#5-flows): [S0](#s0-onboard-a-marketplace), [S1](#s1-take-a-payment), [S2](#s2-unmatched-credit), [S3](#s3-release), [S4](#s4-refund),
   [S5](#s5-payout-happy-path), [S6](#s6-payout-with-an-unknown-outcome), [S7](#s7-reconciliation),
   [S8](#s8-webhook-delivery)
6. [Data model](#6-data-model)
7. [Event topology](#7-event-topology)
8. [Reconciliation and webhook rules](#8-reconciliation-and-webhook-rules)

## 1. Public API

The API is REST under `/v1`. It is written first in OpenAPI, in `contracts/`, and then implemented.

| Area | Endpoints |
|---|---|
| Sellers | `POST /v1/sellers`, `GET /v1/sellers`, `GET /v1/sellers/{id}`, `GET /v1/sellers/{id}/balances`, `PUT /v1/sellers/{id}/payout-destination` |
| Payments | `POST /v1/payments`, `GET /v1/payments` (filters: seller, state), `GET /v1/payments/{id}`, `POST /v1/payments/{id}/release`, `POST /v1/payments/{id}/refund` |
| Payouts | `POST /v1/payouts`, `GET /v1/payouts`, `GET /v1/payouts/{id}` |
| Webhooks | `GET /v1/webhook-endpoints`, `GET /v1/webhook-deliveries`, `POST /v1/webhook-deliveries/{id}/replay` |
| Changes to webhook endpoints | `POST /v1/webhook-endpoints`, `DELETE /v1/webhook-endpoints/{id}`, `POST /v1/webhook-endpoints/{id}/rotate-secret`, `POST /v1/webhook-endpoints/{id}/test`. Console only. |
| API keys | `POST /v1/api-keys`, `GET /v1/api-keys`, `DELETE /v1/api-keys/{keyId}`. Console only. |
| Staff | `POST /v1/staff`, `GET /v1/staff`, `DELETE /v1/staff/{subject}`. Console only. |
| Access log | `GET /v1/audit`: the marketplace's own access changes. Console only. |
| Operator | `/ops/v1/...`, listed below |
| Bank-facing | `POST /bank/v1/credit-notifications`, `POST /bank/v1/transfer-status` |
| Development only | `/dev/v1/simulator/...`, forwarded by `edge-api` to `bank-sim`. It exists only in the `local` and `ci` profiles, on the operator host, and needs `ops_admin`. The routes are [listed below](#development-routes). |

| Operator area | Routes |
|---|---|
| Marketplaces | `POST /ops/v1/marketplaces`, `GET /ops/v1/marketplaces`, `GET /ops/v1/marketplaces/{id}`, `POST /ops/v1/marketplaces/{id}/suspend`, `POST /ops/v1/marketplaces/{id}/resume` |
| Marketplace staff | `POST /ops/v1/marketplaces/{id}/staff`, `GET /ops/v1/marketplaces/{id}/staff`, `DELETE /ops/v1/marketplaces/{id}/staff/{subject}` |
| Fee rule | `PUT /ops/v1/marketplaces/{id}/fee-rule` |
| API keys | `GET /ops/v1/marketplaces/{id}/api-keys` (names and dates, never secrets), `DELETE /ops/v1/marketplaces/{id}/api-keys/{keyId}` |
| Webhook endpoints | `GET /ops/v1/marketplaces/{id}/webhook-endpoints` (never secrets), `DELETE /ops/v1/marketplaces/{id}/webhook-endpoints/{endpointId}` |
| Ledger | `GET /ops/v1/accounts` (served by `ledger.ListAccounts`), `GET /ops/v1/entries`, `GET /ops/v1/trial-balance` |
| Reconciliation | `GET /ops/v1/statements`, `GET /ops/v1/breaks`, `POST /ops/v1/breaks/{id}/resolve` |
| Attention queue (the things a person must look at) | `GET /ops/v1/attention-items`, `POST /ops/v1/attention-items/{id}/close` |
| Bank credits | `POST /ops/v1/bank-credits/{ref}/assign`, `POST /ops/v1/bank-credits/{ref}/return`, `POST /ops/v1/bank-credits/{ref}/offset` |
| Unknown outcomes | `POST /ops/v1/payouts/{id}/mark-not-paid`, `POST /ops/v1/refunds/{id}/mark-not-paid` |
| Audit | `GET /ops/v1/audit` |

- **Bodies.** Requests and responses are `application/json`. Errors are `application/problem+json`. The OpenAPI contract
  in `contracts/` fixes the shape of each field, not this document.
- **Status of a success.** A `POST` that creates a resource answers 201 with it. A command on an existing resource, and
  every read, answers 200.
- **Lists** use cursor pagination. They take `limit` and `cursor`, and return `items` and `next_cursor`. `limit` is 20
  by default and at most 100. `next_cursor` is present when there is another page.
- **Reads from standbys.** A standby is a PostgreSQL server that follows the primary. Only list and explorer queries
  may read one: lists of payments, payouts and sellers, the ledger explorer, statements and breaks, delivery history
  and the audit trail. They can be a few seconds behind. Every command, balance check and idempotency lookup, and every
  read of one resource by id, uses the primary. If no standby is within 5 seconds of the primary, lists use the primary
  too ([ADR-0019](adr/0019-postgresql-replication-failover-and-scaling.md)).
- **A payment** read by id includes its timeline: the list of its state changes. It also includes its refund, if any:
  the refund's id, state, amount and, when it was returned, its reason. There is no refund route. When a payment has
  had several refunds, it is the latest.
  `POST /v1/payments/{id}/refund` answers 200 with the payment.
- **A returned payout or refund** shows its reason when read (`REJECTED_BY_BANK`, `MARKED_NOT_PAID` or
  `SETTLE_REVERSED`), so a marketplace that missed the webhook can still learn it.
- **A payment's expiry** can be set at creation, from 15 minutes to 7 days. The default is 24 hours.
- **Times** are RFC 3339 in UTC.
- **Account numbers** are strings of digits.
- **Amounts** are `{"amount": 10000, "currency": "SGD"}`: a whole number of minor units (here, cents). This is 100.00.
- **Errors** use RFC 9457 problem details, a standard JSON shape for HTTP errors: `type`, `title`, `status`, `detail`
  and `instance`. Atlas adds `code`, one of the [error codes](#error-codes), and `trace_id`. `type` is `about:blank`,
  `title` is the status phrase and `detail` is a sentence for a person. `VALIDATION_FAILED` adds `errors`: a list of
  `field` and `problem`. A caller branches on `code`, never on the text.
- **Trace id.** A trace is the record of one request's path through the services. Every response carries its id in an
  `X-Trace-Id` header. A caller's `traceparent` header (the W3C header that names a trace) is not used as the parent:
  `edge-api` starts its own trace and records the caller's as a link. The full rule is in the
  [operations view](05-operations-view.md#traces).
- **Marketplace credentials** are a key id and a signing secret. A request never carries the secret.
- **Signature.** Each request from a marketplace's backend or from the bank, and each webhook, carries
  `Atlas-Signature: t=<unix time>,v1=<signature>`. Console requests carry a token instead. HMAC is a signature made with a
  shared secret. One signed string serves all three directions:
  `v1 = hex(HMAC-SHA256(secret, "{t}.{METHOD}.{path with query}.{idempotency key}.{SHA-256 of the body, hex}"))`.
  - `t` is Unix time in seconds. The path with query is exactly what was sent, for example `/v1/payments?state=HELD`,
    or the path alone when there is no query. The hash is over the raw bytes of the body. With no body it is the hash
    of the empty string.
  - The signature and the body hash are written in lower-case hex. The secret is used as the bytes of the string shown
    at creation.
  - Two signatures in one header are written `t=...,v1=...,v1=...`. The request is good if one of them is right.
  - Marketplace to Atlas: the request names its key in `Atlas-Key-Id`. The idempotency slot is the `Idempotency-Key`
    header, or empty for a `GET`. A captured request cannot be replayed under a new key.
  - Bank to Atlas: the slot is the bank's message id, sent in `Bank-Message-Id`.
  - Atlas to a marketplace (webhooks): the slot is the event id, sent in `Atlas-Event-Id` and as `id` in the body.
  - **The string reads one way only.** An `Idempotency-Key` is 1 to 64 characters from letters, digits, `-` and `_`. The
    bank's message id and Atlas's event ids follow the same rule. With no dot in the key and none in the hash, the
    string can be split in one way, from the right. A key that breaks the rule is refused with `VALIDATION_FAILED`.
  - A request to Atlas whose `t` is more than five minutes from Atlas's clock is rejected. Each webhook attempt is
    signed with a fresh `t`. A marketplace should refuse a webhook whose `t` is more than five minutes old.
- **Idempotency.** Every mutating request from a marketplace or an operator must carry `Idempotency-Key`. The key is
  unique within its scope: the marketplace, or the operator for `/ops/v1` routes. The bank's calls and `/dev/v1` carry
  none.
- **Operator actions** require a written reason: the corrections of `ops_agent` (assign, return, offset, mark as not
  paid, resolve a break, close an attention item) and these of `ops_admin` (fee rule, suspend, resume, bind and
  unbind staff, revoke a key, delete a webhook endpoint). A marketplace admin's actions need no reason.
- **Bank calls** into Atlas are signed. `edge-api` verifies them and forwards to `payments`.

### Who may call what

| Caller | Proves itself with | May call |
|---|---|---|
| A marketplace's backend | API key signature | `/v1`, except API keys, staff, the access log and changes to webhook endpoints |
| Marketplace staff, in the console | Token with a second factor | `/v1` reads. With `marketplace_admin` also: API keys, staff, the access log, webhook endpoints, the test event, secret rotation and replay |
| An operator, in the console | Token with a second factor and an operator role | `/ops/v1`, on the operator host. `/dev/v1` too, where it exists |
| The bank | The bank's signature | `/bank/v1` |

- **Console-only routes accept only a console token.** They are API keys, staff, the access log and changes to webhook
  endpoints (register, delete, rotate a secret, send a test event). A leaked API key cannot create another key. It
  cannot silence or redirect the `seller.payout_destination_changed` event either.
- **About webhooks an API key may do three things:** list endpoints, list deliveries and replay a delivery.
- **Two audiences.** Each console is its own client at the identity provider, and a token's audience names one of them.
  `edge-api` requires the operator audience on `/ops/v1` and `/dev/v1`, and the marketplace audience on console calls to
  `/v1`.
- **The operator host.** The operator console and `/ops/v1` are served on their own host name. The marketplace host does
  not route `/ops/v1`. In a real deployment the operator host is reachable only from the company's network. In `kind` it
  is a second Ingress host: the routing rule is shown, the network restriction is not.
- **The console has no route that moves a marketplace's money.** Release, refund and payout exist only on the signed
  API. But a `marketplace_admin` session can create an API key, and a key moves money. The marketplace console reads,
  and manages keys, staff and webhooks. The operator console acts only through the fixed corrections.
- `/dev/v1` is served on the operator host, in the `local` and `ci` profiles only, and needs `ops_admin`. In `kind` it
  does not exist.

### Roles

| Role | Held by | Route groups it allows |
|---|---|---|
| `ops_viewer` | An operator | Every `GET` under `/ops/v1` |
| `ops_agent` | An operator | Every `GET` under `/ops/v1`; the corrections: bank credits (assign, return, offset), break resolve, mark as not paid, attention item close |
| `ops_admin` | An operator | Every `GET` under `/ops/v1`; marketplaces (create, suspend, resume), fee rule, staff (bind when there is no `marketplace_admin`, unbind), API key revoke, a marketplace's webhook endpoints (list, delete); `/dev/v1` |
| `marketplace_viewer` | Marketplace staff | `GET` under `/v1` for their own marketplace, except API keys, staff and the access log |
| `marketplace_admin` | Marketplace staff | The same reads; API keys, staff, the access log, webhook endpoints, the test event, secret rotation and replay |

- `ops_agent` and `ops_admin` are separate grants, because correcting money and administering marketplaces are different
  duties. One person may hold both.
- Operator roles come from the identity provider's token.
- A staff member's marketplace is stored in `edge` (`console_roles`). The audit trail records every bind and unbind.
- An operator is never marketplace staff. A token that carries an operator role is refused on `/v1`, whatever is
  bound to its subject.
- Unbinding a staff member takes effect at once: `edge-api` reads the binding on every request. Removing an operator
  role at the identity provider takes effect within the 5-minute life of a token.
- There is no self-registration. Creating people is the identity provider's job, outside Atlas.
- A binding names a subject: the `sub` value the identity provider gives a person. `edge-api` does not ask the
  identity provider whether the subject exists. A binding to a subject nobody holds gives nobody access. The console
  shows a binding as unused until that person's first request (`console_roles.first_seen_at`).

**A marketplace manages its own staff.**

- A `marketplace_admin` binds and unbinds the staff of their marketplace, with step-up. They cannot unbind its last
  `marketplace_admin`: `INVALID_STATE`.
- An `ops_admin` may bind only when the marketplace has no `marketplace_admin`: the first admin, or recovery after the
  last one left. Otherwise the answer is `INVALID_STATE`. An `ops_admin` may unbind anyone, with a reason.
- For both, a bind only inserts. A subject that is already bound anywhere is refused with `SUBJECT_ALREADY_BOUND`. The
  role is `marketplace_viewer` or `marketplace_admin`, nothing else. An unbind must name a binding of that marketplace.
- One person serves one marketplace. That is a declared limit.
- When a person is unbound, the console lists the API keys they created and the webhook endpoints they registered or
  whose secret they rotated. It asks the admin to revoke or rotate them. A secret someone copied keeps working until
  then.
- Two alerts: an operator binds an admin to a marketplace that already has an API key, and an operator unbinds a
  marketplace's last admin.
- **Residual risk.** An `ops_admin` can still take over a marketplace: unbind its admins, bind an account they control
  and create a key with it. It takes two audited commands and raises an alert. A real deployment would require a second
  operator.
- A binding typed for the wrong person gives that person access. Version 1 has no invitation flow. That is a declared
  limit.

**The access log.** `GET /v1/audit` shows a `marketplace_admin` the marketplace's own access changes: keys, staff,
webhook endpoints and suspensions, with who and when. Version 1 sends no push notice of a new key. That is a residual
risk.

### Console sign-in, step-up and sessions

The identity provider is Keycloak ([ADR-0022](adr/0022-console-sign-in-with-a-second-factor.md)). It owns passwords,
second factors, recovery, lockout and sign-in sessions. Atlas stores none of them. Atlas reads only the standard claims
`sub` (who), `acr` (how they signed in), `auth_time` (when) and a roles claim.

- **Second factor.** Every console sign-in needs a passkey (WebAuthn) or a one-time code. A one-time code can be phished
  in real time, so a real deployment should require passkeys for operators.
- **Checks on every console request.** `edge-api` checks the token's signature, issuer, audience and expiry, then that
  `acr` is the second-factor level. Otherwise it refuses with `SECOND_FACTOR_REQUIRED`.
- **The provider's keys.** `edge-api` checks tokens with the identity provider's public keys, which it fetches and
  caches. If it starts while the provider is down and has no keys yet, it still starts and serves signed API traffic and
  bank calls. It refuses console requests with 503 `IDENTITY_PROVIDER_UNAVAILABLE` until it has the keys.
- **Step-up.** A sensitive action is accepted only if `auth_time` is within the last 5 minutes. Sensitive actions are
  every `POST`, `PUT` and `DELETE` under `/ops/v1` and, for marketplace staff, creating or revoking an API key, binding
  or unbinding staff, registering or deleting a webhook endpoint and rotating a webhook secret. The test event, a replay
  and `/dev/v1` need no step-up.
- Otherwise `edge-api` answers 401 `STEP_UP_REQUIRED`. The console sends the user to the identity provider with
  `max_age=0`, and the user signs in again with the second factor.
- Both refusals are challenges in the form of RFC 9470, the OAuth standard for step-up: status 401 and
  `WWW-Authenticate: Bearer error="insufficient_user_authentication"`, with `acr_values` when a second factor is
  missing and `max_age` when the sign-in is too old.
- That redirect reloads the page. So the console keeps the pending command (route, body and `Idempotency-Key`, never a
  token) in the browser's session storage, for that tab, for at most 5 minutes. On return it shows the command, asks for
  confirmation and sends it with the same key.
- **What step-up is not.** It is a 5-minute window, not an approval of one command. Inside it, a stolen token or a
  script injected into the page can run every sensitive command, more than once. That is a residual risk.
- **Tokens.** Access tokens live 5 minutes, are kept in memory only, never in browser storage, and are renewed through
  the identity provider's session.
- **Sessions.** An operator's session ends after 15 minutes without activity and after 8 hours at most. A marketplace
  staff session: 30 minutes and 12 hours. Signing out ends the session at the identity provider.
- **Browser rules.** The rules for cookies, cross-origin calls, scripts, framing and token renewal are in
  [ADR-0018](adr/0018-console-as-a-react-single-page-app.md#browser-rules).

### Error codes

`code` is stable. The contract in `contracts/` lists the codes each route can return.

| Code | Status | Returned when |
|---|---|---|
| `VALIDATION_FAILED` | 400 | The request does not fit the contract: a missing or malformed field, a currency other than SGD, a webhook URL the [address guard](#webhook-rules) refuses, an `Idempotency-Key` with other characters, an expiry outside its limits, a mark as not paid without `bank_confirmed`. The body lists the fields in `errors`. |
| `IDEMPOTENCY_KEY_REQUIRED` | 400 | A mutating request has no `Idempotency-Key`. |
| `INVALID_SIGNATURE` | 401 | The signature is missing, wrong or outside the five-minute window, or the key id is unknown or revoked. One code for all four, so a caller cannot probe which. |
| `INVALID_TOKEN` | 401 | A console token is missing, expired or not valid. |
| `SECOND_FACTOR_REQUIRED` | 401 | A console request's token does not show a second factor. |
| `STEP_UP_REQUIRED` | 401 | A sensitive action comes more than 5 minutes after sign-in. |
| `FORBIDDEN` | 403 | The caller's role does not allow the route, or an API key calls a console-only route. |
| `MARKETPLACE_SUSPENDED` | 403 | A command comes from the API key or console of a `SUSPENDED` marketplace. |
| `NOT_FOUND` | 404 | The resource does not exist in the caller's marketplace. A resource of another marketplace gets the same answer. |
| `IDEMPOTENCY_CONFLICT` | 409 | An `Idempotency-Key` is used again in its scope for a different request. |
| `REQUEST_IN_PROGRESS` | 409 | The same key is still being worked on. Sent with `Retry-After`. |
| `RESOURCE_BUSY` | 409 | Another command holds the [claim](#saga-steps-that-call-the-ledger) on the resource, for example a release racing a refund. Also a break resolved with `REVERSE` or `WRITE_OFF` while a row it needs is [busy](#resolutions). Sent with `Retry-After`. |
| `INVALID_STATE` | 409 | The resource's state does not allow the command: releasing or refunding a payment that is not `HELD`, replaying a delivery that is not `DEAD`, marking an instruction as not paid before its 24 hours or after it ended, suspending a `PENDING` marketplace, assigning a credit that is not `UNMATCHED`, unbinding a marketplace's last admin, an `ops_admin` binding staff to a marketplace that has an admin, a resolution the break does not allow. |
| `SUBJECT_ALREADY_BOUND` | 409 | A bind names a subject that is already bound to a marketplace, this one or another. |
| `KEY_LIMIT_REACHED` | 409 | A marketplace with five active API keys asks for another. |
| `PAYLOAD_TOO_LARGE` | 413 | A request body is over 64 KB. |
| `INSUFFICIENT_FUNDS` | 422 | The ledger refuses a release for lack of money: the payment stays `HELD`. A payout is different: it is created `DECLINED` with this code as its reason, and the answer is not an error. |
| `NO_PAYOUT_DESTINATION` | 422 | A payout is asked for a seller with no payout destination. Nothing is created. |
| `PAYOUT_NOT_SETTLED` | 422 | An `ops_agent` assigns a credit to a seller, and the payout named is not a `SETTLED` payout of that seller with an amount at least the credit's. |
| `CANNOT_REVERSE` | 422 | A break is resolved with `REVERSE` and the posting cannot be undone. The refusal is recorded on the break. |
| `RATE_LIMITED` | 429 | The caller is over its [rate limit](#limits). Sent with `Retry-After`. |
| `INTERNAL` | 500 | A defect. The trace id finds it. |
| `OVERLOADED` | 503 | The instance is shedding load. Sent with `Retry-After`. |
| `UNAVAILABLE` | 503 | A database or the key-value store that the request needs cannot be reached. Sent with `Retry-After`. |
| `IDENTITY_PROVIDER_UNAVAILABLE` | 503 | A console request arrives before `edge-api` has the identity provider's public keys. |
| `DEADLINE_EXCEEDED` | 504 | The request's deadline passed. The command may or may not have run: the caller repeats it with the same key. |

Three codes are internal, and no API caller sees them:

- `BANK_REFERENCE_ALREADY_RECORDED`: the ledger refuses to record a bank movement twice.
- `NET_CHANGED`: the ledger refuses a correction whose expected net is no longer true.
- `CAN_REVERSE`: `payments` refuses to write off a movement that can be reversed.

When one of the last two ends a resolution, the operator's answer is `INVALID_STATE` and the break is `OPEN` again.

No error uses up an `Idempotency-Key`. The edge keeps only 2xx answers ([layer 1](#the-six-layers)), so the same key can
be sent again after any error.

### Limits

| Limit | Value |
|---|---|
| Signed API, per marketplace | 100 requests a second by default, counted in one-second windows in the key-value store. The same for every marketplace in version 1. |
| Console, per user | 20 requests a second. |
| Request body | 64 KB. |
| `Idempotency-Key` | 1 to 64 characters from letters, digits, `-` and `_`. |
| Largest payment | 10,000,000.00 SGD. One platform setting, in cents, given to `edge-api` and `payments`. Both check it when a payment is created. It guards against mistakes, and it keeps the fee calculation inside 64 bits. It never applies to a bank credit. |
| Payment expiry | 15 minutes to 7 days from creation. 24 hours by default. |
| Request deadline | 3 seconds, passed on to every internal call ([calls between services](03-architecture.md#73-calls-between-services)). |
| List page | 20 by default, 100 at most. |
| API keys | Five active per marketplace. |
| Signature window | Five minutes either side of Atlas's clock. |
| Idempotency record | 24 hours at the edge, for 2xx answers only. A command that creates a row keeps its key for as long as the row lives. Any other command keeps it 90 days, in the [command log](#the-six-layers). |

- Over a rate limit the answer is 429 `RATE_LIMITED` with `Retry-After`, in seconds.
- The bank's calls are not rate limited. The bank is one known caller, and shedding protects each instance.
- The numbers are defaults chosen for the demo. None is measured.

### Development routes

They are served on the operator host, in the `local` and `ci` profiles only, and are forwarded to `bank-sim`. They need
`ops_admin`. They need no step-up, no reason and no idempotency key. In `kind` they do not exist: drill and load jobs
call `bank-sim` inside the cluster.

| Route | What it does |
|---|---|
| `POST /dev/v1/simulator/transfers` | A buyer's transfer: an amount, a virtual account and a sender account. The bank then sends its credit notification. |
| `PUT /dev/v1/simulator/faults` | Sets the faults the bank injects from now on: duplicate notifications, delays, reordering, a timeout after acting, a rejection, an "in progress" answer, a 429. |
| `GET /dev/v1/simulator/faults` | Reads the faults in force. |
| `POST /dev/v1/simulator/statements` | Produces the statement for a date. It can be asked to carry an error: a missing line, an extra line, a wrong amount, a repeated line. |

### Internal calls and onboarding

Internal calls are gRPC, defined in protobuf in `contracts/`: `ledger.v1.LedgerService`,
`payments.v1.PaymentsService`, `recon.v1.ReconService`, `webhooks.v1.WebhookService`.

**Marketplace registration** comes before seller onboarding: [S0](#s0-onboard-a-marketplace).

- The platform accounts (`BANK_SAFEGUARDING`, `SUSPENSE` and the platform `REFUNDS_IN_TRANSIT`) are created by the
  ledger's first migration.
- `payments.RegisterMarketplace` stores the fee rule only if none is stored. It never overwrites one.
- `payments.SetFeeRule` changes a fee rule. It applies to payments created after the change.
- `payments.SetPayoutDestination` sets a seller's bank account.

Seller onboarding is synchronous. `edge-api` creates the seller and calls `payments.RegisterSeller`. That calls
`ledger.OpenAccount` twice (pending, available) and stores the wallet: the two account ids. Each step is idempotent, so
a retry finishes a half-done onboarding.

Creating a payment makes no bank call. Atlas assigns virtual account numbers from a prefix it owns.

A seller's two balances are read with one call to `ledger.ListAccounts`, with the seller as the owner. The operator's
list of accounts uses the same method from milestone 4.

## 2. Exactly once

Messages and requests can arrive more than once. Atlas accepts repeats and makes sure each has one effect: promise I5
([the promises](00-problem.md#the-promises)).

### The six layers

| # | Layer | Rule |
|---|---|---|
| 1 | Edge | `Idempotency-Key` per scope, kept 24 hours in the key-value store. Only 2xx answers are stored. |
| 2 | Commands | Every command stores a scope, the idempotency key and the request hash, unique on scope and key: on the row it creates, or in the command log. |
| 3 | Ledger | `entry_answers` holds one answer per idempotency key. The first answer, an entry or a refusal for lack of money, is its answer for ever. |
| 4 | Bank instructions | The payout id or refund id is sent to the bank as its idempotency key. The id comes from the command, so the same command is always the same instruction. |
| 5 | Messages | A consumer writes the message id into an `inbox` table in the same transaction as its effect. |
| 6 | Bank facts | One bank credit or bank debit per bank reference. The ledger records a movement only when the reference's net is zero, and corrects one only when the net is the one expected. |

Layer 1, the edge:

- The scope is the marketplace, or the operator for `/ops/v1` routes.
- The record holds a hash of the request and the stored response. It is written with conditional writes, so it holds
  across instances (running copies of a service).
- **The request hash** covers the method, the path with query and the body. The same holds in every command row.
- **Only a 2xx answer is stored.** Any other answer (a refusal, 409, 422, 429, 500, 503, 504) removes the in-flight mark
  and leaves the key free. The mark is removed only if it is still this request's own.
- So a repeat after `DEADLINE_EXCEEDED` or `OVERLOADED` is never answered from the record. It reaches the idempotent
  command behind it.
- Same key and same request returns the stored response.
- Same key and a different request is `IDEMPOTENCY_CONFLICT`.
- A request still in flight is answered with `REQUEST_IN_PROGRESS`.
- A request refused for its signature, token, role, a suspension, the rate limit or the body's shape is refused before
  the record is written.
- The in-flight mark is a 60-second lease. If the `edge-api` instance dies mid-request, a retry after the lease takes
  over. This is safe because every command behind it is idempotent.
- A response that returns a secret (creating an API key, registering a webhook endpoint, rotating a secret) is stored
  without the secret. A repeat returns the resource without it. A caller that lost the secret rotates it. For an API
  key that means creating a new one and revoking the old.

Layer 2, the commands:

- The scope is the marketplace id. For an operator's command it is `platform:{operator subject}`, so two operators
  never share a key. The id of a credit's return is made from that scope and the operator's key.
- **A command that creates a row** keeps scope, key and hash on that row: `payments`, `payouts` and `refunds`. `sellers`
  and `api_keys` (in `edge`) and webhook `endpoints` are unique on marketplace and idempotency key. `marketplaces` is
  unique on the scope and idempotency key that created it.
- A repeat of "create an API key" returns the key without its secret.
- **A command that creates no row of its own** writes a row in the **command log**, the table `command_log`: scope,
  idempotency key, request hash, result and creation time. It does so in the transaction that applies the command. A
  repeat returns the stored result and applies nothing.
- The same key with a different hash is `IDEMPOTENCY_CONFLICT`, also after the edge record has expired.
- An operator's command carries the operator's `Idempotency-Key` through to the service that applies it.

| Service | Commands in its command log |
|---|---|
| `payments` | `SetPayoutDestination`, `SetFeeRule`, release, assign, offset, mark as not paid, `ReverseBankMovement`, `WriteOffBankMovement` |
| `edge` | Suspend, resume, bind and unbind staff, revoke an API key, close an attention item |
| `webhooks` | Rotate a secret, delete an endpoint, send a test event, replay |
| `recon` | Resolve a break |

- **A command that calls the ledger** is applied by its [save step](#saga-steps-that-call-the-ledger), so its row is
  written there. Until then the claim carries the command's scope, key and hash. A repeat that finds its own claim is
  told that the request is in progress.
- **Every command answered with success writes its row, also when it changed nothing**, such as a suspend of a
  marketplace that is already suspended. A command that is refused writes no row, and a repeat is judged afresh. A
  release that the ledger refuses is such a refusal: the same key can be sent again.
- **Why a log is needed.** Setting a state twice is not always harmless. A late repeat of "suspend" must not undo a
  "resume" that came after it. The log answers the repeat without touching the state.
- **Declared limit.** A command-log row is kept 90 days. A repeat after that is a new command.

**Payout and refund ids come from the command.** Each is a name-based UUID (version 5) made from the scope and the
idempotency key of the command that created it. Payouts and refunds use different namespaces, so a payout and a refund
asked for with the same key get different ids. If a payout's row is lost by a restore and the marketplace asks again
with the same key, it is the same instruction to the bank. The bank does not pay twice.

Every span (one timed step of a trace) carries the marketplace id and the ids it concerns, such as payout id, bank
reference or event id, as attributes. The full rule is in the [operations view](05-operations-view.md#traces).

### Bank facts

A bank fact is a credit or a debit the bank reports, by notification, by transfer status or enquiry answer, or on a
statement. A movement on the safeguarding account is recorded once. Every bank status and every statement line carries
the bank's value time (when the money moved, as the bank states it). Settle entries use it.

| Fact | Entry | Accepted from |
|---|---|---|
| Credit that matches a payment | `payin:{bank reference}` | Notification or statement |
| Credit that matches nothing | `unmatched:{bank reference}`, into suspense, the ledger account for money whose owner is not yet known | Notification or statement |
| Debit for an instruction that is not final | `payout-settle:{payout id}` or `refund-settle:{refund id}` | Status, enquiry answer or statement |
| Debit for a `RETURNED` instruction | `payout-late-settle:{payout id}` or `refund-late-settle:{refund id}` | Statement only |
| Debit for an instruction `SETTLED` under this reference, whose settle was written off (`written_off_at` is set) | Debit restore, `debit-restore:{bank reference}`: debit `SUSPENSE`, credit `BANK_SAFEGUARDING` | Statement only |
| Any other debit | `unmatched-debit:{bank reference}`: debit `SUSPENSE`, credit `BANK_SAFEGUARDING` | Statement only |
| Credit whose bank credit is `REVERSED`, or whose pay-in was written off | Credit restore, `credit-restore:{bank reference}`: debit `BANK_SAFEGUARDING`, credit `SUSPENSE` | Statement only |

- Only `payments` turns a bank fact into an entry. `recon` posts nothing: it asks `payments`. This holds for every
  correction too, write-offs included. `recon` only reads from the ledger: `ListEntries` and `GetBalance`.
- Every entry that touches `BANK_SAFEGUARDING` carries a bank reference, with no exception.
- Behind `payments`, the ledger holds each reference's net on that account and refuses a second recording
  ([section 3](#3-how-an-entry-is-posted)).
- A debit that names an instruction which is not final settles it, for the instruction's amount. The settle entry
  carries the bank reference.
- If the bank moved another amount, reconciliation finds it as `AMOUNT_MISMATCH`. The write-off leaves the difference
  named in `SUSPENSE`. Passing a surplus on to its owner is outside version 1.

**Only a statement can post an unmatched debit or correct a final state.**

- A status notification or an enquiry answer that names no bank instruction Atlas knows, or that contradicts a final
  state, is not applied and not posted. It raises `BankStatusContradicted`.
- **A status that finds its instruction claimed is not acknowledged.** `edge-api` answers 503 and the bank sends it
  again. So a status is applied, ignored as a repeat, or raised as `BankStatusContradicted`. It is never lost.
- `SETTLED` and `RETURNED` are final for commands, notifications and enquiries. Only a statement can correct one, at
  most once in each direction. `RETURNED` to `SETTLED` is a late settle. `SETTLED` to `RETURNED` is a settle reversal,
  when no statement shows the debit ([section 8](#8-reconciliation-and-webhook-rules)).
- A transfer the bank sends back after it settled arrives as a credit with its own bank reference. It follows
  [S2](#s2-unmatched-credit), and an `ops_agent` assigns it to the seller, naming the payout.

#### A line sent by `INGEST`

`INGEST` is the resolution by which `recon` sends a statement line to `payments`, as `IngestBankCredit` or
`IngestTransferStatus`, marked as a statement line. It is sent when the reference has no ledger entry, or entries whose
net is zero. `payments` posts one entry for it.

With no entry for the reference: `payin` or `unmatched` for a credit; the normal settle, a late settle or an unmatched
debit for a debit.

With entries whose net is zero, the complete list is:

| Line | Found | Entry | State change |
|---|---|---|---|
| Credit | Bank credit `REVERSED` | `credit-restore:{bank reference}` | Credit `UNMATCHED`, `unmatched_seq` one higher, payment link cleared |
| Credit | Bank credit in any other state with `written_off_at` set: its movement was written off after `CANNOT_REVERSE` | `credit-restore:{bank reference}`, which cancels the write-off | None. `written_off_at` is cleared |
| Debit | Instruction `RETURNED` | Late settle, or unmatched debit | As below |
| Debit | Instruction `SETTLED` under this reference with `written_off_at` set: its settle was written off | `debit-restore:{bank reference}`, which cancels the write-off | None. `written_off_at` is cleared |
| Debit | Instruction `SETTLED` under another bank reference | `unmatched-debit:{bank reference}` | None |

- A restore is for the line's amount. A credit restored to `UNMATCHED` takes the line's amount as its own, because that
  is what `SUSPENSE` holds for it.
- A line whose credit or instruction is claimed by another step waits: `payments` answers `BUSY`, and the line is sent
  again.
- A line that is already recorded, by a notification or by an earlier sending of the same line, posts nothing.
  `payments` sees it in its own rows, or the ledger answers `BANK_REFERENCE_ALREADY_RECORDED`. The break closes when the
  first `EntryPosted` arrives.
- A credit restored to `UNMATCHED` takes one of the four [exits](#s2-unmatched-credit). It can be assigned again,
  because the assignment key names this stay in `UNMATCHED`.
- An extra line that repeats a bank reference is sent under a derived reference: the bank reference, `#`, the statement
  date, `#`, the line number. It becomes an unmatched credit or an unmatched debit. It never matches a payment or
  settles an instruction.

#### Late settle

The bank said "rejected", and the statement shows that it paid. `payments` claims and tries one entry, for the
instruction's amount, with the bank reference of the line. It takes the money from where the return put it. It claims
every row it changes.

| Instruction | Needs | Entry | Afterwards |
|---|---|---|---|
| Payout | The ledger accepts it: the seller still has the money | `payout-late-settle:{payout id}`: debit `SELLER_AVAILABLE`, credit `BANK_SAFEGUARDING` | Payout `SETTLED`. `PayoutSettled`. |
| Refund of a held payment | Payment `HELD`. The refund's bank credit is the credit the payment is matched to now, and that credit is `MATCHED` | `refund-late-settle:{refund id}`: debit `SELLER_PENDING`, credit `BANK_SAFEGUARDING` | Refund `SETTLED`, payment `REFUNDED`, credit `RETURNED_TO_SENDER`. `PaymentRefunded`. |
| Return of a credit | Credit `UNMATCHED`, with an amount equal to the refund's | `refund-late-settle:{refund id}`: debit `SUSPENSE`, credit `BANK_SAFEGUARDING` | Refund `SETTLED`, credit `RETURNED_TO_SENDER`. `BankCreditClosed`. |

- **A claim is not an unmet need.** If another step holds a claim on a row it needs, the line waits. `payments` answers
  `BUSY`, the break stays `RESOLVING`, and recovery sends the line again.
- If the need is truly not met, or the ledger refuses for lack of money, the line becomes an unmatched debit. The
  shortfall is then named in `SUSPENSE`.
- The shortfall is the **whole** amount, also when the seller has spent only a part of the returned money. For a refund,
  "spent" means that the payment was released or refunded again.
- A refused payout stays `RETURNED`. One transaction clears its claim and inserts the bank debit with a claim of its
  own, so a crash loses neither.
- A later line for the same instruction does not try a refused key again. It is an unmatched debit.

#### Unmatched debit

A bank debit record (`bank_debits`) is created only from a statement line, when the line neither settles an instruction
normally nor by a late settle, and is not a debit restore. That is so when:

- it names no bank instruction Atlas knows; or
- the instruction is `SETTLED` under another bank reference; or
- the instruction is `RETURNED` and a late settle is not possible.

The instruction is not changed. If its payout or refund is claimed, the line waits as above. The first step below locks
that row, so a debit cannot be recorded against an instruction while its settle is being reversed. The record takes
three steps, so a crash cannot lose the event:

1. One transaction inserts the row `RECEIVED` with its claim.
2. `payments` posts `unmatched-debit:{bank reference}`.
3. One transaction saves `UNMATCHED` with the outbox row `BankDebitUnmatched`.

### The outbox

A service must change its database and tell others about it. It cannot do both atomically with a message broker.

- A row is written to an `outbox` table in the same transaction as the state change.
- **Each outbox row has a sequence number**, `seq`, from a database sequence. The row is inserted after the aggregate's
  row is locked in the same transaction. So for one aggregate `seq` follows commit order.
- An in-process relay selects **unpublished** rows in `seq` order. It first marks the batch as taken (`taken_at`) and
  commits. That commit waits for a standby, so no event is published from a row that only the primary holds
  ([what a commit guarantees](#what-a-commit-guarantees)). Then it publishes the batch with an idempotent producer
  and marks the rows published. It never reads "rows above a number it remembers". So a row that commits late is not
  skipped.
- **The relay is a leader-only job**: one runs at a time per service. Several relays taking rows in parallel could
  publish a key's events out of order. The relay that leads holds a PostgreSQL advisory lock (a lock the application
  takes by name) on its own session.
- If the leader's process dies, its connection closes and the lock is free. If the leader vanishes from the network, the
  database ends its session after about 15 seconds (an estimate, from the
  [timeouts](03-architecture.md#7-running-as-a-distributed-system)). The other instances try for the lock every
  5 seconds. In a short overlap the same rows are published twice, and the inbox drops the repeats. In that overlap
  an older event of a key can also arrive after a newer one. The event's version makes a consumer that keeps state
  ignore it.
- On failover (a standby taking over from a lost primary) the lock is gone with the old primary. A new leader is
  chosen, and rows not yet marked are published again.
- Delivery is at least once, in order per key.
- **Every event carries `aggregate_version`.** It is a counter on the row of the aggregate the event's key names. It
  grows with each state change and each event of that aggregate. A refund's events count on its payment, and the events
  of a credit's return count on the bank credit, because those are their keys. A ledger entry never changes, so its
  version is always 1. `BankStatusContradicted` can name something Atlas has no row for, so it carries version 0 and is
  always applied.
- **A consumer that keeps state per aggregate ignores an event older than the one it has applied.** So a dead letter
  that is sent again late cannot reopen what a newer event closed. The attention queue does this. `recon` adds up
  postings, a sum that does not depend on their order.
- **A row that can never be sent stops the relay** (the broker refuses it for good, for example because it is too
  large). The relay logs an error and tries again with backoff. It does not skip the row and does not dead-letter it:
  that would hide a fact and break the order of its key.
- The age of the oldest unpublished row is a metric with an alert.
- The outbox, the inbox and the sagas assume that a commit Atlas acknowledged is on two servers. Synchronous replication
  gives that, under the conditions in [section 3](#what-a-commit-guarantees)
  ([ADR-0019](adr/0019-postgresql-replication-failover-and-scaling.md)).

### Outbox and inbox

```mermaid
sequenceDiagram
    participant P as Producer service
    participant PDB as Producer database
    participant R as Outbox relay
    participant K as Kafka
    participant C as Consumer service
    participant CDB as Consumer database

    Note over P,PDB: BEGIN
    P->>PDB: lock the aggregate, change state, raise its version
    P->>PDB: insert outbox row (seq, event id, version, trace context)
    Note over P,PDB: COMMIT
    R->>PDB: read unpublished rows in seq order
    R->>K: publish (event id, version, traceparent)
    R->>PDB: mark published
    K->>C: deliver (event id, version, traceparent)
    Note over C,CDB: BEGIN
    C->>CDB: insert inbox row (event id)
    C->>CDB: apply effect, unless a newer version was applied
    Note over C,CDB: COMMIT
    C->>K: commit offset
```

- A crash before the producer commits leaves no state change and no event.
- A crash after publishing and before marking publishes the event again. The inbox drops the repeat.
- A crash after the consumer commits and before the offset is committed redelivers the message. The inbox drops it.
- Events with different keys can arrive in any order. Consumers do not depend on order across keys.

### Saga steps that call the ledger

A saga is a process made of several local transactions. `payments` runs them. A step that moves money has three parts.

1. **Claim.** In a short transaction, write the claim on the row the step changes. This succeeds only if the state
   allows the step and no other step holds the claim.
2. **Post.** Call `ledger.PostEntry` with the claimed key, outside any `payments` transaction.
3. **Save.** In a second transaction, save the new state, clear the claim and write the outbox row.

The state is saved after the ledger has answered.

- **The claim holds the request as the exact bytes sent.** `claim` is the ledger key. `claim_request` is the serialised
  posting request (postings, bank reference, value time, expected net, actor, reason). `claim_hash_version` says how its
  request hash is computed. `claimed_at` is the time of the claim.
- Recovery sends those bytes unchanged. So a newer version of the code cannot build a different request for the same
  key. The rolling-update drill will test recovery across two versions.
- `claim_context` holds what the save step needs and the ledger does not: the target of the step (the payment, seller or
  debit named), the scope, key and hash of the command, and the trace context.
- **The first transaction of a command writes the aggregate with its claim.** `CreatePayout` saves `REQUESTED` and the
  claim `payout-reserve:{payout id}` together. `RefundPayment` claims the payment and creates the refund row in state
  `REQUESTED` together. A crash at any point leaves a claim that can be found.
- **A step that changes several rows claims them all in one transaction**, or claims none.
- **A claimed row changes only through its claim.** A state change that posts no entry (`SUBMITTED`, `UNKNOWN`, back to
  `RESERVED`, `EXPIRED`, `OFFSET`) is made only on a row with no claim. A scheduler skips a claimed row and tries later.
- **Save is conditional on the claim alone.** It changes a row only if the claim is still the one this step set. The
  state cannot have moved under the claim. If the claim is gone, another worker has finished the step: this one stops
  and reads again.
- Two workers that run the same step get the same answer from the ledger, so it does not matter which one saves.
- A claim older than 60 seconds is picked up by the claim recovery scheduler, which runs the step again. A claim older
  than 5 minutes raises an alert.
- If the ledger refuses for lack of money, the step saves the refused outcome under the same condition and clears the
  claim. A payout becomes `DECLINED`. A release leaves the payment `HELD`, adds one to `release_attempt` and tells the
  caller. A late settle becomes an unmatched debit.
- On `BANK_REFERENCE_ALREADY_RECORDED` the step clears its claim and changes nothing. For a statement line this means a
  notification got there first. Anywhere else it is a defect, and an alert fires.
- On `NET_CHANGED` a reversal or a write-off clears its claim, changes nothing and passes the answer to `recon`.
- `IDEMPOTENCY_CONFLICT` is never expected, and `NET_CHANGED` is not expected in any other step. Either is then a
  defect: the claim stays and its alert fires.
- The ledger is not expected to refuse `refund-reserve`: the claim keeps a payment's money in place, and `SUSPENSE` has
  no limit. A refusal there is a defect. The claim stays and its alert fires.

The claim is needed because the ledger checks a seller's balance, not one payment's share of it. Without it, a release
and a refund of the same payment could both post while the seller has other held money. The claim is not a state.

### Work shared between instances

Every service can run as several instances ([running as a distributed
system](03-architecture.md#7-running-as-a-distributed-system)). No job assumes that it is alone.

| Job | How the instances share it |
|---|---|
| Outbox relay, trial-balance check, missing-statement check, finishing `PENDING` marketplaces, retention (deleting old rows), creating journal partitions ahead of time, any balance snapshot | One instance at a time: the leader |
| Sending bank instructions, enquiries, moving `SUBMITTED` to `UNKNOWN`, announcing an instruction that is not final after 24 hours, claim recovery, payment expiry, webhook deliveries, matching a statement, break recovery | All instances take due rows |

- **Leader.** It holds a session-level advisory lock, as the [outbox relay](#the-outbox) does. The work is idempotent,
  so a short overlap does no harm.
- **Due rows** are taken with `SELECT ... FOR UPDATE SKIP LOCKED`, one row at a time per worker. Two instances never
  take the same row at the same time.
- **Lease.** A taken row is leased: the taking transaction moves its next-attempt time forward and commits. No row lock
  is held while the bank, the ledger or a marketplace is called. A crash returns the row when the lease ends.
- **A result is saved only if the lease is still the worker's own**: the row still holds the time that worker wrote. A
  late result never overwrites a newer one. In claim recovery the claim plays this part.
- **The commit of a lease is also a barrier.** A bank send, an enquiry and a webhook attempt start only after it. So
  work that leaves Atlas starts from a [replicated row](#what-a-commit-guarantees).
- Claim recovery and break recovery lease with `next_attempt_at`, so `claimed_at` keeps the age of the claim.

| Work | Lease |
|---|---|
| Bank send | 30 seconds |
| Enquiry | 30 seconds |
| Webhook attempt | 30 seconds |
| Claim recovery, break recovery | 60 seconds |
| Matching a statement | 10 minutes, renewed while it runs |

Each lease is longer than the timeout of the work it covers. The timeouts of connections, locks and statements are in
the [architecture](03-architecture.md#7-running-as-a-distributed-system).

- **Loading a statement file.** The queue message is hidden for 5 minutes, and the loader extends that while it loads.
  On a stop signal the load is abandoned and rolled back, and the next receive starts it again. After five receives the
  message goes to the dead-letter queue.
- **Time.** Leases, expiry and every decision about money use the database's clock, not an instance's.
- **Failover.** Advisory locks and row locks live in the primary's memory and are lost with it. Leaders are chosen
  again, leased rows are retaken and claim recovery finishes interrupted steps.
- **Traces.** The first attempt of a piece of work continues the stored trace context. A later attempt (a retry, claim
  recovery, an enquiry, a webhook retry) starts a new trace that links to the original.

## 3. How an entry is posted

This happens in `ledger`, and it is the only way a balance changes.

1. The domain validates the entry: debits equal credits (I1), one currency, amounts above zero, at least two postings.
2. Begin a transaction. Take a transaction-scoped advisory lock on the idempotency key, so two calls with the same key
   run one after the other. Look the key up in `entry_answers`:
   - an entry for the same request hash is returned, after the confirming write below;
   - a refusal for the same request hash is returned again, after the same write;
   - a different hash fails with `IDEMPOTENCY_CONFLICT`.
3. Lock the accounts the entry touches with `SELECT ... FOR UPDATE`, in ascending account id order. One fixed order
   means no deadlocks between them.
4. If the entry touches `BANK_SAFEGUARDING`, insert or lock the reference's row in `bank_movements` and check the rule
   below against its net. If the rule refuses, roll back.
5. Apply the postings and check each account's limit (I3). On a violation, undo the changes, record the refusal in
   `entry_answers` (key, request hash, reason), commit, and answer `INSUFFICIENT_FUNDS`. The net is checked first, so a
   refusal for lack of money is never stored for an entry the net would refuse.
6. Update the balances, insert the entry and its postings, write the new net, insert the `entry_answers` row, insert
   the outbox row (`EntryPosted`), commit.

The account rows are locked from step 3 to the commit, so the ledger keeps the round trips in that time few
([measured](deep-dives/hot-accounts.md)). The savepoint and step 4 are one round trip. The writes of step 6 are one
statement.

**Ids and order.** A reader that pages `ListEntries` by account misses no entry: on one account, a later commit has a
greater entry id. An unfiltered listing is best effort.

- The entry id (UUID version 7) and `created_at` come from the database's `clock_timestamp()`, read by the statement
  of step 3, after the last account lock is taken.
- The clock can step back: a time sync, or a failover to a server with a slower clock. So the order does not rest on it.
- Each account row keeps `last_entry_id`. The posting reads it under the row lock and writes it with the balance.
- A new id is above the `last_entry_id` of every account the entry touches. If the id from the clock is not, the ledger
  takes an id just above the greatest of them: the same time, counted on by a random step.
- `created_at` is always the clock's reading. After a backward step, the time inside an id can be ahead of it. The id
  decides the partition.
- The rule holds once every instance writes `last_entry_id`. A build from before the column does not.
- One limit: a hot-account candidate that removes the row lock on `BANK_SAFEGUARDING` breaks the order on that account.

**The first answer for a key is its answer for ever: an entry, or a refusal for lack of money.** A payout that was
declined stays declined under that payout id, even if money arrives later. The marketplace sends a new payout.

**Recordings and corrections.** Every entry that touches `BANK_SAFEGUARDING` is one or the other.

| Class | Entries | Rule |
|---|---|---|
| Recording | `payin`, `unmatched`, `payout-settle`, `refund-settle`, `payout-late-settle`, `refund-late-settle`, `unmatched-debit`, `credit-restore`, `debit-restore` | Accepted only when the reference's net is zero: no row yet, or zero after a correction |
| Correction | `payin-reverse`, `settle-reverse`, `recon-writeoff` | Carries the net it expects. Accepted only when `bank_movements` holds exactly that net for the reference. Each key can be used once. |

- A refused recording answers `BANK_REFERENCE_ALREADY_RECORDED`. A refused correction answers `NET_CHANGED`.
- Neither refusal is stored in `entry_answers`, and nothing is written. The same key can be tried again once the net
  allows it. `CAN_REVERSE` is not stored either: `payments` gives that answer before it calls the ledger.
- A key that already has an entry is answered with that entry first. The net is not checked again.
- The expected net stops a correction that was decided on old facts, for example a second correction of one movement.
- An entry is reversed at most once. A restore records the reference again, so the net alone does not stop a second
  reversal of the first recording. The ledger refuses it as `VALIDATION_FAILED`.
- Only a reversal points at an entry. The ledger refuses the pointer on any other kind as `VALIDATION_FAILED`.
- A correction never expects a net of zero: there is nothing to correct. It is refused as `VALIDATION_FAILED`.
- This is the ledger's second line of defence behind `payments`.

The ledger also checks who is asking:

- Every account in an entry belongs to the marketplace named in the caller's token, or is a platform account.
- A token with platform scope may post only if it comes from `payments`. `recon` may only read.

### What a commit guarantees

Synchronous replication is set to method `any`, number 1, data durability `required`
([ADR-0019](adr/0019-postgresql-replication-failover-and-scaling.md)). **A commit that Atlas acknowledged is on two
servers.** It survives the loss of any one server. Two conditions apply: one server is lost at a time, and the commit's
wait was not cut short.

PostgreSQL writes a commit to the primary's disk before it waits for the standby. So a commit that was **not**
acknowledged may or may not survive. Three rules follow.

- **Atlas never cuts a commit short.** No statement timeout applies to `COMMIT`: the session sets it to zero first. A
  request deadline does not cancel a commit in progress.
- **An unclear end is an unknown outcome.** A broken connection or a warning at `COMMIT` is never success and never
  refusal. The caller repeats with the same key.
- **"Already done" is said only after a standby has it.** A repeat of `PostEntry` that finds its key in `entry_answers`
  first writes `entry_answers.confirmed_at` and commits. That commit waits for a standby, which by then holds everything
  before it. Only then does the ledger answer.
- **The same holds in every service.** A repeat that is answered from a command row or from the command log first
  writes `confirmed_at` on that row and commits. Only then does the service answer. So a caller is never told
  "done" about a payout destination, a suspension or a revoked key that a failover could still lose.
- **A repeated bank notification or status is acknowledged the same way.** Before it is acknowledged,
  `confirmed_at` is written on the bank credit or the instruction and committed.
- **A read is not a promise.** Reads do not wait for a standby. A read can show a state that a failover then loses.
  Callers act on the answers to their commands and on webhooks, which both start from replicated rows.

A primary cut off from its standbys cannot acknowledge a commit. Whether a wait that is cancelled returns success with a
warning is unverified. The rules above do not depend on it. Milestone 5 tests it.

### The hot account

**Why it is hot.** `BANK_SAFEGUARDING` is in every entry that moves money through the bank. A row lock in PostgreSQL is
held until the transaction commits, and a commit waits for the write-ahead log to reach disk. So entries on this account
run one at a time. One divided by the commit time is an upper bound on their rate. The real ceiling is lower, because
the lock is also held for the statements before the commit.

- With a commit of 2 to 5 ms the bound is 200 to 500 entries per second on one account. This was the estimate before
  milestone 2, for one server with no standby.
- The target is 300 per second ([targets](01-scope.md#targets)), on one PostgreSQL server.
- Milestone 2 measured the plain design on a laptop, not on the reference hardware
  ([deep dive](deep-dives/hot-accounts.md)). There the flush was not the cost: the row was held mostly for round trips
  and application work. The target is not shown to be met or missed.

**What replication costs.** In the reference topology a commit waits until one standby has it on disk (synchronous
replication by quorum). Each commit then pays a network round trip and a second disk write, so the ceiling drops. The
price buys [what a commit guarantees](#what-a-commit-guarantees). No throughput target is claimed for this topology.
Milestone 5 measures it and reports the figure.

**What does not help.**

- Group commit (one disk flush for several commits) cannot batch transactions that wait for one row.
- An atomic `balance = balance + x` still takes the row lock until commit.

**Candidates.** A snapshot here is a saved balance as of a known posting.

| Candidate | Write path | Read path | What it costs |
|---|---|---|---|
| 1. Baseline | Stored balance under a row lock, for every account | One row | Throughput is bound by commit time |
| 2. No stored balance for unchecked accounts | `BANK_SAFEGUARDING` has no limit to check, so its postings are only inserted | A snapshot plus the postings after it | Writes no longer queue. Reads cost a short range scan, and a job moves the snapshot forward. |
| 3. Balance deltas | Postings on the hot account append a delta row | The stored balance plus deltas not yet folded in | The shape of 2, with one more table and a job that folds |
| 4. Shards | Sixteen sub-accounts, picked by a hash of the entry id | The sum of sixteen rows | The lock model stays. Contention drops by the number of shards. |

**What must still hold for any candidate.**

- Promise I4 is computed from one consistent snapshot of the database.
- Limits on seller accounts are still checked under their own row lock.
- A balance snapshot may move only past postings that no open transaction can precede. Or each folded posting is marked
  in the same transaction. Otherwise a posting that commits late is never counted.
- `recon` is not affected, because it keeps its own table of bank postings.

**How the choice was to be made (milestone 2).**

- Run each candidate at 1, 8 and 32 concurrent clients on the reference hardware.
- Record entries per second, 99th percentile latency and lock wait time.
- Run the invariant checker after each run.
- Choose the simplest candidate that sustains twice the target with the 99th percentile under 150 ms. If the baseline
  does, keep the baseline.

**What was chosen.** The baseline, with a shorter hold. Candidate 2 was not built. This differs from the rule above, for
the reasons in the [amendment to ADR-0007](adr/0007-double-entry-ledger-with-stored-balances.md#amendment-milestone-2).

In milestone 5 the benchmark is run on the reference topology, with a synchronous standby, and the choice is opened
again.

## 4. State machines

### Marketplace

```mermaid
stateDiagram-v2
    [*] --> PENDING: "created by ops_admin"
    PENDING --> ACTIVE: "accounts opened, fee rule stored"
    ACTIVE --> SUSPENDED: "suspend, with a reason"
    SUSPENDED --> ACTIVE: "resume"
```

Rules of `SUSPENDED`:

- Only an `ops_admin` suspends and resumes. A `PENDING` marketplace cannot be suspended.
- Suspending a suspended marketplace, or resuming an active one, changes nothing and returns the current state.
- Commands from the marketplace's API keys and console are refused with `MARKETPLACE_SUSPENDED`. Reads still work.
- Money already moving is not stopped. Bank credits are still recorded and held. Webhooks still go out. Operators can
  still correct.
- **Residual risk.** A suspension does not stop payouts and refunds already reserved. They run to their end.
- While a marketplace is compromised, an `ops_admin` can revoke its API keys, delete its webhook endpoints and unbind
  its staff, each with a reason.
- Before a resume, the operator console shows the marketplace's keys, endpoints and staff, with what changed in the
  30 days before the suspension.
- `edge-api` enforces it. It takes effect within 60 seconds, the life of its key cache.
- Version 1 sends no webhook for a suspension or a key change. Both are in the audit trail and on the console.
- Closing a marketplace is outside version 1: its balances would have to be paid out first.

### Payment

```mermaid
stateDiagram-v2
    [*] --> AWAITING_PAYMENT
    AWAITING_PAYMENT --> HELD: "bank credit matches (payin) or is assigned (suspense-assign)"
    AWAITING_PAYMENT --> EXPIRED: "expiry passes with no credit"
    HELD --> AWAITING_PAYMENT: "pay-in reversed (payin-reverse)"
    HELD --> RELEASED: "release command (release)"
    HELD --> REFUNDING: "refund command (refund-reserve)"
    REFUNDING --> REFUNDED: "bank confirms (refund-settle)"
    REFUNDING --> HELD: "rejected or marked not paid (refund-return)"
    HELD --> REFUNDED: "statement shows the debit (refund-late-settle)"
    REFUNDED --> HELD: "no statement shows the debit (settle-reverse)"
    RELEASED --> [*]
    REFUNDED --> [*]
    EXPIRED --> [*]
```

- Entering `REFUNDING` also creates a bank instruction.
- A payment whose refund was returned goes to the attention queue.
- A refused release leaves the payment `HELD`. It can be tried again: each try has its own number, `release_attempt`.
- A pay-in reversal happens only to resolve a break. A payment already past its expiry can then expire.
- `REFUNDED` is final for commands. Only a statement correction leaves it.
- A refund the bank keeps rejecting leaves the payment `HELD`. That is a declared limit.

### Payout

```mermaid
stateDiagram-v2
    [*] --> REQUESTED
    REQUESTED --> DECLINED: "ledger refuses, no funds"
    REQUESTED --> RESERVED: "payout-reserve"
    RESERVED --> SUBMITTED: "bank accepted"
    RESERVED --> UNKNOWN: "timeout or server error"
    RESERVED --> SETTLED: "bank confirms (payout-settle)"
    RESERVED --> RETURNED: "rejected or marked not paid (payout-return)"
    SUBMITTED --> UNKNOWN: "no final status for 15 minutes"
    UNKNOWN --> SUBMITTED: "enquiry, bank is working on it"
    UNKNOWN --> RESERVED: "enquiry, never received"
    SUBMITTED --> SETTLED: "bank confirms (payout-settle)"
    UNKNOWN --> SETTLED: "bank confirms (payout-settle)"
    SUBMITTED --> RETURNED: "rejected or marked not paid (payout-return)"
    UNKNOWN --> RETURNED: "rejected or marked not paid (payout-return)"
    RETURNED --> SETTLED: "statement shows the debit (payout-late-settle)"
    SETTLED --> RETURNED: "no statement shows the debit (settle-reverse)"
    DECLINED --> [*]
    SETTLED --> [*]
    RETURNED --> [*]
```

**What happens in each open state.**

| State | Event | Next |
|---|---|---|
| `RESERVED`: sent | The bank accepts | `SUBMITTED` |
| | A final answer: settled or rejected | `SETTLED` or `RETURNED` |
| | A timeout or a 5xx | `UNKNOWN` |
| | A 429 | Stays `RESERVED`, sent again with backoff |
| `SUBMITTED` | A final status | `SETTLED` or `RETURNED` |
| | No final status for 15 minutes | `UNKNOWN`, announced at once |
| `UNKNOWN`: enquiry | Settled or rejected | `SETTLED` or `RETURNED` |
| | "Not found" | `RESERVED`, sent again with the same key |
| | "In progress" | `SUBMITTED`. The 15 minutes start again, with no second announcement |
| | A 4xx other than "not found" and 429 | Stays `UNKNOWN`, announced with `ENQUIRY_REJECTED` |

- Enquiries are made only for `UNKNOWN`.
- A timeout is neither a failure nor a success.
- A final answer from the bank, settled or rejected, is accepted in `RESERVED`, `SUBMITTED` or `UNKNOWN`. This covers a
  bank that rejects the instruction outright, and a status that arrives before the acceptance was saved.
- A send answered with a 4xx other than 429 is a final "rejected" and leads to `RETURNED`.
- `SUBMITTED`, `UNKNOWN` and the way back to `RESERVED` post no entry. They are saved only on a payout with no
  [claim](#saga-steps-that-call-the-ledger).
- Retrying is safe only because the same idempotency key is sent.
- A settled status settles the payout for the instructed amount. If the bank moved another amount, the statement
  shows it and reconciliation opens `AMOUNT_MISMATCH` ([bank facts](#bank-facts)).
- `SETTLED` and `RETURNED` are final for commands, notifications and enquiries. A later status that disagrees raises
  `BankStatusContradicted`. Only a statement corrects them, once in each direction.
- A settle is not reversed while a bounced credit is assigned to the payout, or while a bank debit names its
  instruction.
- An `ops_agent` can mark a payout as not paid when it is `RESERVED`, `SUBMITTED` or `UNKNOWN` 24 hours after its money
  was reserved, and the operator states that the bank confirmed it was not paid
  ([S6](#s6-payout-with-an-unknown-outcome)). This ends a payout the bank keeps answering "in progress" or 429.
- **Not final after 24 hours.** For an instruction still `RESERVED`, `SUBMITTED` or `UNKNOWN` 24 hours after its money
  was reserved, a scheduler publishes `PayoutOutcomeUnknown` or `RefundOutcomeUnknown` with the reason
  `NOT_FINAL_AFTER_24_HOURS`. It is skipped if an unknown-outcome event was already published for that instruction. An
  alert fires on any such instruction.
- When a payout becomes `RESERVED`, the encrypted destination and the amount are copied onto the bank instruction. Every
  send and resend uses that copy. A later change of destination affects later payouts only.
- A payout for a seller with no destination is refused with `NO_PAYOUT_DESTINATION` before anything is created.
- The statement is the final judge. See [ADR-0012](adr/0012-unknown-bank-outcomes-are-a-state.md).

### Refund

A refund sends one bank credit back to the account it came from. It belongs to a held payment or to an unmatched credit.
The payout rules for answers, retries, corrections and marking as not paid apply to it too.

```mermaid
stateDiagram-v2
    [*] --> REQUESTED
    REQUESTED --> RESERVED: "refund-reserve"
    RESERVED --> SUBMITTED: "bank accepted"
    RESERVED --> UNKNOWN: "timeout or server error"
    RESERVED --> SETTLED: "bank confirms (refund-settle)"
    RESERVED --> RETURNED: "rejected or marked not paid (refund-return)"
    SUBMITTED --> UNKNOWN: "no final status for 15 minutes"
    UNKNOWN --> SUBMITTED: "enquiry, bank is working on it"
    UNKNOWN --> RESERVED: "enquiry, never received"
    SUBMITTED --> SETTLED: "bank confirms (refund-settle)"
    UNKNOWN --> SETTLED: "bank confirms (refund-settle)"
    SUBMITTED --> RETURNED: "rejected or marked not paid (refund-return)"
    UNKNOWN --> RETURNED: "rejected or marked not paid (refund-return)"
    RETURNED --> SETTLED: "statement shows the debit (refund-late-settle)"
    SETTLED --> RETURNED: "no statement shows the debit (settle-reverse)"
    SETTLED --> [*]
    RETURNED --> [*]
```

### Bank credit

```mermaid
stateDiagram-v2
    [*] --> RECEIVED
    RECEIVED --> MATCHED: "matches a payment (payin)"
    RECEIVED --> UNMATCHED: "matches nothing (unmatched)"
    UNMATCHED --> MATCHED: "assigned to a payment (suspense-assign)"
    UNMATCHED --> ASSIGNED_TO_SELLER: "assigned to a seller (suspense-assign)"
    UNMATCHED --> RETURNING: "return to sender (refund-reserve)"
    UNMATCHED --> OFFSET: "offset against an unmatched debit"
    RETURNING --> RETURNED_TO_SENDER: "bank confirms (refund-settle)"
    RETURNING --> UNMATCHED: "rejected or marked not paid (refund-return)"
    UNMATCHED --> RETURNED_TO_SENDER: "statement shows the debit (refund-late-settle)"
    MATCHED --> RETURNED_TO_SENDER: "refund of its payment settles"
    RETURNED_TO_SENDER --> MATCHED: "payment's refund reversed (settle-reverse)"
    RETURNED_TO_SENDER --> UNMATCHED: "credit's return reversed (settle-reverse)"
    MATCHED --> REVERSED: "reversal (payin-reverse)"
    UNMATCHED --> REVERSED: "reversal (payin-reverse)"
    REVERSED --> UNMATCHED: "statement shows it (credit-restore)"
    ASSIGNED_TO_SELLER --> [*]
    RETURNED_TO_SENDER --> [*]
    REVERSED --> [*]
    OFFSET --> [*]
```

- `MATCHED` always means matched to a payment.
- While a held payment's refund runs, its credit stays `MATCHED`. If the bank rejects the refund, the credit stays
  `MATCHED` and the payment goes back to `HELD`.
- **`unmatched_seq`** counts how many times the credit has entered `UNMATCHED`. The assignment key carries it:
  `suspense-assign:{bank reference}:{unmatched_seq}`. So each stay in `UNMATCHED` allows one assignment. A credit that
  was assigned, reversed and restored can be assigned again.
- The keys of a reversal, a restore and a late settle carry no such number. Each can happen once.
- `RETURNING` is used only for an unmatched credit on its way back to its sender.
- `BankCreditUnmatched` is published every time a credit enters `UNMATCHED`: the first time, after a rejected return,
  after a credit restore and after a settle reversal of its return.
- `BankCreditClosed` is published every time it leaves `UNMATCHED`: assigned, `RETURNING`, `REVERSED`, `OFFSET` or
  `RETURNED_TO_SENDER` by a late settle. So the attention item opens and closes with the state.
- It is published once more when a return settles, to close an "unknown outcome" item on that credit.

### Bank debit

```mermaid
stateDiagram-v2
    [*] --> RECEIVED: "statement line that settles nothing"
    RECEIVED --> UNMATCHED: "unmatched-debit posted"
    UNMATCHED --> OFFSET: "offset against an unmatched credit"
    OFFSET --> [*]
```

An offset is the only way out of `UNMATCHED`. With no unmatched credit of the same amount, the debit stays in
`SUSPENSE`: a declared limit. It is a shortfall, unless the write-off of a settle cancels it
([section 8](#resolutions)). An alert fires when a debit has been `UNMATCHED` for 24 hours, unless the write-off of a
settle cancelled it. Such a debit stays `UNMATCHED` and cannot be offset. An `ops_agent` closes its attention item.

### Statement

```mermaid
stateDiagram-v2
    [*] --> RECEIVED: "file loaded"
    [*] --> REJECTED: "trailer, line total or date check fails"
    RECEIVED --> REJECTED: "opening is not the previous closing"
    RECEIVED --> MATCHING: "previous day matched, postings caught up, lease taken"
    MATCHING --> RECONCILED: "both proofs pass, no open break, earlier statements reconciled"
    MATCHING --> HAS_BREAKS: "a break is open"
    HAS_BREAKS --> RECONCILED: "last break resolved and proofs pass"
    REJECTED --> [*]
    RECONCILED --> [*]
```

`RECONCILED` is final. A difference found later raises its break on a later statement ([section 8](#matching)).
A statement that passes while an earlier one is not `RECONCILED` stays `MATCHING`, without a lease, until that one is.

### Break

```mermaid
stateDiagram-v2
    [*] --> OPEN
    OPEN --> RESOLVING: "resolution requested"
    RESOLVING --> OPEN: "refused, a REVERSE or WRITE_OFF busy, or a difference remains"
    RESOLVING --> RESOLVED: "answered, and the difference is gone"
    OPEN --> OPEN: "kind follows the difference"
    OPEN --> RESOLVED: "difference is gone by itself"
    RESOLVED --> [*]
```

A `RESOLVING` break does not close or change kind until its call has answered.

### Delivery

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> DELIVERED: "2xx"
    PENDING --> RETRYING: "attempt fails"
    PENDING --> DEAD: "test event fails, or endpoint deleted"
    RETRYING --> DELIVERED: "2xx"
    RETRYING --> DEAD: "last attempt fails, or endpoint deleted"
    DEAD --> PENDING: "replay, within 30 days, endpoint not deleted"
    DEAD --> [*]
    DELIVERED --> [*]
```

## 5. Flows

The examples use a payment of 100.00 with a fee of 3.00, and a payout of 50.00. "Key" means idempotency key. Every
ledger entry is one of the [recipes](02-domain-model.md#7-journal-entry-recipes).

### S0: onboard a marketplace

```mermaid
sequenceDiagram
    actor O as Operator (ops_admin)
    participant C as Console
    participant E as edge-api
    participant I as Identity provider
    participant P as payments
    participant L as ledger
    actor A as Marketplace admin

    O->>C: sign in
    C->>I: password and second factor
    I-->>C: token (acr, auth_time, roles)
    O->>C: create marketplace (name, fee rule)
    C->>E: POST /ops/v1/marketplaces (Idempotency-Key)
    Note over E: check the token, the role and step-up,<br/>save PENDING
    E->>P: RegisterMarketplace
    P->>L: OpenAccount, three times
    L-->>P: account ids
    Note over P: store the account ids and the fee rule
    P-->>E: registered
    Note over E: ACTIVE
    E-->>C: ACTIVE
    O->>C: bind the first marketplace_admin
    C->>E: POST /ops/v1/marketplaces/{id}/staff (subject, role)
    Note over E: store the binding,<br/>no call to the identity provider
    E-->>C: bound
    A->>C: sign in
    C->>I: password and second factor
    I-->>C: token (acr, auth_time)
    A->>C: create an API key
    C->>E: POST /v1/api-keys (Idempotency-Key)
    E-->>C: key id and secret, shown once
    A->>C: register a webhook endpoint
    C->>E: POST /v1/webhook-endpoints (Idempotency-Key)
    E-->>C: endpoint and its secret, shown once
    A->>C: send a test event
    C->>E: POST /v1/webhook-endpoints/{id}/test (Idempotency-Key)
    Note over E: webhook-dispatcher signs and sends webhook.test
    O->>C: open the checklist
    C->>E: GET /ops/v1/marketplaces/{id}
    E-->>C: checklist
```

1. An `ops_admin` creates the marketplace with its name and fee rule. `edge-api` saves it `PENDING` and calls
   `payments.RegisterMarketplace`. `payments` opens `MARKETPLACE_FEES`, `PAYOUTS_IN_TRANSIT` and `REFUNDS_IN_TRANSIT`
   with `ledger.OpenAccount`, which is idempotent on marketplace and account type. It stores the three account ids in
   `marketplace_accounts`, and the fee rule if none is stored. The marketplace becomes `ACTIVE`. Sellers are refused
   until then.
2. The `ops_admin` binds the first `marketplace_admin` with the person's subject and role. The subject is the id the
   identity provider gave that person. From then on the marketplace's admins manage their own staff
   ([roles](#roles)).
3. The marketplace admin signs in with a second factor and creates an API key. The key id and the secret are shown once.
4. The marketplace admin registers a webhook endpoint. Its secret is shown once. The
   [test event](#webhook-rules) lets them check their signature code before real events flow.
5. Their backend follows the [integration guide](integration-guide.md): create a seller, set a payout destination, take
   a payment. In development the simulator plays the buyer and the bank.
6. The operator console shows a checklist for each marketplace: accounts opened, fee rule stored, an admin bound, a key
   created, an endpoint that answered a test. `GET /ops/v1/marketplaces/{id}` returns it.

- **Step 4 arrives with the webhook dispatcher.** Its checklist item can be met only once webhooks exist. An endpoint is
  not a condition for the marketplace being `ACTIVE`.
- **Step 1 fails half way.** The marketplace stays `PENDING`. A leader-only job in `edge-api` calls
  `RegisterMarketplace` again for a marketplace that has been `PENDING` for more than 60 seconds. The fee rule asked
  for is kept on the `marketplaces` row, so the job can send it. Registration never overwrites a stored fee rule.
- **The subject is wrong, or the person is not in the identity provider yet.** The binding is stored and gives nobody
  access. The console shows it as unused. The `ops_admin` unbinds it, with a reason, and binds the right subject.
- **A key's secret is lost.** It cannot be read again. The admin creates a new key and revokes the old one.

### S1: take a payment

```mermaid
sequenceDiagram
    participant M as Marketplace
    participant E as edge-api
    participant P as payments
    participant L as ledger
    participant B as Bank
    participant Y as Buyer
    participant K as Kafka
    participant W as webhook-dispatcher

    M->>E: POST /v1/payments (Idempotency-Key)
    Note over E: verify signature, check the key
    E->>P: CreatePayment (Idempotency-Key)
    Note over P: one transaction: compute fee, assign virtual account,<br/>save AWAITING_PAYMENT, key, request hash<br/>and outbox row (PaymentCreated)
    P-->>E: virtual account and expiry
    E-->>M: virtual account and expiry
    Y->>B: transfer 100.00 to the virtual account
    B->>E: credit notification (bank reference, value time)
    E->>P: IngestBankCredit (bank reference)
    Note over P: BEGIN, store bank credit RECEIVED under unique bank reference,<br/>match virtual account and amount, claim the payment, COMMIT
    P->>L: PostEntry key payin:{bank reference}
    Note over L: one transaction: debit BANK_SAFEGUARDING 100.00,<br/>credit SELLER_PENDING 100.00
    L-->>P: entry
    Note over P: BEGIN, credit MATCHED, payment HELD,<br/>outbox row (PaymentHeld), COMMIT
    P-->>E: accepted
    E-->>B: accepted
    B->>E: the same notification again (bank reference)
    E->>P: IngestBankCredit (bank reference)
    Note over P: bank reference already MATCHED, ignore
    P-->>E: acknowledged
    E-->>B: acknowledged
    P->>K: PaymentHeld (event id)
    K->>W: PaymentHeld (event id)
    W->>M: signed POST payment.held (event id)
```

- **Repeated `POST`.** The edge returns the stored 2xx response. If the edge record is gone, the unique marketplace and
  key on the payment returns the same payment, or `IDEMPOTENCY_CONFLICT` if the request differs.
- **Duplicate notification.** A finished credit is acknowledged and ignored. One still `RECEIVED` is resumed.
- **A known bank reference with another amount or virtual account.** The first record stands and nothing is posted for
  the second. It is answered like any duplicate, logged and counted. The first time for a reference, it raises
  `BankCreditContradicted` for the attention queue. The statement decides which was right.
- **The fee is above the amount.** The payment is refused with `VALIDATION_FAILED`, and nothing is stored.
- **Crash after `PostEntry`.** The money is in the ledger and the payment is not yet `HELD`. The step runs again, gets
  the same entry and saves the state.
- **A second transfer for the same payment.** It has its own bank reference. It cannot take the claim or the state, so
  it follows S2.
- **Expiry running at the same moment.** The scheduler skips a claimed payment. Several instances can run it
  ([shared work](#work-shared-between-instances)).
- **A notification delayed in transit.** The payment's state decides, not a comparison of clocks. A credit that finds
  the payment still `AWAITING_PAYMENT` is accepted. One that finds it `EXPIRED` follows S2.
- **The expiry scheduler** acts 15 minutes after the expiry time. The bank repeats a notification until it is
  acknowledged.
- **Residual risk.** If a notification is lost for longer than 15 minutes past expiry, the buyer's money is returned
  even though they paid in time.

### S2: unmatched credit

A credit is unmatched when the amount is wrong, the payment has expired or the virtual account is unknown. It sits in
`SUSPENSE` and shows in the attention queue. Each time it is `UNMATCHED` it takes exactly one of four exits.

```mermaid
sequenceDiagram
    participant B as Bank
    participant E as edge-api
    participant P as payments
    participant L as ledger
    participant K as Kafka
    actor O as Operator (ops_agent)

    B->>E: credit notification (bank reference, value time)
    E->>P: IngestBankCredit (bank reference)
    Note over P: one transaction: store bank credit RECEIVED, no match, claim it
    P->>L: PostEntry key unmatched:{bank reference}
    Note over L: debit BANK_SAFEGUARDING, credit SUSPENSE<br/>(the amount received)
    L-->>P: entry
    Note over P: one transaction: credit UNMATCHED, unmatched_seq 1,<br/>outbox row (BankCreditUnmatched)
    P-->>E: accepted
    E-->>B: accepted
    P->>K: BankCreditUnmatched (event id)
    K->>E: BankCreditUnmatched (event id)
    Note over E: inbox row and attention queue item in one transaction
    O->>E: view the queue
    opt the operator acts
        alt assign to a payment
            O->>E: assign to payment (Idempotency-Key)
            E->>P: AssignBankCredit (bank reference, payment id, reason)
            Note over P: claim the credit and the payment
            P->>L: PostEntry key suspense-assign:{bank reference}:{unmatched_seq}
            Note over L: debit SUSPENSE, credit SELLER_PENDING
            L-->>P: entry
            Note over P: one transaction: credit MATCHED, payment HELD,<br/>outbox rows (PaymentHeld, BankCreditClosed)
        else assign to a seller
            O->>E: assign to seller (Idempotency-Key)
            E->>P: AssignBankCredit (bank reference, seller id, payout id, reason)
            Note over P: claim the credit and the SETTLED payout
            P->>L: PostEntry key suspense-assign:{bank reference}:{unmatched_seq}
            Note over L: debit SUSPENSE, credit SELLER_AVAILABLE
            L-->>P: entry
            Note over P: one transaction: credit ASSIGNED_TO_SELLER,<br/>payout keeps the credit's reference,<br/>outbox row (BankCreditClosed)
        else return to the sender
            O->>E: return (Idempotency-Key)
            E->>P: ReturnBankCredit (bank reference, reason)
            Note over P: a refund of the bank credit, see S4
        else offset against an unmatched debit
            O->>E: POST /ops/v1/bank-credits/{ref}/offset (Idempotency-Key)
            E->>P: OffsetBankCredit (credit reference, debit reference, reason)
            Note over P: one transaction, no ledger entry:<br/>credit OFFSET, debit OFFSET,<br/>outbox rows (BankCreditClosed, BankDebitClosed)
        end
    end
```

- **Assign to a payment only what fits.** The payment must be `AWAITING_PAYMENT` and the amounts must be equal.
- **Assign to a seller** is for a payout the bank sent back after it settled. It must name a payout of that seller,
  `SETTLED`, with an amount not smaller than the credit. Otherwise it is refused with `PAYOUT_NOT_SETTLED`. A payout
  can be named once (`payouts.bounced_credit_reference` is unique).
- **Return to the sender** is for a wrong amount, a late transfer and an unknown virtual account.
- **Offset** closes an unmatched credit against an unmatched debit of the same amount. `SUSPENSE` already holds plus
  and minus, so nothing is posted. Both rows must be `UNMATCHED` and unclaimed. A debit whose instruction has a
  written-off settle is refused with `INVALID_STATE`: that write-off already cancelled it.
- **`EXPIRED` is final.** A credit for an expired payment does not revive it.
- **One exit per stay in `UNMATCHED`.** The two assignments share the key
  `suspense-assign:{bank reference}:{unmatched_seq}`. The key is stored in the claim. The claim and the credit's state
  keep the exits apart.
- **Assigned, then reversed, then restored.** The credit enters `UNMATCHED` again with the next `unmatched_seq`. It can
  take any exit again, an assignment included.
- **A returned refund.** A refund the bank sends back after it settled arrives as an unmatched credit. Version 1 can
  return it to the same account again, offset it, or leave it in suspense.
- **Crash after the `unmatched` entry.** The repeat or the claim recovery scheduler posts under the same key and gets
  the same entry.
- **Nobody acts.** The money stays in `SUSPENSE`, which is visible as a metric and alerted.

### S3: release

```mermaid
sequenceDiagram
    participant M as Marketplace
    participant E as edge-api
    participant P as payments
    participant L as ledger
    participant K as Kafka
    participant W as webhook-dispatcher

    M->>E: POST /v1/payments/{id}/release (Idempotency-Key)
    E->>P: ReleasePayment (Idempotency-Key)
    Note over P: one transaction: claim the HELD payment
    P->>L: PostEntry key release:{payment id}:{n}
    Note over L: one transaction: debit SELLER_PENDING 100.00,<br/>credit SELLER_AVAILABLE 97.00,<br/>credit MARKETPLACE_FEES 3.00
    L-->>P: entry
    Note over P: one transaction: RELEASED, outbox row (PaymentReleased)
    P-->>E: RELEASED
    E-->>M: RELEASED
    P->>K: PaymentReleased (event id)
    K->>W: PaymentReleased (event id)
    W->>M: signed POST payment.released (event id)
```

- **The key.** `n` is `release_attempt` on the payment. It starts at 1.
- **Release sent twice.** The claim and the state allow one release entry: after it the payment is `RELEASED`. A repeat
  with the same request key gets the stored result from the command log. Another request key gets `INVALID_STATE`.
- **The ledger refuses the release.** The save step leaves the payment `HELD`, clears the claim and adds one to `n`. The
  caller gets `INSUFFICIENT_FUNDS`. A later release posts under the new key, so an old refusal does not block it.
- **Release races a refund.** Only one can claim the payment. The other gets a conflict.
- **Crash after `PostEntry`.** The step runs again and gets the same entry.
- **No answer from the ledger.** The claim stays and the caller gets `REQUEST_IN_PROGRESS`. Claim recovery finishes the
  release.
- **Rounding.** The fee was fixed at creation. The seller's share is the amount minus the fee, so 97.00 + 3.00 = 100.00
  (I6).
- **Zero postings are left out.** With a fee of zero the entry has two postings. With a fee equal to the amount there is
  no posting for the seller. A fee is never above the amount: such a payment is refused at creation.

### S4: refund

One flow covers both sources: a held payment, asked for by the marketplace, and an unmatched credit, asked for by an
`ops_agent`. The money goes to the sender account stored, encrypted, on the bank credit.

```mermaid
sequenceDiagram
    participant M as Marketplace
    actor O as Operator (ops_agent)
    participant E as edge-api
    participant P as payments
    participant L as ledger
    participant B as Bank
    participant K as Kafka
    participant W as webhook-dispatcher

    alt refund of a held payment
        M->>E: POST /v1/payments/{id}/refund (Idempotency-Key)
        E->>P: RefundPayment (Idempotency-Key)
        Note over P: one transaction: claim the HELD payment,<br/>create the refund REQUESTED
    else return of an unmatched credit
        O->>E: POST /ops/v1/bank-credits/{ref}/return
        E->>P: ReturnBankCredit (bank reference, reason)
        Note over P: one transaction: claim the UNMATCHED credit,<br/>create the refund REQUESTED
    end
    P->>L: PostEntry key refund-reserve:{refund id}
    Note over L: debit SELLER_PENDING 100.00 (payment)<br/>or SUSPENSE (unmatched credit),<br/>credit REFUNDS_IN_TRANSIT
    L-->>P: entry
    Note over P: one transaction: refund RESERVED, bank instruction,<br/>payment REFUNDING with outbox row (RefundStarted)<br/>or credit RETURNING with outbox row (BankCreditClosed)
    P-->>E: accepted
    P->>B: send transfer (key = refund id), from the sender worker
    B-->>P: accepted
    Note over P: refund SUBMITTED
    B->>E: transfer status: settled (refund id, bank reference, amount, value time)
    E->>P: IngestTransferStatus (refund id, bank reference, amount, value time)
    Note over P: claim the refund outcome
    P->>L: PostEntry key refund-settle:{refund id}
    Note over L: debit REFUNDS_IN_TRANSIT,<br/>credit BANK_SAFEGUARDING
    L-->>P: entry
    alt refund of a payment
        Note over P: one transaction: refund SETTLED, payment REFUNDED,<br/>credit RETURNED_TO_SENDER, outbox row (PaymentRefunded)
        P->>K: PaymentRefunded (event id)
        K->>W: PaymentRefunded (event id)
        W->>M: signed POST payment.refunded (event id)
    else return of a credit
        Note over P: one transaction: refund SETTLED,<br/>credit RETURNED_TO_SENDER, outbox row (BankCreditClosed)
    end
```

`RefundStarted` reaches the marketplace as `payment.refund_started`. It is published only for a payment's refund.

**Returned path.** If the bank rejects the transfer, or an `ops_agent` marks it as not paid
([S6](#s6-payout-with-an-unknown-outcome)), `payments` posts `refund-return:{refund id}`. The money goes back to where it
came from.

| Source | `refund-return` entry | Afterwards |
|---|---|---|
| Held payment | Debit `REFUNDS_IN_TRANSIT` (marketplace) 100.00, credit `SELLER_PENDING` 100.00 | Payment `HELD`, credit still `MATCHED`, attention queue, webhook `payment.refund_returned` |
| Unmatched credit | Debit `REFUNDS_IN_TRANSIT` (platform), credit `SUSPENSE` | Credit `UNMATCHED`, `BankCreditUnmatched`, attention queue |

Both publish `RefundReturned` with a `reason`: `REJECTED_BY_BANK`, `MARKED_NOT_PAID` or `SETTLE_REVERSED`. A return of a
credit has no marketplace, so it creates no webhook. Events about a payment's refund are keyed by the payment id. Events
about the return of a credit are keyed by the bank reference.

- **Timeout on send.** The outcome is unknown. The refund becomes `UNKNOWN`, and the same enquiry and resend rules as
  for payouts apply, under the refund id. After 15 minutes `RefundOutcomeUnknown` is published. The same holds for a
  refund `SUBMITTED` for 15 minutes with no final status.
- **Send answered 429.** The bank did not accept it. The refund stays `RESERVED` and is sent again with backoff, until
  accepted or [marked as not paid](#s6-payout-with-an-unknown-outcome).
- **Worker crash after sending.** The instruction is sent again under the same refund id. The bank does not pay twice.
- **Status repeated.** The claim and the state let one outcome through. A repeat changes nothing.
- **Status contradicted.** It is not applied. It raises `BankStatusContradicted`. Only a statement can correct the
  refund ([bank facts](#bank-facts)).
- **The statement shows a returned refund as paid.** A [late settle](#late-settle), if the payment is still `HELD` by
  the same bank credit, or the returned credit is still `UNMATCHED` with the refund's amount. Otherwise an unmatched debit.
- **Status arrives before the acceptance is saved.** It is applied. A final answer from the bank is accepted in
  `RESERVED`, `SUBMITTED` or `UNKNOWN`, and the sender's late save then changes nothing.
- **A new refund after a return.** The marketplace sends it with a new `Idempotency-Key`. It has a new refund id, so it
  gets new keys. After a wrong mark as not paid it can pay the same person twice
  ([S6](#s6-payout-with-an-unknown-outcome)).
- **The bank keeps rejecting**, for example because the sender's account is closed. The payment stays `HELD`, or the
  credit stays in suspense. A declared limit.

### S5: payout, happy path

```mermaid
sequenceDiagram
    participant M as Marketplace
    participant E as edge-api
    participant P as payments
    participant L as ledger
    participant S as Sender worker (in payments)
    participant B as Bank
    participant K as Kafka
    participant W as webhook-dispatcher

    M->>E: POST /v1/payouts (Idempotency-Key)
    E->>P: CreatePayout (Idempotency-Key)
    Note over P: one transaction: check there is a destination,<br/>save REQUESTED with claim payout-reserve
    P->>L: PostEntry key payout-reserve:{payout id}
    Note over L: debit SELLER_AVAILABLE 50.00,<br/>credit PAYOUTS_IN_TRANSIT 50.00
    alt not enough available money
        L-->>P: INSUFFICIENT_FUNDS
        Note over P: one transaction: DECLINED, outbox row (PayoutDeclined)
        P-->>E: DECLINED
        E-->>M: DECLINED
    else reserved
        L-->>P: entry
        Note over P: one transaction: RESERVED, bank instruction<br/>with destination and amount
        P-->>E: RESERVED
        E-->>M: RESERVED
        S->>B: send transfer (key = payout id)
        B-->>S: accepted
        Note over S: one transaction: SUBMITTED
        B->>E: transfer status: settled (payout id, bank reference, amount, value time)
        E->>P: IngestTransferStatus (payout id, bank reference, amount, value time)
        Note over P: claim the payout outcome
        P->>L: PostEntry key payout-settle:{payout id}
        Note over L: debit PAYOUTS_IN_TRANSIT 50.00,<br/>credit BANK_SAFEGUARDING 50.00
        L-->>P: entry
        Note over P: one transaction: SETTLED, outbox row (PayoutSettled)
        P->>K: PayoutSettled (event id)
        K->>W: PayoutSettled (event id)
        W->>M: signed POST payout.settled (event id)
    end
```

If the bank rejects the transfer, `payments` posts `payout-return:{payout id}`: debit `PAYOUTS_IN_TRANSIT` 50.00, credit
`SELLER_AVAILABLE` 50.00. The payout becomes `RETURNED`. `PayoutReturned` carries a `reason`: `REJECTED_BY_BANK`,
`MARKED_NOT_PAID` or `SETTLE_REVERSED`.

- **Two payouts racing for the same money.** The account row lock serialises them, and the second is refused (I3).
- **Crash between reserve and `RESERVED`.** The claim recovery scheduler runs the step again, gets the same entry and
  saves `RESERVED` with the instruction row. Nothing is sent before that row exists.
- **A declined payout retried.** The same payout stays `DECLINED`, even if money has arrived since. A new request with a
  new key makes a new payout.
- **Destination changed after `RESERVED`.** This payout still goes to the copy on its instruction.
- **Crash after sending, before `SUBMITTED`.** The worker sends again under the same payout id.
- **Status arrives while still `RESERVED`.** It is applied, and the sender's late save of `SUBMITTED` changes nothing.
- **Send answered 429.** The payout stays `RESERVED` and is sent again with backoff.
- **Status repeated.** `SETTLED` and `RETURNED` are final for statuses, and the settle key allows one entry.
- **Status finds the payout claimed.** It is not acknowledged: the answer is 503, and the bank sends it again.
- **Status contradicts a final state, or names no instruction.** It is not applied or posted. It raises
  `BankStatusContradicted`.
- **The statement shows a `RETURNED` payout as paid.** A [late settle](#late-settle). The marketplace sees
  `payout.returned` and then `payout.settled`.
- **No statement shows the debit of a `SETTLED` payout.** Reconciliation reverses the settle
  ([section 8](#resolutions)), and the payout becomes `RETURNED`.
- **Settled with another amount.** The payout settles for its own amount. Reconciliation opens `AMOUNT_MISMATCH` for
  the difference.
- **No status ever arrives.** A payout `SUBMITTED` for 15 minutes becomes `UNKNOWN` and is announced. Then the enquiries
  of [S6](#s6-payout-with-an-unknown-outcome) start. From 24 hours after reservation an `ops_agent` can mark it as not
  paid.
- **Traces.** Each call to the bank carries `traceparent`. The bank does not carry it back, so a bank notification
  starts a new trace.

### S6: payout with an unknown outcome

```mermaid
sequenceDiagram
    participant S as Sender worker (in payments)
    participant Q as Enquiry scheduler (in payments)
    participant B as Bank
    participant E as edge-api
    participant P as payments
    participant L as ledger
    participant K as Kafka
    actor O as Operator (ops_agent)

    Note over S,L: payout is RESERVED, 50.00 is in PAYOUTS_IN_TRANSIT
    S->>B: send transfer (key = payout id)
    Note over S,B: timeout, no answer
    Note over S: one transaction: UNKNOWN
    loop enquiry with backoff, while UNKNOWN
        Q->>B: enquire about transfer (key = payout id)
        opt UNKNOWN for 15 minutes and not yet announced
            Note over Q: one transaction: set unknown_announced_at,<br/>outbox row (PayoutOutcomeUnknown)
            Q->>K: PayoutOutcomeUnknown (event id)
            K->>E: for the attention queue
        end
    end
    alt the bank has it and is working on it
        B-->>Q: in progress
        Note over Q: SUBMITTED, the 15 minutes start again,<br/>money stays in PAYOUTS_IN_TRANSIT
        B->>E: transfer status: settled (payout id, bank reference, amount, value time)
        E->>P: IngestTransferStatus (payout id, bank reference, amount, value time)
        P->>L: PostEntry key payout-settle:{payout id}
        Note over L: debit PAYOUTS_IN_TRANSIT 50.00,<br/>credit BANK_SAFEGUARDING 50.00
        L-->>P: entry
        Note over P: one transaction: SETTLED, outbox row (PayoutSettled)
    else the bank never received it
        B-->>Q: not found
        Note over Q: RESERVED, money stays in PAYOUTS_IN_TRANSIT
        S->>B: send transfer again (key = payout id)
    else no final answer 24 hours after reservation
        O->>E: mark as not paid (Idempotency-Key, bank_confirmed, reason)
        E->>P: MarkInstructionNotPaid (payout id, bank_confirmed, reason)
        Note over P: claim the payout outcome
        P->>L: PostEntry key payout-return:{payout id}
        Note over L: debit PAYOUTS_IN_TRANSIT 50.00,<br/>credit SELLER_AVAILABLE 50.00
        L-->>P: entry
        Note over P: one transaction: RETURNED,<br/>outbox row (PayoutReturned, MARKED_NOT_PAID)
    end
```

- **Money is safe while the outcome is open.** It left `SELLER_AVAILABLE` at reservation. It stays in
  `PAYOUTS_IN_TRANSIT` until the bank confirms or rejects, or an `ops_agent` closes it.
- **Timing.** The enquiry backs off from 5 seconds, doubling to a ceiling of 5 minutes. Enquiries are made only for
  `UNKNOWN`.
- **"In progress".** The payout goes back to `SUBMITTED`. With no final status for another 15 minutes it is `UNKNOWN`
  again, with no second announcement.
- **An enquiry answer that finds the payout claimed or already final.** "In progress" and "not found" change nothing. A
  final answer waits for the claim while the worker's lease lasts, and is then judged by the new state: ignored as a
  repeat, or raised as `BankStatusContradicted`.
- **Enquiry errors.** HTTP 429 and 5xx are retried. Any other 4xx except "not found" leaves the state and publishes
  `PayoutOutcomeUnknown` at once, with the reason `ENQUIRY_REJECTED`, so the payout joins the attention queue. The
  enquiry carries on at the 5-minute ceiling. `unknown_announced_at` stops a second announcement.
- **"Not found", but the first request is still travelling.** Both carry the payout id, so the bank pays once.
- **The enquiry also times out.** Nothing changes. It is tried again later.
- **The enquiry answers settled or rejected.** `UNKNOWN` moves straight to `SETTLED` or `RETURNED`, with the settle or
  return entry.
- **Too long in `UNKNOWN`.** After 15 minutes the event is published, an alert fires and the payout shows in the
  attention queue. A payout that became `UNKNOWN` from `SUBMITTED` has already waited 15 minutes, so it is announced at
  once.
- **Not final after 24 hours.** If no such event was published yet, one is published with the reason
  `NOT_FINAL_AFTER_24_HOURS`. This covers a payout the bank keeps answering with 429. An alert fires on any instruction
  that is not final after 24 hours.
- **Mark as not paid.** `POST /ops/v1/payouts/{id}/mark-not-paid`, by an `ops_agent` with a written reason. It is
  allowed when the payout is `RESERVED`, `SUBMITTED` or `UNKNOWN` 24 hours after its money was reserved (its first change
  to `RESERVED`). It follows the normal return path.
- **`bank_confirmed`.** The request must carry it. With it the operator states that the bank confirmed, outside the API,
  that the instruction was not paid and will not be. Without it the mark is refused with `VALIDATION_FAILED`. The audit
  trail records it.
- **After the mark** the instruction is not sent or enquired about again. The sender sends only a `RESERVED` instruction
  with no claim.
- **The mark was wrong**, or a send already in flight was accepted. A later statement shows the debit, and a
  [late settle](#late-settle) applies.
- **The declared limit of a wrong mark:**
  - If the bank did pay, and the marketplace sends a new payout or refund after the mark, the same person is paid twice.
    Atlas's own retries cannot cause that. A wrong mark can.
  - If the seller has spent any part of the returned money, the ledger refuses the late settle and the **whole** amount
    is a shortfall. For a refund, "spent" means the payment was released or refunded again.
- **Refunds** follow the same rules, with `refund-return` and `POST /ops/v1/refunds/{id}/mark-not-paid`.

### S7: reconciliation

```mermaid
sequenceDiagram
    participant B as bank-sim
    participant S3 as S3
    participant Q as SQS
    participant R as recon
    participant L as ledger
    participant P as payments
    participant E as edge-api
    actor O as Operator (ops_agent)

    Note over L,R: EntryPosted events through Kafka fill<br/>the recon table of bank postings
    B->>S3: write statement file with signed trailer
    S3->>Q: object created
    R->>Q: receive message
    R->>S3: read file as a stream
    alt trailer or line total fails, or a different file for a taken date
        Note over R: one transaction: statement REJECTED,<br/>outbox row (StatementRejected)
        R->>E: StatementRejected through Kafka (event id)
        R->>Q: delete message
    else loaded
        Note over R: one transaction: statement RECEIVED and its lines,<br/>inserted in batches of 5,000
        R->>Q: delete message
        Note over R: wait for the previous day<br/>and for the ledger consumer to catch up
        alt opening balance is not the previous closing balance
            Note over R: one transaction: REJECTED,<br/>outbox row (StatementRejected)
        else continuous
            Note over R: take the statement with a lease, MATCHING:<br/>match by bank reference, open breaks, run proof 2
            Note over R: one transaction: RECONCILED or HAS_BREAKS,<br/>outbox rows (BreakOpened)
            R->>E: BreakOpened through Kafka (event id)
        end
    end
    opt an ops_agent resolves a break
        O->>E: resolve (Idempotency-Key, resolution, reason)
        E->>R: resolve break (Idempotency-Key)
        Note over R: one transaction: break OPEN to RESOLVING,<br/>with resolution, operator, reason, request id
        alt INGEST
            R->>P: IngestBankCredit or IngestTransferStatus (the line)
            P->>L: PostEntry by the bank fact rules
        else REVERSE
            R->>P: ReverseBankMovement (bank reference)
            alt the posting can be undone
                P->>L: PostEntry key payin-reverse or settle-reverse:{bank reference}, expected net
                P-->>R: REVERSED
            else busy, it cannot be undone, or the net changed
                P-->>R: BUSY, CANNOT_REVERSE or NET_CHANGED
                Note over R: one transaction: break OPEN, answer recorded
            end
        else WRITE_OFF
            R->>P: WriteOffBankMovement (bank reference, break id, signed amount, expected net)
            alt still right
                P->>L: PostEntry key recon-writeoff:{break id}, expected net
                P-->>R: written off
            else busy, the movement can be reversed, or the net changed
                P-->>R: BUSY, CAN_REVERSE or NET_CHANGED
                Note over R: one transaction: break OPEN, evaluated again
            end
        end
        opt an entry was posted
            L->>R: EntryPosted through Kafka
            Note over R: evaluate the reference again. One transaction:<br/>break RESOLVED with closing entry, outbox row (BreakResolved)
        end
    end
```

- **The queue delivers twice.** A file with a checksum already recorded for that account and date is ignored.
- **Crash during parsing.** The transaction rolls back and the message returns to the queue.
- **A second file for a day already taken.** With a different checksum it is `REJECTED` and raises an attention item.
- **A day is missing.** Later statements wait in `RECEIVED`, and the missing-statement alert covers the gap.
- **`EntryPosted` is late.** A line may find no posting yet. The break closes by itself when the posting arrives.
- **Two `recon` instances.** One takes the statement with a lease and matches it. At most one break is open per bank
  reference, whichever instance opens it.
- **A statement with the missing line is matched while a `REVERSE` runs.** The break waits for the answer. Then the reference is evaluated again. If
  the reversal posted, the line now has a ledger net of zero, the break becomes `MISSING_IN_LEDGER`, and `INGEST`
  restores the credit or settles the instruction late. If it did not post, the line and the net agree and the break
  closes.
- **A debit on the statement for a payout still `UNKNOWN`.** It opens `MISSING_IN_LEDGER`. `INGEST` sends the line to
  `payments`, and the payout settles by its normal path. If the line's amount is not the payout's, the break becomes an
  `AMOUNT_MISMATCH`.
- **A debit for a payout already `RETURNED`.** `INGEST` leads to a late settle, or to an unmatched debit.
- **Resolve clicked twice.** Only one request can move the break out of `OPEN`.
- **The call fails or `recon` dies.** A break `RESOLVING` for more than 60 seconds is tried again with the same request
  id and the same keys. If the first call had posted, the repeat is answered with its result.
- **The credit also arrives by notification while `INGEST` runs.** One bank credit per bank reference.

A statement with breaks becomes `RECONCILED` only when none is open and both proofs pass (I7).

### S8: webhook delivery

```mermaid
sequenceDiagram
    participant K as Kafka
    participant W as webhook-dispatcher
    participant D as webhooks database
    participant SM as Secrets Manager
    participant M as Marketplace
    actor O as Marketplace admin

    K->>W: payment, payout or seller event (event id)
    Note over W,D: BEGIN
    W->>D: inbox row (event id)
    W->>D: webhook event (id, marketplace, type, payload)
    W->>D: one delivery PENDING per subscribed endpoint<br/>of the event's marketplace
    Note over W,D: COMMIT
    W->>K: commit offset
    W->>SM: read the signing secret
    loop until delivered or the last attempt
        Note over W: resolve the name, check the address
        W->>M: signed POST (event id, traceparent)
        alt 2xx
            M-->>W: 2xx
            W->>D: attempt recorded, DELIVERED
        else error or timeout
            W->>D: attempt recorded, RETRYING or DEAD
        end
    end
    opt a marketplace_admin replays a DEAD delivery
        O->>W: POST /v1/webhook-deliveries/{id}/replay through edge-api
        W->>D: PENDING
    end
```

- **Fan-out.** A delivery is created for each endpoint of the event's marketplace that subscribes to the event type. An
  event with no marketplace creates no delivery.
- **Stored payload.** The payload is stored once, as it will be sent, in `webhook_events`. Every delivery and every
  replay sends it. It is kept 30 days. A replay after that answers `NOT_FOUND`: the event is gone.
- **A deleted endpoint.** Its undelivered deliveries end `DEAD`. They cannot be replayed: `INVALID_STATE`.
- **Who replays.** The marketplace's backend, or a `marketplace_admin` in the console.
- **Several instances** take due deliveries as [shared work](#work-shared-between-instances).
- **Traces.** The first attempt continues the trace stored on the delivery. A retry or a replay starts a new one that
  links to it.
- **Tenancy.** List and replay are limited to the caller's marketplace. A cross-tenant test will cover both.
- **Secret rotation.** `rotate-secret` returns the new secret once. For 24 hours the dispatcher signs with both secrets,
  as two `v1=` values in the header. Then the old one is dropped. At most two secrets are valid: a second rotation
  inside the 24 hours drops the oldest at once.
- **Event consumed twice.** The inbox and the unique event and endpoint stop a second delivery.
- **Crash after the marketplace accepted, before recording.** The POST is sent again. The marketplace treats the event
  id as an idempotency key.
- **Events out of order.** Order is not guaranteed. The payload carries a snapshot of the resource.
- **A slow or broken endpoint.** A timeout, a cap on concurrent sends and a circuit breaker keep it from blocking others.

## 6. Data model

One database per service, with key columns only. There are no foreign keys and no queries across databases
([ADR-0011](adr/0011-postgresql-per-service.md)).

### `ledger`

```mermaid
erDiagram
    accounts ||--o{ postings : "is touched by"
    journal_entries ||--|{ postings : "consists of"
    journal_entries |o--o| journal_entries : "reverses"
    entry_answers |o--o| journal_entries : "answers with"
    bank_movements |o--o{ journal_entries : "nets"
    accounts {
        uuid id PK
        uuid marketplace_id "null for platform accounts"
        text type
        text owner_ref
        char currency
        text normal_side
        boolean allow_negative
        bigint balance_minor
        bigint version
        uuid last_entry_id "greatest entry id of its postings, null with none"
        text idempotency_key "unique, null for the accounts of the first migration"
    }
    journal_entries {
        uuid id PK "time-ordered, partition key"
        text idempotency_key
        bytea request_hash
        uuid marketplace_id
        text kind
        text reference
        text bank_reference
        uuid reverses_entry_id FK
        text actor
        text reason
        text trace_id
        timestamptz effective_at
        timestamptz created_at
    }
    postings {
        uuid entry_id PK "partition key"
        uuid id PK
        uuid marketplace_id "repeated from the entry, for row-level security"
        uuid account_id FK
        text side
        bigint amount_minor
        char currency
    }
    entry_answers {
        text idempotency_key PK
        bytea request_hash
        uuid entry_id "null for a refusal"
        text refusal "null for an entry"
        timestamptz created_at
        timestamptz confirmed_at "written before a repeat is answered"
    }
    reversed_entries {
        uuid entry_id PK "an entry that a reversal has undone"
    }
    bank_movements {
        text bank_reference PK
        bigint net_minor "net on BANK_SAFEGUARDING"
    }
    outbox {
        uuid event_id PK
        bigint seq UK "from a sequence"
        bigint aggregate_version "always 1"
        bytea payload
        text trace_context
        timestamptz published_at
        timestamptz taken_at "written before the batch is published"
    }
```

- `journal_entries` and `postings` are partitioned (split into one table per range) by month from the first migration.
  The key is the entry id, which carries its time, so an id leads to its partition. The journal only grows and is never
  rewritten.
- A partition is created before its month starts. A missing next partition raises an alert.
- A new entry's id is above `accounts.last_entry_id` of each of its accounts
  ([section 3](#3-how-an-entry-is-posted)).
- A partitioned table cannot have a unique index without its partition key. So uniqueness lives in three small tables
  that are not partitioned: `entry_answers` (the first answer for a key: an entry, or a refusal for lack of money),
  `bank_movements` (each bank reference's net, updated in the posting transaction) and `reversed_entries` (the entries
  that a reversal has undone).
- Version 1 lets no entry span two marketplaces. That keeps open a later split of the ledger by marketplace, which is
  not built ([ADR-0019](adr/0019-postgresql-replication-failover-and-scaling.md)).
- `BANK_REFERENCE_ALREADY_RECORDED` and `NET_CHANGED` leave no row in `entry_answers`
  ([section 3](#3-how-an-entry-is-posted)).
- `actor` and `reason` are set when an entry starts from an operator action.
- On a bank entry, `effective_at` is the bank's value time. `created_at` is when the ledger wrote it.

### `payments`

```mermaid
erDiagram
    seller_wallets ||--o| payout_destinations : "pays out to"
    seller_wallets ||--o{ payments : "receives"
    seller_wallets ||--o{ payouts : "withdraws"
    marketplace_accounts ||--o| fee_rules : "charges by"
    fee_rules ||--o{ payments : "prices"
    payments |o--o{ bank_credits : "is paid by"
    payments |o--o{ refunds : "is refunded by"
    bank_credits ||--o{ refunds : "is returned by"
    payouts |o--o| bank_credits : "came back as"
    bank_instructions |o--o{ bank_debits : "is named by"
    refunds ||--o| bank_instructions : "sends"
    payouts ||--o| bank_instructions : "sends"
    payments {
        uuid id PK
        uuid marketplace_id
        uuid seller_id
        text scope
        text idempotency_key
        bytea request_hash
        bigint amount_minor
        bigint fee_minor
        char currency
        text virtual_account UK
        text state
        integer release_attempt "starts at 1"
        bigint aggregate_version
        text claim
        bytea claim_request
        integer claim_hash_version
        jsonb claim_context
        timestamptz claimed_at
        timestamptz next_attempt_at
        timestamptz expires_at
        timestamptz confirmed_at "written before a repeat is answered"
    }
    bank_credits {
        text bank_reference PK
        uuid marketplace_id "null until matched"
        uuid payment_id FK "null if not for a payment"
        text virtual_account
        bigint amount_minor
        timestamptz value_at
        bytea sender_account_encrypted
        text sender_last_four
        text state
        integer unmatched_seq "times it entered UNMATCHED"
        timestamptz written_off_at "null unless its movement was written off"
        timestamptz contradicted_at "first repeat that differed"
        bigint aggregate_version
        text claim
        bytea claim_request
        integer claim_hash_version
        jsonb claim_context
        timestamptz claimed_at
        timestamptz next_attempt_at
        timestamptz confirmed_at "written before a repeat is answered"
    }
    bank_debits {
        text bank_reference PK
        bigint amount_minor
        timestamptz value_at
        uuid instruction_id "may be null"
        text state
        bigint aggregate_version
        text claim
        bytea claim_request
        integer claim_hash_version
        jsonb claim_context
        timestamptz claimed_at
        timestamptz next_attempt_at
    }
    refunds {
        uuid id PK
        uuid marketplace_id "null for a returned credit"
        uuid payment_id FK "null for a returned credit"
        text bank_reference FK
        text scope
        text idempotency_key
        bytea request_hash
        bigint amount_minor
        text state
        text claim
        bytea claim_request
        integer claim_hash_version
        jsonb claim_context
        timestamptz claimed_at
        timestamptz next_attempt_at
        timestamptz confirmed_at "written before a repeat is answered"
        text return_reason "null unless RETURNED"
    }
    payouts {
        uuid id PK
        uuid marketplace_id
        uuid seller_id
        text scope
        text idempotency_key
        bytea request_hash
        bigint amount_minor
        text state
        bigint aggregate_version
        text bounced_credit_reference UK "null unless a bounce was assigned"
        text claim
        bytea claim_request
        integer claim_hash_version
        jsonb claim_context
        timestamptz claimed_at
        timestamptz next_attempt_at
        timestamptz confirmed_at "written before a repeat is answered"
        text return_reason "null unless RETURNED"
    }
    bank_instructions {
        uuid id PK "payout id or refund id, name-based"
        text kind
        bigint amount_minor
        bytea destination_encrypted
        text destination_last_four
        text bank_reference
        integer attempt_count
        timestamptz next_attempt_at
        timestamptz reserved_at "first change to RESERVED"
        timestamptz submitted_at "last change to SUBMITTED"
        timestamptz unknown_at "last change to UNKNOWN"
        timestamptz unknown_announced_at
        timestamptz written_off_at "null unless its settle was written off"
        text trace_context
        timestamptz confirmed_at "written before a repeat is answered"
    }
    command_log {
        text scope PK
        text idempotency_key PK
        bytea request_hash
        jsonb result
        timestamptz created_at
        timestamptz confirmed_at "written before a repeat is answered"
    }
    fee_rules {
        uuid marketplace_id PK
        integer rate_bps
        bigint fixed_minor
    }
    marketplace_accounts {
        uuid marketplace_id PK
        uuid fees_account_id
        uuid payouts_in_transit_account_id
        uuid refunds_in_transit_account_id
        timestamptz confirmed_at "written before a repeat is answered"
    }
    seller_wallets {
        uuid seller_id PK
        uuid marketplace_id
        uuid pending_account_id
        uuid available_account_id
        timestamptz confirmed_at "written before a repeat is answered"
    }
    payout_destinations {
        uuid seller_id PK
        bytea account_number_encrypted
        text last_four
        bigint aggregate_version
    }
    state_changes {
        uuid id PK
        text aggregate_id "a uuid, or a bank reference"
        text aggregate_type
        text from_state
        text to_state
        timestamptz at
        text cause
        text trace_id
    }
    outbox {
        uuid event_id PK
        bigint seq UK "from a sequence"
        text event_type "goes out as a header"
        text event_key "the key of the message"
        bigint aggregate_version
        bytea payload
        text trace_context
        timestamptz published_at
        timestamptz taken_at "written before the batch is published"
    }
```

- `payments`, `payouts` and `refunds` are unique on scope and idempotency key. A return of a credit has the scope
  `platform:{operator subject}`.
- `payments` consumes no topic, so it has no `inbox`.
- `claim`, `claim_request`, `claim_hash_version`, `claim_context` and `claimed_at` are the
  [claim](#saga-steps-that-call-the-ledger). `claim_request` is the exact bytes sent to the ledger. `next_attempt_at` on
  a claimed row is the recovery lease.
- `command_log` holds the commands that create no row of their own ([layer 2](#the-six-layers)).
- `marketplace_accounts` and `seller_wallets` have `confirmed_at` so that a repeated registration writes before it
  answers, and its commit waits for a standby.
- Payout and refund ids are name-based, from the scope and key of their command.
- `seq` orders the outbox. `aggregate_version` grows with each state change and each event of the row, and goes out on
  the event ([the outbox](#the-outbox)).
- `written_off_at` marks the row whose movement a write-off of a `MISSING_AT_BANK` break took out. A credit restore or a
  debit restore clears it.
- `unknown_announced_at` is set by any unknown-outcome event, so each instruction is announced once.
- `trace_context` is the W3C trace context of the transaction that wrote the row, for work picked up later. A
  `trace_id` column leads from a record to the trace that produced it, and outlives the trace itself.
- `bank_credits.state` is `RECEIVED`, `MATCHED`, `UNMATCHED`, `ASSIGNED_TO_SELLER`, `RETURNING`, `RETURNED_TO_SENDER`,
  `REVERSED` or `OFFSET`.
- `bank_debits.state` is `RECEIVED`, `UNMATCHED` or `OFFSET`.
- A credit has a `payment_id` when it is `MATCHED`, and keeps it when a refund makes it `RETURNED_TO_SENDER`. A credit
  assigned to a seller has none. A credit restore of a `REVERSED` credit clears it.
- `state_changes` is written in the same transaction as each state change. It feeds the payment timeline.
- Every tenant-owned table carries `marketplace_id`. The diagram shows it only where it matters to a key or a policy.

### `recon`

```mermaid
erDiagram
    statements ||--o{ statement_lines : "has"
    statement_lines ||--o| matches : "is matched by"
    matches ||--|{ ledger_bank_postings : "covers"
    statements ||--o{ breaks : "raises"
    statements {
        uuid id PK
        text bank_account
        date statement_date
        text object_key
        text checksum
        bigint opening_minor
        bigint closing_minor
        text state
        bigint aggregate_version
        timestamptz lease_until "the instance that matches it"
        jsonb ledger_end_offsets "end of ledger.entries.v1 when the load finished"
    }
    statement_lines {
        uuid id PK
        uuid statement_id FK
        integer line_number
        text bank_reference
        text match_reference "derived for an extra line"
        timestamptz value_at
        text direction
        bigint amount_minor
        text reference
        bytea counterparty_encrypted
        text counterparty_last_four
        text narrative
    }
    ledger_bank_postings {
        uuid entry_id PK
        text bank_reference
        bigint signed_amount_minor
        text kind
        timestamptz effective_at
        timestamptz created_at
    }
    matches {
        uuid line_id PK
        text bank_reference
        timestamptz matched_at
    }
    breaks {
        uuid id PK
        uuid statement_id FK "null until the next statement is matched"
        uuid line_id FK "nullable"
        text bank_reference "or derived reference, nullable"
        uuid closing_entry_id "nullable"
        text kind
        bigint amount_minor
        text state
        text resolution
        text operator
        text reason
        text request_id
        text trace_context
        timestamptz claimed_at
        timestamptz next_attempt_at
        text last_answer "last answer from payments"
        timestamptz cannot_reverse_at "null unless CANNOT_REVERSE stands"
        bigint aggregate_version
        bytea resolution_request "the exact request sent, kept for recovery"
    }
    command_log {
        text scope PK
        text idempotency_key PK
        bytea request_hash
        jsonb result
        timestamptz created_at
        timestamptz confirmed_at "written before a repeat is answered"
    }
    inbox {
        uuid message_id PK
    }
    outbox {
        uuid event_id PK
        bigint seq UK "from a sequence"
        bigint aggregate_version
        bytea payload
        text trace_context
        timestamptz published_at
        timestamptz taken_at "written before the batch is published"
    }
```

- `statements` is unique on bank account and statement date, over statements that are not `REJECTED`. A rejected file
  is kept as a record and does not take the date.
- `breaks` is unique on bank reference over breaks that are not `RESOLVED`. So at most one break is open per reference.
  A derived reference counts as its own. A `BALANCE_DIFFERENCE` has no reference and is unique on its statement in the
  same way.
- `cannot_reverse_at` is what unlocks `WRITE_OFF` for a `MISSING_AT_BANK` break. A `CAN_REVERSE` answer and a change of
  kind clear it.
- `command_log` holds the resolve commands ([layer 2](#the-six-layers)).
- `ledger_bank_postings` is indexed on `bank_reference`, and `statement_lines` on `match_reference`.

### `webhooks`

```mermaid
erDiagram
    endpoints ||--o{ deliveries : "receives"
    webhook_events ||--o{ deliveries : "is sent by"
    deliveries ||--o{ attempts : "has"
    endpoints {
        uuid id PK
        uuid marketplace_id
        text idempotency_key
        bytea request_hash
        text url
        text event_types
        text secret_ref
        text previous_secret_ref
        timestamptz previous_valid_until
        text secret_issued_to "subject who registered or last rotated"
        text state
        timestamptz confirmed_at "written before a repeat is answered"
    }
    webhook_events {
        uuid event_id PK
        uuid marketplace_id
        text type
        bytea payload "as it will be sent"
        timestamptz created_at
    }
    deliveries {
        uuid id PK
        uuid marketplace_id
        uuid endpoint_id FK
        uuid event_id FK
        text state
        integer attempt_count
        timestamptz next_attempt_at
        text trace_context
    }
    attempts {
        uuid id PK
        uuid delivery_id FK
        integer status_code
        timestamptz attempted_at
    }
    command_log {
        text scope PK
        text idempotency_key PK
        bytea request_hash
        jsonb result
        timestamptz created_at
        timestamptz confirmed_at "written before a repeat is answered"
    }
    inbox {
        uuid message_id PK
    }
```

`deliveries` is unique on event and endpoint. `endpoints` is unique on marketplace and idempotency key. A
`webhook_events` row is written in the same transaction as the inbox row. A [test event](#webhook-rules) has no inbox
row. `command_log` holds rotations, deletions, test events and replays. A stored result never holds a secret.
`next_attempt_at` on a delivery is also its lease.

### `edge`

```mermaid
erDiagram
    marketplaces ||--o{ sellers : "has"
    marketplaces ||--o{ api_keys : "owns"
    marketplaces ||--o{ console_roles : "scopes"
    marketplaces |o--o{ attention_items : "concerns"
    marketplaces |o--o{ audit_log : "concerns"
    marketplaces {
        uuid id PK
        text name
        text state "PENDING, ACTIVE or SUSPENDED"
        text scope "platform and the operator's subject"
        text idempotency_key "unique with scope"
        bytea request_hash
        jsonb requested_fee_rule "kept so that registration can be finished"
        timestamptz confirmed_at "written before a repeat is answered"
    }
    sellers {
        uuid id PK
        uuid marketplace_id FK
        text idempotency_key
        bytea request_hash
        text display_name
        text state
        timestamptz confirmed_at "written before a repeat is answered"
    }
    api_keys {
        text key_id PK
        uuid marketplace_id FK
        text idempotency_key
        bytea request_hash
        text name
        bytea secret_encrypted
        text state
        text created_by
        timestamptz created_at
        timestamptz last_used_at
        timestamptz revoked_at
        timestamptz confirmed_at "written before a repeat is answered"
    }
    console_roles {
        text subject PK
        uuid marketplace_id FK
        text role
        text bound_by
        timestamptz bound_at
        timestamptz first_seen_at "null until the first request"
    }
    attention_items {
        uuid id PK
        text kind
        text ref
        uuid marketplace_id
        text state
        timestamptz opened_at
        timestamptz closed_at
        text closed_by "event or operator"
        bigint applied_version "newest event applied"
        text reason "for an operator's close"
        text trace_id
    }
    audit_log {
        uuid id PK
        timestamptz at
        text actor_type
        text actor_id
        uuid marketplace_id
        text action
        text resource_id
        text idempotency_key
        bytea request_hash
        integer status
        text reason
        text trace_id
        text acr
        timestamptz auth_time
        text source_address
        boolean bank_confirmed "null unless a mark as not paid"
    }
    command_log {
        text scope PK
        text idempotency_key PK
        bytea request_hash
        jsonb result
        timestamptz created_at
        timestamptz confirmed_at "written before a repeat is answered"
    }
    inbox {
        uuid message_id PK
    }
```

`sellers` and `api_keys` are unique on marketplace and idempotency key. `command_log` holds the commands listed in
[layer 2](#the-six-layers).

- A marketplace has at most five active keys. The count is checked in the transaction that inserts a key, with the
  marketplace row locked.
- `console_roles` holds marketplace staff only, and of the person only the subject. Operator roles come from the token.
  The subject is the primary key and a bind only inserts, so one person serves one marketplace.
- The identity provider keeps its users, factors and sessions in its own database. No Atlas service reads it.
- Every console command writes to `audit_log`: subject (`actor_id`), role (`actor_type`), `acr`, `auth_time`, source
  address, reason (where one is required) and trace id. A mark as not paid also records `bank_confirmed`.
- A command that runs in another service gets one row before the call and one with its outcome, because the two
  databases share no transaction.
- `GET /v1/audit` reads the rows of the caller's marketplace about keys, staff, webhook endpoints and suspensions.

An attention item has a kind and a reference. It closes by an event, or by an `ops_agent` with a reason. The close route
refuses a kind that only an event closes.

There is one item per kind and reference. `applied_version` is the version of the newest event applied to it. An older
event changes nothing. A closing event that finds no item stores a closed one, so an opening event that arrives late
does not open it. An item that was never open is not shown in the queue.

| Kind | Opened by | Closed by |
|---|---|---|
| Unmatched credit | `BankCreditUnmatched` | `BankCreditClosed` |
| Unmatched debit | `BankDebitUnmatched` | `BankDebitClosed`, or an `ops_agent` |
| Unknown outcome | `PayoutOutcomeUnknown`, `RefundOutcomeUnknown` | The event that ends it: `PayoutSettled`, `PayoutReturned`, `PaymentRefunded`, `RefundReturned`, `BankCreditClosed` |
| Returned refund | `RefundReturned` | An `ops_agent` |
| Hold reversed | `PaymentHoldReversed` | An `ops_agent` |
| Contradicted status | `BankStatusContradicted` | An `ops_agent` |
| Contradicted credit | `BankCreditContradicted` | An `ops_agent` |
| Rejected statement | `StatementRejected` | An `ops_agent` |
| Break | `BreakOpened` | `BreakResolved` |

`PayoutOutcomeUnknown` and `RefundOutcomeUnknown` carry a reason: no answer for 15 minutes, `ENQUIRY_REJECTED` or
`NOT_FINAL_AFTER_24_HOURS`.

Closing an item changes no money. An unmatched debit whose item an `ops_agent` closes stays `UNMATCHED` in `SUSPENSE`.

### Database rules

- Amounts are `BIGINT` minor units with a `CHAR(3)` currency ([ADR-0006](adr/0006-money-as-integer-minor-units.md)).
- Identifiers are time-ordered UUIDs, except payout and refund ids, which are
  [name-based](#the-six-layers). Time order serves index locality. The one thing that relies on the order of ids is
  paging `ListEntries` by account, and the ledger [keeps that order itself](#3-how-an-entry-is-posted). Order of events
  comes from the outbox sequence.
- Timestamps are `TIMESTAMPTZ` in UTC.
- The application's database roles may only `INSERT` and `SELECT` on the journal tables, so privileges enforce I2.
  On `entry_answers` they may also `UPDATE` the one column `confirmed_at`.
- The `edge-api` role may only `INSERT` and `SELECT` on `audit_log`.
- Accounts carry `CHECK (allow_negative OR balance_minor >= 0)`, a second guard for I3.
- Row-level security in `ledger` and `payments` is a second line of defence for tenants. The tenant role does not own the
  tables, and the tables use `FORCE ROW LEVEL SECURITY`
  ([ADR-0014](adr/0014-identity-tenancy-and-isolation.md)).

A scheduled job removes what is no longer needed:

| Data | Kept |
|---|---|
| Published outbox rows | 7 days |
| Inbox rows | 30 days |
| Command-log rows | 90 days |
| Webhook events, deliveries and attempts | 30 days |
| Edge idempotency records | 24 hours |
| Journal, `entry_answers`, `bank_movements`, statements, breaks, bank credits and debits, audit trail | Kept |

## 7. Event topology

```mermaid
flowchart LR
    LED["ledger"]
    PAY["payments"]
    REC["recon"]
    T1[["ledger.entries.v1"]]
    T2[["payments.events.v1"]]
    T3[["recon.events.v1"]]
    WH["webhook-dispatcher"]
    EDGE["edge-api"]

    LED --> T1 --> REC
    PAY --> T2
    T2 --> WH
    T2 --> EDGE
    REC --> T3 --> EDGE
```

| Topic | Key | Published by | Consumed by |
|---|---|---|---|
| `ledger.entries.v1` | entry id | `ledger` | `recon` |
| `payments.events.v1` | The id of the aggregate the event is about: payment id (also for a payment's refund), payout id or seller id. The bank reference for bank credit and bank debit events, `BankStatusContradicted` and the return of a credit. | `payments` | `webhook-dispatcher`, `edge-api` |
| `recon.events.v1` | break id for a break's events, statement id for `StatementRejected` | `recon` | `edge-api` |

The events, their consumers and their webhook names are listed in the [domain model](02-domain-model.md).

- Each topic has six partitions. The count is fixed at creation, because changing it would map keys to other
  partitions.
- In the reference topology three brokers (Kafka servers) keep three copies of each topic, and two must be in sync.
  Producers are idempotent and wait for all in-sync copies. An acknowledged publish survives the loss of one broker,
  and publishing goes on. With two down it stops, and outbox rows wait.
- Locally and in CI there is one broker and one copy.
- Each service has one consumer group. Its instances share the partitions, and order holds per key. A rebalance (the
  partitions moving between instances) can deliver a message twice. The inbox drops the repeat.
- Each topic has a dead-letter topic with the suffix `.dlq`. A dead letter keeps its headers.
- Topic retention is 7 days. A consumer that must rebuild further back reads the owning service's query API.
- Payloads are protobuf. Schemas are compiled in from `contracts/`. There is no schema registry at first.
- Every event has an envelope: event id, type, time it happened, marketplace id and `aggregate_version`. The type is the
  header `atlas-event-type` on every topic, so a consumer can skip an event without decoding it. The event id is in the
  header `atlas-event-id` too. The rest is in the payload. An `EntryPosted` names its marketplace in its entry.
- `PayoutReturned` and `RefundReturned` carry a `reason`: `REJECTED_BY_BANK`, `MARKED_NOT_PAID` or `SETTLE_REVERSED`.
- Each event carries the `traceparent` header, taken from its outbox row.
- A dependency error (database down, timeout, deadlock) is retried for ever with backoff while the consumer pauses.
  Consumer lag alerts.
- A permanent error (cannot be decoded, breaks the contract) is tried five times. Then the message goes to the
  dead-letter topic with an alert.
- Unknown event types are skipped by design.
- After the cause is fixed, a documented redrive command (one that publishes dead letters again) sends them back to their
  topic. A consumer that has already applied a newer event for the aggregate ignores them.
- The SQS queue for statements follows the same plan: a redrive policy with five receives, a dead-letter queue, an alert
  on its depth and the same redrive step.
- Offsets are committed after the database transaction.
- `edge-api` consumes only to fill and close items in the operator attention queue. `BankCreditClosed` and
  `BankDebitClosed` are for that queue alone.

See [ADR-0009](adr/0009-kafka-and-protobuf-for-events.md).

## 8. Reconciliation and webhook rules

### Statement file

Comma-separated. A header with the bank account, statement date, opening balance and closing balance. Then one line per
movement:

| Field | Meaning |
|---|---|
| Bank reference | The bank's identifier for the movement. Unique for ever. |
| Value time | When the money moved |
| Direction | Credit or debit |
| Amount | Minor units |
| Reference | For a credit, the virtual account. For a debit, the idempotency key Atlas sent: the payout id or refund id. |
| Counterparty account | For a credit, the sender. For a debit, the receiver. |
| Narrative | Free text. Stored, never logged, never shown to a marketplace. |

The last line is a trailer: an HMAC-SHA256 over all bytes before it, keyed with the bank's statement secret from Secrets
Manager. A missing or wrong trailer rejects the file.

### Loading

- A statement covers one calendar day in Singapore time. The cut-off is the end of that day.
- A file with a checksum already recorded for that bank account and date is a repeated delivery and is ignored.
- A statement is unique on bank account and date among statements that are not `REJECTED`. A different file for a date
  already taken is `REJECTED` and raises an attention item. Replacing an accepted statement is outside version 1.
- The file is read as a stream and inserted in batches of 5,000 lines in one transaction. No more than one batch is held
  in memory.
- **Proof 1** has two parts: opening balance plus lines equals closing balance, and the opening balance equals the
  previous statement's closing balance. If either fails the statement is `REJECTED`, with an attention item.
- The first part is checked at load. The second needs the previous day, so statements are processed in date order: a
  statement whose previous day has not been loaded waits in `RECEIVED`. The first statement must open at zero.
- The loader extends the time its queue message is hidden while it loads
  ([shared work](#work-shared-between-instances)).
- A `REJECTED` statement does not take its date, and its lines never count. A corrected file for that date is loaded as
  a new statement.
- An alert fires when no statement for a date has arrived by 10:00 the next day.

### Matching

Matching is by bank reference and is done with set-based SQL, not in application memory.

- `recon` keeps `ledger_bank_postings`, filled from `EntryPosted`: one row per entry that touches `BANK_SAFEGUARDING`,
  with its bank reference, signed amount, kind, value time and creation time.
- For each bank reference, the **ledger net** is the sum of its signed postings, corrections included.
- A line and a ledger net with the same bank reference and the same signed amount are a match.
- A bank reference on more than one line matches on the first, by statement date and line number. Each extra line is
  matched by its derived reference.
- Matching starts when the previous day has been matched and the `ledger.entries.v1` consumer has read up to the offset
  that was the end of the topic when the file finished loading.
- **Matching is shared work.** One instance takes the statement row with a lease of 10 minutes, renews it while it runs,
  and matches ([shared work](#work-shared-between-instances)). If it dies, another starts the matching again.
- A posting belongs to the statement of its value date. A correction takes the value time of the movement it corrects.

**A timing difference is judged by the value date.**

- A reference with a ledger net and no line is a timing difference only until the statement of the day **after its value
  date** has been matched.
- When a statement is matched, `MISSING_AT_BANK` opens for every reference with a net that is not zero, no line, and a
  value date before that statement's date. Not only for the day before.
- When a posting arrives whose value date is already past that point, the break opens at once. So a credit notification
  with an old value time and no line is flagged at once.

**Every reference is evaluated again when anything about it changes.**

- `recon` evaluates a bank reference on every `EntryPosted` for it, and when a statement that carries a line for it
  is matched, whether or not a break is open. It compares the ledger net with the lines that count, under the rule
  above.
- **Only lines of a statement that has reached `MATCHING` count.** A statement gets there in date order and only
  after proof 1 has passed. It is never rejected afterwards. A line on a statement that is still `RECEIVED`, or on
  a `REJECTED` one, counts for nothing: it does not open, close or change a break, and no `INGEST` or `WRITE_OFF`
  is made for it. So a file that loads early and is rejected later cannot use up a key.
- A posting is stored and its reference evaluated in one transaction, under a lock on the reference. Matching takes a
  lock that excludes these transactions while it writes its result. So of two changes the later evaluation sees both.
- **At most one break is open per bank reference.** A derived reference counts as its own. A unique rule on the table
  enforces it. Opening a break is "insert if none is open", so two `recon` instances cannot open two.
- The kind of an open break follows the current difference. The break closes when there is none.
- A break that is `RESOLVING` does not close or change kind until its call has answered. Then the reference is evaluated
  again.

**Which statement a break is raised on.** The oldest statement that has reached `MATCHING` and is not yet
`RECONCILED`, or else the next statement to be matched. Statements become `RECONCILED` in date order: a statement
does not become `RECONCILED` while an earlier one is not, or while a break raised on it is open. `RECONCILED` stays
final.

**Cost.** Three set-based queries over indexed bank references find lines without postings, postings without lines and
amounts that differ. For the 100,000-line target, time grows with the join and memory stays flat.

### Break kinds

| Kind | Meaning | Allowed |
|---|---|---|
| `MISSING_IN_LEDGER` | A line whose bank reference has no ledger posting, or a ledger net of zero. | `INGEST` |
| `MISSING_AT_BANK` | A ledger net that is not zero, with no line, after the statement of the day after its value date was matched. | `REVERSE`. `WRITE_OFF` only while a `CANNOT_REVERSE` is recorded. |
| `AMOUNT_MISMATCH` | A line and a ledger net that is not zero, with different amounts. | `WRITE_OFF` |
| `DUPLICATE_LINE` | A bank reference on more than one line, on one statement or on two. | `INGEST` |
| `BALANCE_DIFFERENCE` | Proof 2 leaves a remainder. | None |

Every state of one bank reference, and where it ends. An extra line counts under its derived reference.

| Line | Ledger entries for the reference | Break | Path | Ends |
|---|---|---|---|---|
| Yes | None | `MISSING_IN_LEDGER` (`DUPLICATE_LINE` for an extra line) | `INGEST`: `payin`, `unmatched`, settle, late settle or unmatched debit | Matched, by the "net different" row if the amounts differ |
| Yes | Net zero | `MISSING_IN_LEDGER` | `INGEST`: credit restore, debit restore, late settle or unmatched debit | Matched, by the "net different" row if the amounts differ |
| Yes | Net equal to the line | None | | Matched |
| Yes | Net different, not zero | `AMOUNT_MISMATCH` | `WRITE_OFF` of the difference | Matched |
| No | None | None | | Matched: nothing on either side |
| No | Net zero (equal to no line) | None | | Matched |
| No | Net not zero, the movement can be undone | None while a timing difference, then `MISSING_AT_BANK` | A later line, or `REVERSE` | Matched |
| No | Net not zero, a row it needs is busy | `MISSING_AT_BANK` | `REVERSE` answers `BUSY`. It is asked again when the other step has ended | Matched, by the row above or below |
| No | Net not zero, the money is in a final place | `MISSING_AT_BANK` | `REVERSE` answers `CANNOT_REVERSE`, then `WRITE_OFF` | Matched: net zero |

A settle or late settle is for the instruction's amount. If the line differs, `INGEST` leads to the "net different" row,
and `WRITE_OFF` finishes it. So every case ends matched.

### Resolutions

The resolutions are `INGEST`, `REVERSE` and `WRITE_OFF`. A resolution is a request.
**A break closes when the difference is gone**, not when an operator clicks.

**The break's claim.** A break is `OPEN`, `RESOLVING` or `RESOLVED`.

- A request first saves `RESOLVING` with the resolution, operator, reason and request id, and the exact request it
  will send (`resolution_request`; for a write-off, the signed amount and the expected net). This succeeds only if
  the break is `OPEN`. Then `recon` makes the call. So two operators cannot both act on one break.
- An answer other than success puts the break back to `OPEN` and is recorded on it. Two exceptions keep it
  `RESOLVING`, and recovery asks again: a line that waits for a claim, and `IN_PROGRESS` for a `REVERSE` or a
  `WRITE_OFF`.
- After a success, `recon` waits for the `EntryPosted` of the entry the answer names, and evaluates the reference again.
  If the difference is gone, the break becomes `RESOLVED`. It records the resolution, the operator, the reason and the
  closing entry. If another difference is there, the break goes back to `OPEN` with the kind that fits it.
- A break `RESOLVING` for more than 60 seconds is tried again by a recovery scheduler in `recon`. It sends the stored
  request unchanged, even if the net has moved since. After 5 minutes an alert fires.
- An `OPEN` break also closes by itself when a late posting or a later line removes the difference.
- The request id is the operator's `Idempotency-Key`. The resolve command writes its row in `recon`'s command log when
  it claims the break, and the result is filled in when `payments` answers. A repeat before that is told that the
  request is in progress. A repeat after a success gets the stored result.
- If the answer puts the break back to `OPEN` and nothing was applied, the row is removed in the same transaction. So
  the operator can send the same key again.

**`INGEST`** sends the line to `payments`, which posts one entry ([bank facts](#a-line-sent-by-ingest)). If the
instruction settles for another amount than the line, the break becomes an `AMOUNT_MISMATCH`. A `DUPLICATE_LINE` is
ingested under its derived reference: a statement that passed proof 1 counts both lines in its balance, so the bank
moved the money twice.

**Every correction goes through `payments`**, and carries the net it expects. The ledger posts it only if
`bank_movements` holds exactly that net for the reference. Otherwise it answers `NET_CHANGED`, `payments` clears its
claims, the break goes back to `OPEN`, and the reference is evaluated again. The refusal is not stored as the key's
answer, so the same key can be tried again.

**`REVERSE`** is the call `payments.ReverseBankMovement(bank reference)`. It undoes a posting the bank never made. It
carries the break's request id and the operator's name and reason. `payments` claims every row it changes in one
transaction. The net it expects is the signed amount of the movement. The entry points at the entry it reverses.

It gives one of four answers:

| Answer | When | The break |
|---|---|---|
| `REVERSED` | The reversal entry for this reference exists, posted now or by an earlier call. | Closes on the `EntryPosted`. |
| `IN_PROGRESS` | This same request holds the claim. | Stays `RESOLVING`. Recovery asks again. |
| `BUSY` | Another step holds a claim on a row it needs, or the row is in a state that ends by itself: payment `REFUNDING`, credit `RECEIVED` or `RETURNING`, an instruction that is not final. | Back to `OPEN`, "busy" recorded. `WRITE_OFF` is **not** unlocked. The `ops_agent` tries again later. |
| `CANNOT_REVERSE` | The money is in a final place (the list below). | Back to `OPEN`, refusal recorded. `WRITE_OFF` is unlocked, and `payments` checks again when it is asked. |

- The call is idempotent by the break's request id, through the command log. A repeat after success answers `REVERSED`,
  never `CANNOT_REVERSE`.
- A claim is never a reason for `CANNOT_REVERSE`.

| The posting | Needs | Entry | Afterwards |
|---|---|---|---|
| Pay-in | Credit `MATCHED`, payment `HELD` | `payin-reverse:{bank reference}`: debit `SELLER_PENDING`, credit `BANK_SAFEGUARDING` | Payment `AWAITING_PAYMENT`, credit `REVERSED`. `PaymentHoldReversed`. |
| Unmatched credit | Credit `UNMATCHED` | `payin-reverse:{bank reference}`: debit `SUSPENSE`, credit `BANK_SAFEGUARDING` | Credit `REVERSED`. `BankCreditClosed`. |
| Settle of a payout | Payout `SETTLED`, no bounced credit assigned, no bank debit names the instruction | `settle-reverse:{bank reference}`: debit `BANK_SAFEGUARDING`, credit `SELLER_AVAILABLE` | Payout `RETURNED`. `PayoutReturned`, reason `SETTLE_REVERSED`. |
| Settle of a payment's refund | Refund `SETTLED`, no bank debit names the instruction, the payment's own pay-in neither written off nor `REVERSED` | `settle-reverse:{bank reference}`: debit `BANK_SAFEGUARDING`, credit `SELLER_PENDING` | Refund `RETURNED`, payment `HELD`, credit `MATCHED`. `RefundReturned`, reason `SETTLE_REVERSED`. |
| Settle of a credit's return | Refund `SETTLED`, no bank debit names the instruction, the credit's own movement neither written off nor `REVERSED` | `settle-reverse:{bank reference}`: debit `BANK_SAFEGUARDING`, credit `SUSPENSE` | Refund `RETURNED`, credit `UNMATCHED`, `unmatched_seq` one higher. `RefundReturned`, reason `SETTLE_REVERSED`, and `BankCreditUnmatched`. |

Every need in the table also says "and no other step holds a claim on it". A claim gives `BUSY`. So does a state that
ends by itself. `CANNOT_REVERSE` is the answer when the need is not met and will not be:

- for a pay-in: the payment is `RELEASED` or `REFUNDED`;
- for an unmatched credit: it is `RETURNED_TO_SENDER`, `ASSIGNED_TO_SELLER` or `OFFSET`;
- for a payout's settle: a bounced credit is assigned to the payout;
- for any settle: a bank debit names its instruction (`bank_debits.instruction_id`). The write-off of the settle then
  cancels that unmatched debit's amount in `SUSPENSE`;
- for a refund's settle: the money would go back to a payment or a credit whose own pay-in is written off or `REVERSED`.
  **Written-off money never comes back to a place it can be spent from.** The write-off of the settle then cancels the
  first write-off in `SUSPENSE`.

If a later statement does show the movement, its line has a ledger net of zero: `MISSING_IN_LEDGER`, `INGEST`, and a
late settle or a restore applies. The movement then has a line, so it cannot be missing again. This cannot loop.

**`WRITE_OFF`** is the call `payments.WriteOffBankMovement(bank reference, break id, signed amount, expected net)`.
`payments` posts the entry `recon-writeoff:{break id}` between `BANK_SAFEGUARDING` and `SUSPENSE`, in the direction the
break needs. It carries the break's request id, the operator and the reason, and is idempotent through the command log.

- **For an `AMOUNT_MISMATCH`** it needs nothing else. No row is claimed. A repeat sends the request stored on the
  break, so a crash after the posting does no harm.
- **For a `MISSING_AT_BANK`** (the write-off brings the net to zero), `payments` first claims the rows of the reference:
  the credit and its payment, or the payout or refund with the rows its reversal would change. Then it checks again, at
  that moment, that the movement cannot be reversed.
  - If it can be reversed, the answer is `CAN_REVERSE`. Nothing is posted. The break goes back to `OPEN`, and its
    recorded `CANNOT_REVERSE` is cleared. The operator then asks for `REVERSE`.
  - If a row is busy, the answer is `BUSY`, as for `REVERSE`. If this same request holds the claim, it is
    `IN_PROGRESS`, and the break stays `RESOLVING`.
  - Otherwise the entry is posted. The save step sets `written_off_at` on the row whose movement it was: the bank credit
    for a pay-in or an unmatched credit, the bank instruction for a settle.
- A credit restore or a debit restore cancels the write-off and clears the mark.
- The entry carries the bank reference of the movement it corrects. There is no write-off without one.
- It never changes what a seller holds. It makes the ledger's bank account agree with the bank and leaves the difference
  named in `SUSPENSE`.
- A write-off that lowers `SUSPENSE` names a **shortfall**: Atlas owes more than the bank holds. One that raises it
  names a surplus.
- Covering a shortfall with the platform's own money, and passing a surplus on, are outside version 1. The difference
  stays visible by the figures in [what can wait](#what-can-wait-in-suspense-or-in-transit) and by its alert.

**`BALANCE_DIFFERENCE`.** With proof 1 and the rule for duplicate lines, a remainder in proof 2 can only come from a
defect, in the bank's file or in Atlas. No operator can resolve it with an entry. It stays open, an alert fires, and the
statement cannot become `RECONCILED`. It closes only when the remainder is gone.

### Proofs

A statement is `RECONCILED` only when both proofs pass and it has no open break (I7). Proof 1 is in
[loading](#loading).

**Proof 2 is computed as of the statement.** For statement D with cut-off c:

1. For each bank reference, the difference is its lines on statements up to and including D, minus its ledger postings
   with a value time up to c.
2. The closing balance of D must equal the ledger's bank balance at c (the sum of postings up to c, as `recon` holds
   them) plus the sum of these differences.
3. Every difference that is not zero must be a timing difference or an open break.

Any remainder opens `BALANCE_DIFFERENCE`. Lines and postings after D never count, however late D is evaluated again.
A difference stays a timing difference of D if a later statement carries its line, or if the statement after the
posting's value date has not been matched yet, or if the reference's lines and its whole ledger net agree, whatever
their dates.

**Example.** Two pay-ins have a value time on day D: A of 100.00 and B of 50.00. The bank lists B on the next day.

| | Evaluating D | Evaluating D+1 |
|---|---|---|
| Lines counted | A 100.00 | A 100.00, B 50.00 |
| Closing balance | 100.00 | 150.00 |
| Ledger balance at the cut-off | 150.00 | 150.00 |
| Differences | B: 0.00 - 50.00 = -50.00 | none |
| Check | 150.00 - 50.00 = 100.00 | 150.00 + 0.00 = 150.00 |

- D passes: B is a timing difference.
- Evaluated again after D+1 has loaded, D gives the same figures and opens no break. Counting B's later line would make
  B's difference zero and leave a false remainder of 50.00 on D.
- Had D+1 not listed B either, `MISSING_AT_BANK` would open when D+1 is matched, because B's value date is before D+1.
  It would be raised on D+1, as D is already `RECONCILED`.

The invariant checker separately proves that `recon`'s table equals the ledger's own postings on that account.

### What can wait in suspense or in transit

| Money | What moves it | Declared limit |
|---|---|---|
| Unmatched credit in `SUSPENSE` | Assign to a payment or a seller, return, offset. A reversal if it never arrived. | None. It waits for an `ops_agent`. |
| Unmatched debit in `SUSPENSE` | Offset against a credit of the same amount. The write-off of a missing settle for the same instruction cancels its amount. | Otherwise the shortfall stays |
| Written-off difference in `SUSPENSE` | A restore, if a later statement lists the movement. The write-off of a refund's settle cancels the write-off of its pay-in. | Otherwise the surplus or shortfall stays |
| `PAYOUTS_IN_TRANSIT`, `REFUNDS_IN_TRANSIT` | Status, enquiry, statement line, or [mark as not paid](#s6-payout-with-an-unknown-outcome) 24 hours after reservation | None. It waits for an `ops_agent`. |

**A shortfall is shown by its parts**, not by the suspense balance alone: a credit and a debit in `SUSPENSE` can hide
each other. `recon` exposes three figures:

1. the total of open unmatched credits;
2. the total of open unmatched debits;
3. the net of write-offs not cancelled by a restore: all write-offs plus the restores that cancel them.

- `SUSPENSE` must equal the credits, minus the debits, plus the write-off net. A difference is a defect and alerts at
  once.
- `recon` asks `payments` for the first two with the read `payments.GetSuspenseTotals`, which also says whether a
  claim on a bank credit or bank debit is open. It computes the third from `EntryPosted`. It reads the balance of
  `SUSPENSE` from the ledger (`ledger.GetBalance`).
- The figures are compared only when no such claim is open and `recon` has read the ledger's events up to that
  moment. Otherwise they are read again. If no comparison has completed for 15 minutes, an alert fires.
- A credit counts as open from its entry until the entry or the offset that takes it out of `SUSPENSE`.
- An alert fires when an unmatched debit is open for 24 hours, unless the write-off of a settle cancelled it, and
  whenever the write-off net changes. The alerts on the
  balance of `SUSPENSE` stay.

### Webhook rules

| Rule | Value |
|---|---|
| Attempts | Seven. The waits between them are 1 minute, 5 minutes, 30 minutes, 2 hours, 6 hours and 12 hours, each with jitter. The last is about 21 hours after the first. Then `DEAD`. |
| Timeout | Ten seconds per attempt. |
| Signature | `Atlas-Signature: t=...,v1=...`, the signed string of [section 1](#1-public-api) with the event id in the idempotency slot. Each attempt has a fresh `t`. The secret is the endpoint's, from Secrets Manager. After a rotation there are two values for 24 hours: `t=...,v1=...,v1=...`. A second rotation inside 24 hours drops the oldest secret at once. |
| Protection | A cap on concurrent sends and a circuit breaker, both per endpoint. A circuit breaker stops sending for a while after repeated failures. |
| Payload | `id` (the event id), `type`, `created_at` and `data`: the resource as a `GET` would have returned it when the event was made. For `webhook.test`, `data` holds only the endpoint id. `payout.returned` and `payment.refund_returned` also carry `reason`, next to `data`. |
| Order | Not guaranteed. The marketplace treats the event id as an idempotency key. |
| Corrections | A statement can change an outcome already reported. See below. |
| Retention and replay | Events and deliveries are kept 30 days. The marketplace's backend or a `marketplace_admin` replays. A replay after 30 days answers `NOT_FOUND`: the event is gone. |
| Deleted endpoint | Its undelivered deliveries end `DEAD` and cannot be replayed. |
| Trace | The POST carries `traceparent` and the event id. The signature does not cover `traceparent`. |
| Address guard | See below. |
| Redirects | Not followed. |

**Event types.** An endpoint subscribes to a list of types. The domain events behind them are in the
[domain model](02-domain-model.md#10-events-that-cross-contexts).

| Type | Sent when |
|---|---|
| `payment.held` | The buyer's money arrived and is held. |
| `payment.expired` | The payment's expiry passed with no matching credit. |
| `payment.hold_reversed` | A pay-in was reversed after a statement: the payment is `AWAITING_PAYMENT` again. |
| `payment.released` | The payment was released to the seller. |
| `payment.refund_started` | A refund's money was reserved. |
| `payment.refunded` | The bank paid the refund. |
| `payment.refund_returned` | The refund did not go out: the payment is `HELD` again. |
| `payout.declined` | The seller's available balance did not cover the payout. |
| `payout.settled` | The bank paid the payout. |
| `payout.returned` | The payout did not go out: the money is back in the seller's available balance. |
| `seller.payout_destination_changed` | A seller's bank account was set or changed. |
| `webhook.test` | A marketplace admin asked for a test event. |

The `reason` of `payout.returned` and `payment.refund_returned` is `REJECTED_BY_BANK`, `MARKED_NOT_PAID` or
`SETTLE_REVERSED`. After `MARKED_NOT_PAID` a new payout or refund pays the same person twice if the bank did pay the
first one ([S6](#s6-payout-with-an-unknown-outcome)).

No event says that an outcome is unknown. A payout or refund in `UNKNOWN` shows that state when read, and ends with one
of the events above.

**The test event.** `POST /v1/webhook-endpoints/{id}/test` sends it.

- It is signed like any event and has the type `webhook.test`.
- It goes only to the endpoint asked for, whatever that endpoint subscribes to.
- A `marketplace_admin` asks for it in the console. It needs no step-up.
- It is not retried. It is recorded as a delivery, which ends `DELIVERED` or `DEAD`.

A marketplace must accept these sequences, each at most once per payout or refund:

- `payout.returned` followed by `payout.settled` (a late settle);
- `payout.settled` followed by `payout.returned` (a settle reversal);
- `payment.refund_returned` followed by `payment.refunded`, and `payment.refunded` followed by
  `payment.refund_returned`.

The address guard stops a webhook URL from reaching inside Atlas's network (server-side request forgery).

- Only `https` URLs.
- Every address the name resolves to must be public unicast. Refused: loopback, private, link-local, unspecified,
  multicast, IPv6 unique-local, and IPv4-mapped forms of these.
- The check runs at registration and again at each attempt.
- The dispatcher resolves the name once per attempt and connects to the address it checked. A name that changes its
  answer cannot slip through.
- The response body is read up to 64 KB and ignored.
- The `local` and `ci` profiles set an allow-list of host names for the demo receiver. It is empty by default.
