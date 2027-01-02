# Threat model

> Status: design. Nothing described here is built yet.

What can go wrong on purpose, what will stop it, and what version 1 leaves open. "To be verified in" names the
[roadmap](07-roadmap.md) milestones in which the control is to be verified.

## 1. What is worth protecting

| Asset | Why it matters |
|---|---|
| The money (ledger integrity) | A wrong balance is money created, lost or paid twice. |
| Payout destinations and senders' bank accounts | Personal data, and where money is sent. |
| API signing secrets and webhook secrets | They let someone act as a marketplace, or as Atlas. |
| The bank's secrets and the services' signing keys | With them someone can pose as the bank or as a service. |
| Each marketplace's data | No marketplace may see or move another's: promise I8 ([the promises](00-problem.md#the-promises)). |
| Bank credentials | They control calls to the bank. |
| The audit trail | It shows who did what. |

## 2. Trust boundaries

A trust boundary is a line that data crosses from a less trusted place to a more trusted one.

```mermaid
flowchart TB
    MKT["Marketplaces and console users<br/>on the internet"]
    BANK["Bank"]
    EDGE["edge-api"]
    INT["Internal services"]
    DB["Databases"]
    CLOUD["Cloud services"]
    BUILD["Build pipeline"]
    REG["Image registry"]

    MKT -->|"boundary 1: internet to edge-api"| EDGE
    BANK -->|"boundary 2: bank to edge-api"| EDGE
    EDGE -->|"boundary 3: edge to internal"| INT
    INT -->|"boundary 4: services to databases"| DB
    INT -->|"boundary 5: services to cloud"| CLOUD
    BUILD -->|"boundary 6: pipeline to registry"| REG
```

`edge-api` also has its own database and cloud services. Boundaries 4 and 5 apply to it too.

The statement file crosses from the bank to Atlas through object storage. Threat 20 covers it.

## 3. Threats

Where "review only" appears, no test in this project can show that part of the control.

| # | Threat | Kind | Control | How it will be tested | To be verified in (milestone) |
|---|---|---|---|---|---|
| 1 | A forged bank credit notification creates money. | Spoofing | HMAC signature (a keyed hash) over the call, with the bank's message id and a five-minute window. Reconciliation opens `MISSING_AT_BANK` for a credit that is on no statement. That detects a forgery after a day or more; it does not prevent it. | Tests: bad signature refused; a credit with no statement line opens a break | 3, 4 |
| 2 | A captured marketplace request is replayed. | Spoofing | Five-minute window. The signature covers the method, path with query, `Idempotency-Key` and a hash of the body. The key's alphabet has no dot, so the signed string reads one way only. A replay has no second effect. | Test: replayed, altered and malformed-key requests | 3 |
| 3 | A signing secret leaks from storage. | Information disclosure | API secrets encrypted with KMS (the cloud key service), shown once, never sent in a request. A key is rotated by creating a second and revoking the first; a revocation takes effect within 60 seconds. For 24 hours after a webhook rotation both secrets sign. An operator's own session can never create or read a secret. The takeover path is threat 26. | Tests: revoke and rotate; no operator route returns a secret. Key policy: review only | 3, 4 |
| 4 | One marketplace reads or moves another's money by guessing identifiers. | Elevation of privilege | Tenant taken only from the credential. Row-level security in `ledger` and `payments` under a tenant role that fails closed. `ledger` refuses an entry on another marketplace's account. `edge` and `webhooks` filter every query. | Cross-tenant test per endpoint; row-level security test | 2, 3, 6 |
| 5 | Two racing requests pay out the same money twice. | Tampering | Reservation in the ledger under row locks: promise I3 ([the promises](00-problem.md#the-promises)). Idempotency keys. | Concurrency test; invariant checker | 2, 3 |
| 6 | An attacker with marketplace credentials swaps a seller's payout destination. | Tampering | The change is written to the audit trail with its caller, and announced by the `seller.payout_destination_changed` webhook. An API key cannot change webhook endpoints, so the key that made the change cannot silence the announcement. No waiting time in version 1. | Tests: audit record and event; a key is refused on endpoint changes | 3, 4 |
| 7 | A webhook endpoint URL points into Atlas's own network (server-side request forgery). | Information disclosure | Only `https`. Every address the name resolves to must be public unicast. The dispatcher resolves once per attempt and connects to the address it checked. No redirects. The response is read up to 64 KB and ignored. Egress limited by network policy on Kubernetes. | Tests with private and changing addresses; a refused connection under network policy | 4, 6 |
| 8 | Someone forges a webhook to a marketplace. | Spoofing | The same signature scheme as requests, with the event id in the key's place. One secret per endpoint, in Secrets Manager. Rotation. | Test: a sample receiver accepts true and refuses forged webhooks | 4 |
| 9 | An operator misuses a correction. | Tampering | Fixed recipes only: assign, return, offset, reverse, write-off, mark as not paid. All go through `payments`; `recon` cannot post. Each reversal and write-off carries the net it expects. Each needs a reason, `ops_agent` and step-up. Actor and reason are recorded. Mark as not paid needs the operator to state that the bank confirmed it. Suspense alerts. No second approval. | Tests: each recipe, wrong role, stale net, `recon` refused a posting; alert check | 3, 4 |
| 10 | The journal is altered in the database. | Tampering | The application roles cannot update or delete journal rows. Migrations run under a separate role. The invariant checker recomputes balances from postings. Backups with a restore drill. | Role tests; invariant checker; restore drill | 2, 5 |
| 11 | Sensitive data leaks into logs, traces, events or webhooks. | Information disclosure | The rules in [the sensitive data table](#sensitive-data). Request and response bodies are never logged. Logs have an allow-list of fields. | Scan of logs, spans, topics and webhook payloads for account-number patterns | 3, 4, 5 |
| 12 | Sensitive data is read from a stolen database copy. | Information disclosure | Envelope encryption of account numbers and API secrets with KMS (a data key per value, itself encrypted by KMS). Only the last four digits of an account number in clear. | Test: stored rows hold no clear value. Key policy: review only | 3, 4 |
| 13 | A secret is committed to the public repository or exposed in CI. | Information disclosure | Secret scanning with push protection. Environment files ignored. Secrets kept in CI's secret store. Pull requests from forks get no secrets. No workflow checks out pull-request code under `pull_request_target`. No credential for a real cloud is needed. The LocalStack token is kept as a CI secret. | Secret scan; workflow settings are review only | 1 |
| 14 | A dependency or build step is compromised. | Tampering | Automated dependency updates and review. Workflow actions pinned by commit. Software bill of materials. Build provenance attestations. Small base images. | Dependency scan; the rest is review only | 1, 6 |
| 15 | The edge is flooded. | Denial of service | Rate limits per marketplace. Body size limits. Timeouts. Bounded pools and queues. Kafka absorbs bursts. | Load test; over-limit and oversize requests refused | 3, 5 |
| 16 | A poison message (one that always fails) blocks a partition. | Denial of service | A permanent error is tried five times, then the message goes to the dead-letter topic with an alert. After the fix, a redrive (publishing dead letters to their topic again) is run. A dependency error is retried and does not dead-letter. SQS has the same limit and a dead-letter queue. | Test: a poison message dead-letters; redrive | 3, 4 |
| 17 | A compromised or rogue internal caller impersonates another service. | Spoofing | Tokens signed with one key pair per calling service. Each receiver checks signature, issuer, audience, expiry and [an allow-list](03-architecture.md#32-synchronous-calls). `ledger` and `webhook-dispatcher` hold no signing key. Secret policies (not enforced here: see below). Network policy. Mutual TLS as a stretch goal. | Tests: wrong key, audience or caller refused. Secret isolation: review only | 3, 6 |
| 18 | A console session is stolen or a script is injected. | Spoofing | PKCE sign-in. Access tokens live 5 minutes, in memory. Step-up is a 5-minute window, not an approval per command. Two clients with separate audiences. [Browser rules](adr/0018-console-as-a-react-single-page-app.md). A pending command is tied to its user. The operator host is a routing rule, not a restriction, in `kind`. | Browser tests: step-up, crossed audiences, security headers | 3, 6 |
| 19 | A marketplace denies having asked for a payout. | Repudiation | The audit trail holds key id, idempotency key and request hash; the service can only add to it and read it. A shared-secret signature shows that the sender held the secret, which includes Atlas. It cannot prove to a third party who sent the request. | Test: each command leaves an audit record. Proof to a third party: none | 3 |
| 20 | A statement file is altered or replayed. | Tampering | A signed last line (HMAC over the whole file with the bank's statement secret). One statement per bank account and date. Opening balance plus lines equals closing balance, and the opening balance equals the previous closing balance. | Tests: altered, cut and repeated files. Bucket policy: review only | 4 |
| 21 | A console user's password is stolen (phishing or reuse). | Spoofing | A second factor on every sign-in. Lockout after repeated failures at the identity provider. Alerts on failed operator sign-ins and on a factor added to an operator. | Tests against Keycloak itself: password alone gets no accepted token; lockout | 3, 6 |
| 22 | An operator uses a marketplace's API secret. | Elevation of privilege | An operator's own session can never create or read a secret. An operator can only revoke a key or delete an endpoint. An `ops_admin` can still get a key by taking over the marketplace (threat 26). | Test: operator tokens are refused on key creation | 3 |
| 23 | A marketplace's API key leaks. | Spoofing | The secret is never sent. Each key can be revoked and shows when it was last used. Keys, staff and endpoint changes need a person. `seller.payout_destination_changed` is sent. Rate limits. Until revoked, the key can move that marketplace's money. | Tests: revoke; a key is refused on console-only routes | 3, 4 |
| 24 | The identity provider's administration is compromised. | Elevation of privilege | Its admin console is not exposed outside the cluster. The realm comes from a reviewed file. Alerts on role grants and factor resets. Whoever controls it controls the console. | Test: admin path refused from outside; alert check. Realm: review only | 3, 6 |
| 25 | A stolen password is used to enrol the attacker's own second factor, or recovery is abused. | Spoofing | Enrolment needs an existing factor or an administrator. Alert on a factor added to an operator. A user with no factor cannot reach the console. | Test against Keycloak: password alone cannot enrol; alert check | 3 |
| 26 | An `ops_admin` takes over a marketplace. | Elevation of privilege | An operator binds only when a marketplace has no admin, so the takeover is: unbind its admins, bind an account they control, create a key. Each step is audited. Unbinding the last admin raises an alert. Not prevented. | Tests: binding rules and alerts. The takeover itself is accepted | 3 |
| 27 | Someone who should not reads the observability tools. | Information disclosure | Grafana signs in through the identity provider and needs an operator role. Prometheus, Loki and Tempo are not exposed outside the cluster or the Compose network. Logs hold ids, not personal data, except sign-in events. | Test: Grafana refuses a non-operator; the other tools are unreachable from outside | 3, 6 |
| 28 | A captured internal token is used to send other requests. | Spoofing | The token is not bound to its request, so it works for about 65 seconds (its lifetime and the leeway). The short lifetime and [the allow-list](03-architecture.md#32-synchronous-calls) limit it. Network policy (milestone 6). Mutual TLS between services as a stretch goal. | Tests: an expired token and a caller outside the allow-list are refused; a connection that the network policy does not allow | 2, 6 |

On threat 20: in a real deployment only the bank's role may write to the bucket. That rule cannot be tested here,
because LocalStack's free plan does not enforce IAM (access) policies (licensing page, read 2026-12-31). The signed
last line is the control that will be tested.

On threat 17: each private key and secret is meant to be readable only by the services that use it. The
[table of who may use which secret](03-architecture.md#46-database-roles) says which. The policies will be written in
Terraform and checked by the policy scan. LocalStack's free plan does not enforce them. So in every environment of this
project a compromised service could read another's secret. The isolation is designed and reviewed, not demonstrated.

On threat 26: a real deployment would require a second operator.

### Sensitive data

| Data | Stored in | Protection | Must never appear in |
|---|---|---|---|
| Payout destination account number | `payments`: `payout_destinations`, `bank_instructions`. `recon`: `statement_lines` (the receiver of a debit). The statement file in S3 | Envelope encryption with KMS. Last four digits in clear. | Logs, traces, events, webhooks, idempotency records, API responses |
| Sender account of a bank credit | `payments`: `bank_credits`, and `bank_instructions` for a refund. `recon`: `statement_lines` | Envelope encryption with KMS. Last four digits in clear. | Logs, traces, events, webhooks, idempotency records, API responses |
| Statement files | S3 | Bucket encryption with KMS | Logs |
| Statement narrative | `recon` | Not shown to marketplaces | Logs, events |
| API signing secrets | `edge`: `api_keys` | Envelope encryption with KMS. Shown once, to the marketplace admin who created the key. | Everywhere else, including idempotency records |
| Webhook secrets, bank secrets, service signing keys | Secrets Manager | Policy: read only by the services that use them (not enforced here: threat 17). A webhook secret is shown once. | Everywhere else, including idempotency records |
| Access log: who changed keys, staff, webhook endpoints and suspensions, and when | `edge`: `audit_log` | Shown to that marketplace's `marketplace_admin` only | Another marketplace's responses. It holds no secret. |
| Pending command during step-up (route, body, `Idempotency-Key`, user's subject) | The browser's session storage, one tab | Sensitive routes only. At most 5 minutes. Dropped at sign-out or if another user returns. | It holds no secret and no token |

API responses carry only the last four digits of an account number.

Creating an API key, registering a webhook endpoint and rotating a secret return a secret once. The stored response of
such a request leaves the secret out. A repeat returns the resource without it. A caller that lost the secret rotates.

## 4. What version 1 does not defend against

These are residual risks: known and accepted for now.

| Risk | What it means |
|---|---|
| No second-operator approval | One operator can move or correct money alone. It is recorded, not prevented. |
| An `ops_admin` can take over a marketplace | Unbind its admins, bind an account they control, create a key. It takes audited commands and raises an alert. A real deployment would require a second operator. |
| A binding typed for the wrong person | That person gets the access. Version 1 has no invitation flow. |
| One person serves one marketplace | A person who works for two needs two accounts. |
| A copied secret outlives its holder's access | After a person is unbound, a key or webhook secret they copied works until an admin revokes or rotates it. |
| A leaked API key | Until it is revoked, it can move that marketplace's money. |
| No waiting time after a payout destination change | A payout can go to a new destination at once. |
| Step-up is a 5-minute window | Inside it, a stolen token or an injected script can run every sensitive command, more than once. |
| A console session can create an API key | The console has no route that moves a marketplace's money. A `marketplace_admin` session can create a key, and a key moves money. |
| No push notice of a new API key | An admin sees it only in the access log or the key list. |
| A script injected into the page | It can use the tokens while the page is open. An access token already issued works after sign-out, up to 5 minutes. |
| A compromised identity provider administration | Whoever controls it controls the console. |
| Isolation of secrets is not demonstrated | LocalStack's free plan enforces no access policy. A compromised service could read another's secret. |
| A suspension does not stop money already reserved | Payouts and refunds already reserved still go to the bank. |
| A one-time code can be phished in real time | An attacker who relays the password and the code gets a session. A real deployment should require passkeys for operators. |
| No emergency ("break-glass") operator account | If operators cannot sign in, no correction can be made through Atlas until they can. |
| The identity provider runs once | If it is down, nobody can sign in to the console. The signed API is not affected. |
| A shortfall is not covered | If Atlas owes more than the bank holds, version 1 does not cover it with the platform's own money. It stays visible in the reconciliation figures and alerts. |
| A surplus left by a write-off | Version 1 does not pass it on to its owner. It stays named in suspense. |
| A refund the bank keeps rejecting | For example, the sender's account is closed. The payment stays `HELD`, or the credit stays in suspense. |
| A wrong "mark as not paid": paid twice | If the bank did pay, and the marketplace sends a new payout or refund after the mark, the same person is paid twice. Atlas's own retries cannot cause that; a wrong mark can. |
| A wrong "mark as not paid": shortfall | If the seller has spent any part of the returned money, the ledger refuses the late settle and the whole amount is a shortfall. For a refund, "spent" means the payment was released or refunded again. |
| A repeat of an old command | A command-log row (the stored result of a command) is kept 90 days. A repeat after that is a new command. |
| A lost bank notification | The bank repeats a notification until it is acknowledged. If it is still lost past the 15-minute delay after expiry, the buyer's money is returned even though they paid in time. |
| No mutual TLS until milestone 6 | Internal traffic is not mutually authenticated at the transport level. It stays a stretch goal. |
| The bank is simulated | It cannot prove resistance to the quirks of a real bank. |
| No screening of sellers | Atlas does not check who a seller is. |
| One region and one cluster | Recovery from the loss of the whole cluster is a restore from backup. |
| The reference topology runs on one machine | The loss of a machine, a zone or a region is not shown. Locally and in `ci` there is one database server and no standby. |
