# bank-sim

The simulated bank. It plays the buyer and the bank: you ask it for a transfer, and it reports the credit to Atlas until
Atlas acknowledges it. It is a test double, not part of Atlas.

> The route `POST /bank/v1/credit-notifications` is not served yet. Until it is, every notification gets 404 and is
> sent again.

## Run

`make up` starts it in the `core` profile. Its API is on <http://127.0.0.1:8083> (`ATLAS_BANK_SIM_PORT`). It has no
authentication, so the port is published on this machine only.

## Make a transfer

```sh
curl -i http://127.0.0.1:8083/transfers -H 'Content-Type: application/json' -d '{
  "virtual_account": "9900000000000010",
  "amount": {"amount": 10000, "currency": "SGD"},
  "sender_account": "1234567890"
}'
```

The answer is 201 with `bank_reference` and `message_id`.

| Field | Rule |
|---|---|
| `virtual_account` | 16 digits, prefix `9900`, Luhn check digit. Any well-formed number is accepted. |
| `amount` | Minor units above zero, `SGD` |
| `sender_account` | 1 to 34 digits |
| `bank_reference` | Optional. 1 to 64 letters, digits and `-`. Generated when absent. |
| `value_at` | Optional, RFC 3339. Now when absent. |
| `test_only_repeat_reference` | Optional, for tests only. See below. |

- A repeat with the same `bank_reference` and the same body returns the same transfer and sends nothing new.
- The same reference with another body gets 409 `REFERENCE_CONFLICT`.
- Without a `bank_reference`, every request is a new transfer.

**A contradicting notification.** A correct bank never reports one reference with two amounts. To test that Atlas
bears it, send a second request with a known `bank_reference`, another body and `"test_only_repeat_reference": true`.
Each such request sends one more notification. The reference still stands for the first transfer.

## Faults

```sh
curl -X PUT http://127.0.0.1:8083/faults -d '{"duplicate": true, "delay_seconds": 5, "reverse_order": false}'
curl http://127.0.0.1:8083/faults
curl -X PUT http://127.0.0.1:8083/faults -d '{}'
```

`PUT` replaces all faults: a fault that is not named is off. Faults are kept on disk. A fault applies to notifications
created while it is on.

| Fault | Meaning |
|---|---|
| `duplicate` | Each transfer makes two notifications: two message ids, one bank reference, the same body. |
| `delay_seconds` | The first attempt waits this long after the transfer. At most 3600. Clearing the fault does not shorten it. |
| `reverse_order` | Notifications are held while it is on. Turning it off releases them newest first, behind those already queued. A delay still applies. |

## How it sends

- The body is the contract's `CreditNotification`. The bytes are the same on every attempt.
- `Atlas-Signature: t=<unix time>,v1=<hex>` with a fresh `t` on every attempt, and `Bank-Message-Id`. The signed string
  is in [the public API](../../docs/04-system-design.md#1-public-api), with the message id in the idempotency slot.
- Only a 2xx ends it. Any other answer, a redirect or no answer within 5 seconds means another attempt.
- The wait is 1 second, doubling to 60 seconds, without jitter. There is no last attempt.
- First attempts are made one at a time, in the order of creation. Repeated attempts run beside them, four at once.
- Pending notifications and their waits survive a restart.
- A failed attempt is logged while the wait still grows: seven lines for one notification, then none.
- The sender's account and the secret are never logged.
- Each attempt is a span and a trace of its own, and carries `traceparent`. Atlas starts its own trace and links to it.
- Counters: `bank_sim.notifications.sent`, `.acknowledged`, `.retried`.

## Configuration

| Variable | Meaning |
|---|---|
| `ATLAS_PROFILE` | `local`, `ci` or `kind` |
| `BANK_SIM_ATLAS_URL` | Where notifications go |
| `BANK_SIM_SIGNING_SECRET` | The secret shared with Atlas. The development value is refused outside `local` and `ci`. |
| `BANK_SIM_HTTP_ADDR` | Default `:8080` |
| `BANK_SIM_DB_PATH` | Default `/data/bank-sim.db` |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | Empty: nothing is exported |

`/livez` says that the process runs. `/readyz` says that the database opens and the worker runs.

## Storage

[bbolt](https://github.com/etcd-io/bbolt): one file, written in transactions. It is pure Go, so the binary builds
without cgo for a distroless image, and the bank needs a queue and two lookups, not queries.

## Not built

- Transfers out, their faults and statements. They arrive with later milestones.
- The `/dev/v1/simulator` routes of `edge-api` that forward to this API.

## Test

`go test ./...` in this folder. The tests run a fake Atlas in the process and move their own clock.
