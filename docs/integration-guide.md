# Integration guide

> Status: design. Nothing described here is built yet. This guide is the contract the build will implement. When the
> build reaches webhooks, its worked example will run as an end-to-end test.

This guide is for a developer at a marketplace. A marketplace is a customer of Atlas. Its backend (its own server code)
calls the Atlas API to take payments from buyers and to pay sellers. The words used here are those of the
[glossary](02-domain-model.md#4-glossary). The full behaviour is in the [system design](04-system-design.md).

- **Field names.** Request and response shapes will be fixed by the OpenAPI contract in `contracts/`. This guide names
  a field only where the design already does.
- **Bodies.** Requests and responses are `application/json`. Errors are `application/problem+json`. A `POST` that
  creates a resource answers 201. A command on an existing resource, and every read, answers 200.
- **Times** are RFC 3339 in UTC. **Account numbers** are strings of digits. Every key, secret and id in an example is
  made up.
- **Amounts.** `{"amount": 10000, "currency": "SGD"}` is a whole number of minor units (cents). This is 100.00.
  Version 1 accepts Singapore dollars (SGD) only.

## 1. What you get at onboarding

An operator is a person at Atlas. A marketplace admin is a person at your marketplace with the role
`marketplace_admin`. The flow is [S0](04-system-design.md#s0-onboard-a-marketplace).

| Step | Who | What happens |
|---|---|---|
| 1 | Operator (`ops_admin`) | Creates the marketplace with its name and fee rule. It becomes `ACTIVE` once its ledger accounts are open. |
| 2 | Operator (`ops_admin`) | Binds your first marketplace admin, by the subject (`sub`) the identity provider gave that person. |
| 3 | Marketplace admin | Signs in to the console with a second factor and creates an API key. The key id and secret are shown once. |
| 4 | Marketplace admin | Registers a webhook endpoint (a URL of yours that receives events). Its secret is shown once. |
| 5 | Marketplace admin | Sends a test event and checks your signature code against it. |
| 6 | Your backend | Creates a seller, sets a payout destination and takes a payment. |

### Your staff

- **You manage your own staff.** A `marketplace_admin` uses `POST /v1/staff`, `GET /v1/staff` and
  `DELETE /v1/staff/{subject}` in the console. The roles are `marketplace_admin` and `marketplace_viewer`. A viewer only
  reads ([roles](04-system-design.md#roles)).
- **An operator binds only the first admin,** or a new one if none is left. An operator can unbind anyone, with a reason.
- You cannot unbind your last `marketplace_admin` (`INVALID_STATE`). One person serves one marketplace: binding a
  subject that is already bound anywhere is refused with `SUBJECT_ALREADY_BOUND`.
- There is no invitation flow. A binding typed for the wrong person gives that person access.
- **When a person leaves,** unbind them, which takes effect at once. The console then lists the API keys they created and
  the endpoints they registered or rotated. Revoke and rotate those: a copied secret works until you do.

### Keys, endpoints and the console

- **API keys and webhook changes are console only,** for a `marketplace_admin`. An API key cannot create another key, or
  register, delete, rotate or test an endpoint. An operator can revoke a key, but their own session can never create or
  read a secret.
- **Keep secrets on your server.** A lost secret cannot be read again.
- **Five active keys at most.** To rotate a key, create a second one, switch your backend to it, then revoke the first.
- **A second factor** is a passkey or a one-time code. Every console sign-in needs one.
- **Step-up** means signing in again before a sensitive action, when you signed in more than 5 minutes ago. It applies
  to creating or revoking a key, binding or unbinding staff, registering or deleting a webhook endpoint and rotating a
  webhook secret. It is a 5-minute window, not an approval of one command.
- **The console has no route that moves your money.** Release, refund and payout exist only on the signed API. But a
  `marketplace_admin` can create an API key, and a key moves money. Protect those accounts.
- **The access log** (`GET /v1/audit`, console only, `marketplace_admin`) shows changes to keys, staff, webhook
  endpoints and suspensions, with who and when. No notice is pushed to you, so read it.
- **Operator risk.** An `ops_admin` could unbind your admins, bind their own account and create a key. It is audited and
  raises an alert.
- **Sessions.** A staff session ends after 30 minutes without activity, and after 12 hours at most.

## 2. Signing a request

Your backend signs every request with its API key. The request never carries the secret.

| Header | Value |
|---|---|
| `Atlas-Key-Id` | The key id. |
| `Atlas-Signature` | `t=<unix time>,v1=<signature>` |
| `Idempotency-Key` | Your name for one instruction. Needed on every request that changes something ([section 3](#3-idempotency)). |

An `Idempotency-Key` is 1 to 64 characters from letters, digits, `-` and `_`. Anything else is refused with
`VALIDATION_FAILED`. With no dot in the key, and none in the hash, the signed string can be split in one way only, from
the right.

The signature is an HMAC (a signature made with a shared secret):

```text
v1 = hex(HMAC-SHA256(secret, "{t}.{METHOD}.{path with query}.{idempotency key}.{SHA-256 of the body, hex}"))
```

- `t` is Unix time in seconds. The signature and the body hash are written in lower-case hex.
- The HMAC key is the secret's bytes: the string shown at creation, as it is. Do not decode it.
- The path with query is exactly what you send, for example `/v1/payments?state=HELD`, or the path alone.
- The idempotency slot holds the `Idempotency-Key` header. For a `GET` it is empty, so two dots follow each other.
- The hash is over the raw bytes of the body. With no body it is the hash of the empty string.
- **Sign the exact bytes you send.** Build the body once, hash those bytes and send those bytes. Do not serialise it a
  second time.
- **The five-minute rule.** Atlas rejects a request whose `t` is more than five minutes from its clock. Keep your
  server's clock in sync with a time service.
- **Sign each attempt.** A late retry needs a new `t` and signature, with the same `Idempotency-Key`.
- A captured request cannot be replayed under a new idempotency key, because the key is signed.

### Worked example

These values are examples. They are not real credentials, and the time is long outside the five-minute window of any
real call. Use them to test your signing code. The body holds only the amount. A real payment request will carry more
fields, which the contract in `contracts/` will fix.

```text
key id:        key_example
secret:        atlas-example-secret-not-real
request:       POST /v1/payments
Idempotency-Key: order-example-0001
body:          {"amount": 10000, "currency": "SGD"}
body SHA-256:  6c4e55334aa94a0292b89cbcb07f222fd130d7131a1de0454c1ced13c69fde6b
signed string: 1800000000.POST./v1/payments.order-example-0001.6c4e55334aa94a0292b89cbcb07f222fd130d7131a1de0454c1ced13c69fde6b
header:        Atlas-Signature: t=1800000000,v1=0cc23a15f60e38ad84fea6b943a1ef36b1e31c112a49f6901626ae77f118ca17
```

## 3. Idempotency

Idempotency means that sending one instruction twice has one effect.

- Every request that changes something (`POST`, `PUT`, `DELETE`) must carry `Idempotency-Key`. Without it the answer is
  `IDEMPOTENCY_KEY_REQUIRED`.
- A key is unique within your marketplace.
- **Same key, same request:** once the command has taken effect, you get its result. Nothing happens twice.
- **Same key, different request:** once the command has taken effect, `IDEMPOTENCY_CONFLICT`.
- **Same key while the first is still running:** `REQUEST_IN_PROGRESS`, with `Retry-After`.
- "Same request" means the same method, path with query and body.

### What is remembered

The edge (the part of Atlas that receives your request) stores **only a 2xx answer**, for 24 hours. Every other answer
leaves the key free. The command behind the edge keeps the key too:

| Command | How long its key is kept |
|---|---|
| It creates a row, such as a seller, payment, payout or refund | As long as the row lives. |
| Any other, such as setting a payout destination, a release or a replay | 90 days. A repeat returns the first result and applies nothing. |

After 90 days, a repeat of a command of the second kind is a new command.

### After an error or a timeout

After `DEADLINE_EXCEEDED`, `OVERLOADED`, a timeout on your side or a dropped connection, you may not know whether the
command ran.

1. Repeat the request with the **same** `Idempotency-Key` and the same body, signed with the current time.
2. Never switch to a new key to "try again". A new key is a new command, and it can create a second payment or payout.

The same key runs the command again safely: if it already ran, you get its result. So choose the key from your own
record of the instruction, and store it before you send.

A refusal is different from a success. After one, fix the cause and send the same key again. A payout that is created
`DECLINED` is not a refusal: it is a success that answers with a payout.

### Responses that hold a secret

Creating an API key, registering a webhook endpoint and rotating a secret return a secret once. A repeat returns the
resource without it. Rotate a lost webhook secret. Replace a lost API key with a new one and revoke the old one.

## 4. The money flow, call by call

A payment is held until you release it. Release moves it to the seller's available balance, minus your fee. A payout
sends available money to the seller's bank account.

```mermaid
sequenceDiagram
    participant M as Marketplace backend
    participant A as Atlas
    actor Y as Buyer
    participant B as Bank
    participant H as Webhook endpoint

    M->>A: POST /v1/sellers
    M->>A: PUT /v1/sellers/{id}/payout-destination
    A->>H: seller.payout_destination_changed
    M->>A: POST /v1/payments
    A-->>M: virtual account and expiry
    M->>Y: show the account, amount and expiry
    Y->>B: transfer the exact amount
    B->>A: credit notification
    A->>H: payment.held
    M->>A: POST /v1/payments/{id}/release
    A-->>M: RELEASED
    A->>H: payment.released
    M->>A: POST /v1/payouts
    A-->>M: RESERVED or DECLINED
    alt RESERVED
        A->>B: send transfer
        B->>A: settled
        A->>H: payout.settled
    else DECLINED
        A->>H: payout.declined
    end
```

Each request also carries `Atlas-Key-Id` and `Atlas-Signature`. Ids in braces are the ids Atlas gives you.

### 4.1 Create a seller

`POST /v1/sellers`, with `Idempotency-Key: seller-example-0001`.

- Atlas creates the seller and their wallet: a pending balance and an available balance.
- The call is synchronous. If it fails half way, repeat it with the same key. No webhook follows.
- Read back with `GET /v1/sellers/{id}` and `GET /v1/sellers/{id}/balances`.

### 4.2 Set the payout destination

`PUT /v1/sellers/{id}/payout-destination`, with `Idempotency-Key: destination-example-0001`.

- The payout destination is the seller's bank account. A seller has one.
- Webhook: `seller.payout_destination_changed`.
- A change affects later payouts only. A payout already reserved goes to the account it was reserved with.

### 4.3 Create a payment

`POST /v1/payments`, with `Idempotency-Key: order-example-0001`. The amount is `{"amount": 10000, "currency": "SGD"}`.

- The answer gives a virtual account (an account number for this payment alone) and an expiry.
- You can set the expiry at creation, from 15 minutes to 7 days. The default is 24 hours.
- The state is `AWAITING_PAYMENT`. No bank call is made yet and no webhook follows.
- The fee is fixed now: your rate in basis points plus a fixed amount, rounded half up to the cent.
- Show the buyer the virtual account, the exact amount and the expiry.

### 4.4 The buyer pays

- The buyer transfers the **exact** amount to the virtual account.
- When the bank reports the transfer, the payment becomes `HELD`. Webhook: `payment.held`.
- A wrong amount does not move the payment. See [section 5](#5-refunds-expiry-and-things-that-go-wrong).
- `GET /v1/payments/{id}` shows the state, the timeline (the list of state changes) and the refund, if any.

### 4.5 Release

`POST /v1/payments/{id}/release`, with `Idempotency-Key: release-example-0001`.

- Only a `HELD` payment can be released. Release is always your explicit call. There is no timer.
- The answer shows `RELEASED`. The seller's available balance grows by the amount minus the fee.
- For 100.00 with a fee of 3.00, the seller gets 97.00. Webhook: `payment.released`.
- A release refused with `INSUFFICIENT_FUNDS` leaves the payment `HELD`. You can ask again later.

### 4.6 Payout

`POST /v1/payouts`, with `Idempotency-Key: payout-example-0001`. The amount is `{"amount": 5000, "currency": "SGD"}`.

- Any amount up to the seller's available balance. There is no payout fee.
- The answer shows `RESERVED`: the money left the available balance and waits for the bank. Or it shows `DECLINED`
  ([section 5](#5-refunds-expiry-and-things-that-go-wrong)).
- `RESERVED` does not mean paid. Atlas sends the transfer afterwards, and the payout passes through `SUBMITTED`.
- Webhook when the bank has paid: `payout.settled`. If it did not pay: `payout.returned`, with a
  [reason](#why-a-payout-or-refund-came-back).

### Reading lists

- `GET /v1/payments` filters by seller and state. `GET /v1/payouts` and `GET /v1/sellers` list too.
- Lists take `limit` and `cursor`, and return `items` and `next_cursor`. `limit` is 20 by default and at most 100.
  `next_cursor` is present when there is another page.
- Lists can be a few seconds behind. A read of one resource by id is current. Decide from reads by id.

## 5. Refunds, expiry and things that go wrong

The states: [payment](04-system-design.md#payment), [payout](04-system-design.md#payout), [refund](04-system-design.md#refund).

### Refund

`POST /v1/payments/{id}/refund`, with `Idempotency-Key: refund-example-0001`.

- Full amount only, and only while the payment is `HELD`. No fee is charged.
- The answer is 200 with the payment, which now carries its refund.
- The money returns to the bank account that paid. You do not give an account number.
- There is no refund route to read. `GET /v1/payments/{id}` returns the refund's id, state, amount and, when it was returned, its reason. After several
  refunds it is the latest.
- The payment becomes `REFUNDING` (webhook `payment.refund_started`), then `REFUNDED` (webhook `payment.refunded`).
- If the bank rejects the transfer, or an operator marks it as not paid, the payment is `HELD` again. The webhook is
  `payment.refund_returned`, with a [reason](#why-a-payout-or-refund-came-back). After a rejection you may release the
  payment, or ask for a refund again with a **new** key.
- A bank that keeps rejecting, for example a closed account, leaves the payment `HELD`. This is a declared limit.
- A release and a refund sent together: only one wins. The other is refused.

### Expiry and late or wrong transfers

- With no matching credit, the payment becomes `EXPIRED`. Webhook: `payment.expired`.
- The expiry scheduler acts 15 minutes after the expiry time, so a late bank notification can still arrive.
- `EXPIRED` is final. Create a new payment for a new attempt.
- A transfer with the wrong amount, to an expired payment or to an unknown virtual account is held by Atlas as
  unmatched. **No webhook tells you.** An operator deals with it, for example by returning it to the sender.

### A declined payout

- If the available balance does not cover the payout, it is created `DECLINED` with the reason `INSUFFICIENT_FUNDS`.
  The answer is not an error. Webhook: `payout.declined`.
- A declined payout stays declined, even if money arrives later. Send a new payout with a new key.
- A payout for a seller with no destination is refused with `NO_PAYOUT_DESTINATION`. Nothing is created.

### An unknown outcome

Sometimes Atlas cannot tell whether the bank acted. A bank timeout is neither a success nor a failure.

- The payout shows `UNKNOWN`. **No webhook says so.** Read `GET /v1/payouts/{id}`.
- The money is safe: it has left the available balance. Atlas keeps asking the bank, and the payout can go to
  `SUBMITTED`, back to `RESERVED`, or to `SETTLED` or `RETURNED`.
- If there is still no end 24 hours after the money was reserved, a person at Atlas is shown it. An operator can mark
  it as not paid, but only after stating that the bank confirmed it. It becomes `RETURNED`.
- **Never send a second payout to "fix" an unknown one.** The seller could be paid twice.
- A refund can have an unknown outcome too. The payment stays `REFUNDING` until the refund ends. Read the refund's state
  from the payment.

### Why a payout or refund came back

`payout.returned` and `payment.refund_returned` carry a `reason`. A read of the payout or the payment shows the same
reason, so a missed webhook does not lose it.

| `reason` | Meaning | What to do |
|---|---|---|
| `REJECTED_BY_BANK` | The bank rejected the transfer. | Fix the cause, then send a new instruction with a new key. |
| `MARKED_NOT_PAID` | An operator closed it, stating that the bank confirmed it was not paid. | **Do not simply pay again.** Ask the operator first. |
| `SETTLE_REVERSED` | It was settled, but no statement shows the payment. | Treat the earlier success as undone. |

Why `MARKED_NOT_PAID` needs care:

- The mark rests on what a person was told, outside the API. It can be wrong, or a send still in flight can be accepted.
- If the bank did pay, and you send a new payout or refund, **the same person is paid twice.** Atlas's own retries
  cannot cause that. A wrong mark can.
- If the bank did pay, a later statement leads to a late settle. If any of the returned money has been spent by then
  (for a refund: the payment was released or refunded again), Atlas cannot record it and the whole amount is a
  shortfall.

### Corrections you must accept

The bank's daily statement is the final judge. It can change an outcome Atlas already told you, once in each direction.

| You were told | You can then be told | Why | What it means |
|---|---|---|---|
| `payout.returned` | `payout.settled` | Late settle | The bank did pay. The money leaves the available balance. |
| `payout.settled` | `payout.returned` | Settle reversal | No statement shows the payment. The money is available again. |
| `payment.refund_returned` | `payment.refunded` | Late settle | The bank did pay the refund. The payment is `REFUNDED`. |
| `payment.refunded` | `payment.refund_returned` | Settle reversal | The refund did not go out. The payment is `HELD` again. |

- Each sequence happens at most once per payout or refund. Make every handler reversible.
- `payment.hold_reversed` is also a correction: the payment returns from `HELD` to `AWAITING_PAYMENT`, because the
  statement does not show the pay-in. Do not treat the order as paid. The payment can be held again or expire.

### A suspended marketplace

An operator can suspend a marketplace, with a written reason.

- Every command from your API keys and your console is refused with `MARKETPLACE_SUSPENDED`. Reads still work.
- Money already moving is not stopped. Bank credits are still recorded and held. Reserved payouts and refunds run to
  their end. Webhooks still arrive.
- It takes effect within 60 seconds.
- No webhook announces a suspension or a resumption.

## 6. Webhooks

A webhook is a signed `POST` from Atlas to your endpoint. An endpoint subscribes to a list of event types
([webhook rules](04-system-design.md#webhook-rules)). A delivery is one event to be sent to one endpoint.

| Route | Who can call it |
|---|---|
| `GET /v1/webhook-endpoints`, `GET /v1/webhook-deliveries` | API key, or console |
| `POST /v1/webhook-deliveries/{id}/replay` | API key, or `marketplace_admin` in the console |
| `POST /v1/webhook-endpoints` (returns the endpoint's secret, once) | `marketplace_admin` in the console, with step-up |
| `DELETE /v1/webhook-endpoints/{id}` | `marketplace_admin` in the console, with step-up |
| `POST /v1/webhook-endpoints/{id}/rotate-secret` | `marketplace_admin` in the console, with step-up |
| `POST /v1/webhook-endpoints/{id}/test` | `marketplace_admin` in the console |

Deleting an endpoint ends its undelivered deliveries as `DEAD`. They cannot be replayed.

### Event types

| Type | Sent when |
|---|---|
| `payment.held` | The buyer's money arrived and is held. |
| `payment.expired` | The payment's expiry passed with no matching credit. |
| `payment.hold_reversed` | A pay-in was reversed after a statement. The payment is `AWAITING_PAYMENT` again. |
| `payment.released` | The payment was released to the seller. |
| `payment.refund_started` | A refund's money was reserved. |
| `payment.refunded` | The bank paid the refund. |
| `payment.refund_returned` | The refund did not go out. The payment is `HELD` again. |
| `payout.declined` | The seller's available balance did not cover the payout. |
| `payout.settled` | The bank paid the payout. |
| `payout.returned` | The payout did not go out. The money is back in the seller's available balance. |
| `seller.payout_destination_changed` | A seller's bank account was set or changed. |
| `webhook.test` | A test event was asked for. |

The body has four members: `id` (the event id), `type`, `created_at` and `data`. `payout.returned` and
`payment.refund_returned` have a fifth, `reason`, next to `data`.

`data` is the resource as a `GET` would have returned it when the event was made. For `webhook.test` it holds only the
endpoint id. `created_at` is RFC 3339 in UTC.

### Verifying the signature

The request carries `Atlas-Event-Id` and `Atlas-Signature`. The signed string is the one of
[section 2](#2-signing-a-request), with the event id in the idempotency slot.

1. Read the raw bytes of the body, before any parsing.
2. Read `t` and every `v1=` value from `Atlas-Signature`. Refuse the request if `t` is more than five minutes old.
3. Build `{t}.POST.{path with query of your URL}.{Atlas-Event-Id}.{SHA-256 of the body, hex}`.
4. Compute the HMAC-SHA256 with the **endpoint's** secret, not your API secret.
5. Compare it with each `v1=` value, in constant time. Accept if any one matches. Reject the request otherwise.
6. Check that `Atlas-Event-Id` equals `id` in the body.

Sign over the path Atlas sent, even if a proxy of yours rewrites it. Each attempt has a fresh `t`.

These values are examples. The `data` shown is cut down, and the contract will fix its full shape.

```text
secret:        atlas-example-webhook-secret-not-real
request:       POST /atlas/webhooks
Atlas-Event-Id: evt_example
body:          {"id":"evt_example","type":"payment.held","created_at":"2027-01-15T08:00:00Z","data":{"amount":{"amount":10000,"currency":"SGD"},"state":"HELD"}}
body SHA-256:  4097ab3a2a24d2d8e5573b1eae2445509985bb18c1ebabea51147d249211e02c
signed string: 1800000000.POST./atlas/webhooks.evt_example.4097ab3a2a24d2d8e5573b1eae2445509985bb18c1ebabea51147d249211e02c
header:        Atlas-Signature: t=1800000000,v1=5a571e47cacc591977e55eb874562642b87fc6d36c6e6cbabfec30847cd5be32
```

The POST also carries `traceparent` (the W3C header that names a trace). The signature does not cover it.

### Handling an event

- **Answer 2xx fast, and do the work afterwards.** An attempt times out after ten seconds. Store the event first.
- **Drop repeats.** Treat the event id as an idempotency key. The same event can arrive twice. Keep the ids at least 30
  days, the period in which a replay is possible.
- **Order is not guaranteed.** Act on the state in `data`, not on the order of arrival. `data` is a snapshot, so an old
  event carries an old state. When two events disagree, read the resource by id.

### Retries and replay

- There are seven attempts. The waits between them are 1 minute, 5 minutes, 30 minutes, 2 hours, 6 hours and 12 hours,
  each with jitter (a small random delay). The last is about 21 hours after the first.
- After the last failed attempt the delivery is `DEAD`.
- Atlas limits concurrent sends per endpoint and stops for a while after repeated failures (a circuit breaker).
- Only a `DEAD` delivery can be replayed. A replay sends the same stored body.
- Events and deliveries are kept 30 days. A replay after that answers `NOT_FOUND`: the event is gone.

### Rotating the secret and testing

- For 24 hours after a rotation, Atlas signs with both secrets: `t=...,v1=...,v1=...`. Accept either. Move your endpoint
  to the new secret within that time.
- At most two secrets are valid. A second rotation inside 24 hours drops the oldest at once.
- The test route sends a signed `webhook.test` event to that endpoint only, whatever it subscribes to. It is not
  retried. Its delivery ends `DELIVERED` or `DEAD`.

### Which URLs are accepted

- `https` only, and every address the name resolves to must be public unicast. Loopback, private, link-local,
  unspecified, multicast and IPv6 unique-local addresses are refused, also in IPv4-mapped form.
- The check runs at registration and again at each attempt. Atlas does not follow redirects.
- In the local and CI environments only, an allow-list of host names lets the demo receiver through.

## 7. Errors

Errors use RFC 9457 problem details, a standard JSON shape for HTTP errors, sent as `application/problem+json`. Atlas
adds `code` and `trace_id`.

```json
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "The idempotency key was used for a different request.",
  "instance": "/v1/payments",
  "code": "IDEMPOTENCY_CONFLICT",
  "trace_id": "0123456789abcdef0123456789abcdef"
}
```

`type` is `about:blank`, `title` is the status phrase and `detail` is a sentence for a person. `VALIDATION_FAILED` adds
`errors`: a list of `field` and `problem`. `code` is stable: **branch on `code`, never on the text.**

| Code | Status | What to do |
|---|---|---|
| `VALIDATION_FAILED` | 400 | Fix the request, such as a field, the key's characters, the expiry or a webhook URL. See `errors`. |
| `IDEMPOTENCY_KEY_REQUIRED` | 400 | Add `Idempotency-Key`. |
| `INVALID_SIGNATURE` | 401 | Check the signed string, the secret, the key id, whether the key was revoked, and your clock. |
| `INVALID_TOKEN` | 401 | Console only. Sign in again. |
| `SECOND_FACTOR_REQUIRED` | 401 | Console only. Sign in again with the second factor. |
| `STEP_UP_REQUIRED` | 401 | Console only. Sign in again. The console asks you to confirm, then sends the action with the same key. |
| `FORBIDDEN` | 403 | The role or credential does not allow the route. An API key cannot call a console-only route. |
| `MARKETPLACE_SUSPENDED` | 403 | Stop sending commands. Contact the operator. |
| `NOT_FOUND` | 404 | Check the id. A resource of another marketplace gets the same answer. So does a replay after 30 days. |
| `IDEMPOTENCY_CONFLICT` | 409 | A bug on your side: one key, two different requests. Do not retry. Check what the first one did. |
| `REQUEST_IN_PROGRESS` | 409 | Wait `Retry-After`, then repeat with the same key. |
| `RESOURCE_BUSY` | 409 | Another command is working on the resource. Wait `Retry-After`, read it, then decide. |
| `INVALID_STATE` | 409 | The state does not allow the command, such as unbinding your last admin. Read the resource. |
| `SUBJECT_ALREADY_BOUND` | 409 | Console only. That person is already bound, to you or another marketplace. |
| `KEY_LIMIT_REACHED` | 409 | Revoke a key before creating one. |
| `PAYLOAD_TOO_LARGE` | 413 | Send a body of at most 64 KB. |
| `INSUFFICIENT_FUNDS` | 422 | A release was refused and the payment stays `HELD`. Ask again later, or contact the operator. |
| `NO_PAYOUT_DESTINATION` | 422 | Set the seller's payout destination, then ask for the payout. |
| `RATE_LIMITED` | 429 | Wait `Retry-After`, then repeat with the same key. |
| `INTERNAL` | 500 | A defect in Atlas. Contact the operator with the trace id. The key stays free. |
| `OVERLOADED` | 503 | Wait `Retry-After`, then repeat with the same key. |
| `UNAVAILABLE` | 503 | Wait `Retry-After`, then repeat with the same key. |
| `IDENTITY_PROVIDER_UNAVAILABLE` | 503 | Console only. Try again later. Signed API calls are not affected. |
| `DEADLINE_EXCEEDED` | 504 | The command may or may not have run. Repeat with the same key. |

When each code is returned: [error codes](04-system-design.md#error-codes). The two second-factor and step-up codes also
carry a header for the console ([sign-in](04-system-design.md#console-sign-in-step-up-and-sessions)).

## 8. Limits

The numbers are defaults chosen for the demo. None is measured ([limits](04-system-design.md#limits)).

| Limit | Value |
|---|---|
| Signed API, per marketplace | 100 requests a second by default, counted in one-second windows. The same for every marketplace in version 1. |
| Console, per user | 20 requests a second. |
| Request body | 64 KB. |
| `Idempotency-Key` | 1 to 64 characters from letters, digits, `-` and `_`. |
| Payment expiry | 15 minutes to 7 days from creation. 24 hours by default. |
| Request deadline | 3 seconds. |
| List page | 20 by default, 100 at most. |
| API keys | Five active per marketplace. |
| Signature window | Five minutes either side of Atlas's clock. |
| Idempotency record | 24 hours at the edge, for 2xx answers only. A command that creates a row keeps its key for as long as the row lives. Any other command keeps it 90 days. |

- Over a rate limit the answer is 429 `RATE_LIMITED` with `Retry-After`, in seconds.
- Set your own client timeout longer than the 3-second deadline. If you give up first, you lose the answer.

## 9. Testing your integration

The bank and the buyer are simulated. The simulator routes are under `/dev/v1`, on the operator host, in the `local`
and `ci` environments only. They need an operator with `ops_admin`, so your API key cannot call them
([development routes](04-system-design.md#development-routes)). They need no step-up, reason or idempotency key.

| Route | What it does |
|---|---|
| `POST /dev/v1/simulator/transfers` | A buyer's transfer: an amount, a virtual account and a sender account. |
| `PUT /dev/v1/simulator/faults` | Sets the faults the bank injects from now on: duplicate notifications, delays, reordering, a timeout after acting, a rejection, an "in progress" answer, a 429. |
| `GET /dev/v1/simulator/faults` | Reads the faults in force. |
| `POST /dev/v1/simulator/statements` | Produces the statement for a date. It can be asked to carry an error: a missing line, an extra line, a wrong amount, a repeated line. |

Cases worth trying:

- A transfer of the exact amount, then duplicate notifications: one `payment.held`.
- A transfer of the wrong amount: the payment stays `AWAITING_PAYMENT`.
- A rejection on a payout and on a refund: `payout.returned` and `payment.refund_returned`.
- A timeout after acting on a payout: your code reads the payout and sends no second one.
- The same request twice with one key, then a different body with that key: `IDEMPOTENCY_CONFLICT`.
- Your endpoint answering an error until a delivery is `DEAD`, then a replay.
- A secret rotation, the same webhook twice and two webhooks in the wrong order.

The [corrections](#corrections-you-must-accept) start from a statement. An `ops_agent` resolves the break (a difference
between statement and ledger) before the event is sent.

## 10. Before you go live

- [ ] API secrets and webhook secrets are stored on the server only, and are in no code repository or log.
- [ ] You know who holds each API key, and how it is revoked when that person leaves.
- [ ] Someone reviews the access log.
- [ ] Your server clocks are in sync with a time service.
- [ ] You sign the exact bytes you send.
- [ ] Every command has an `Idempotency-Key` that is stored before the request is sent.
- [ ] A timeout or `DEADLINE_EXCEEDED` is retried with the same key, and `Retry-After` is honoured.
- [ ] Your code branches on `code`, not on error text.
- [ ] Webhook signatures are verified, two `v1=` values are accepted, and an old `t` is refused.
- [ ] Repeated events are dropped by event id, and out-of-order events do no harm.
- [ ] Your endpoint answers 2xx within ten seconds and works afterwards.
- [ ] All four correction sequences and `payment.hold_reversed` are handled.
- [ ] Neither an `UNKNOWN` payout nor a `MARKED_NOT_PAID` return is ever paid again automatically.
- [ ] Someone watches for `DEAD` deliveries and replays them within 30 days.
- [ ] You log `X-Trace-Id` for every call.

## 11. When you need help

- Every response carries an `X-Trace-Id` header. An error body carries the same id as `trace_id`.
- Quote it to the operator. For a webhook, quote the event id from `Atlas-Event-Id`. Never send a secret.
