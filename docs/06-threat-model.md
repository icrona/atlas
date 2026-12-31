# Threat model

What can go wrong on purpose, what stops it, and what version 1 leaves open. "Verified in" names the
[roadmap](07-roadmap.md) milestone in which the control is verified.

## 1. What is worth protecting

| Asset | Why it matters |
|---|---|
| The money (ledger integrity) | A wrong balance is money created, lost or paid twice. |
| Payout destinations | Personal data, and where money is sent. |
| API signing secrets and webhook secrets | They let someone act as a marketplace, or as Atlas. |
| Each marketplace's data | No marketplace may see or move another's (I8). |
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

## 3. Threats

| # | Threat | Kind | Control | Verified in |
|---|---|---|---|---|
| 1 | A forged bank credit notification creates money. | Spoofing | HMAC signature (a keyed hash) and timestamp on bank calls. Reconciliation flags any credit that never appears on a statement as `MISSING_AT_BANK`. | M3, M4 |
| 2 | A captured marketplace request is replayed. | Spoofing | Five-minute signature window. The signature covers `Idempotency-Key`, so a replay cannot carry a new key and has no second effect. | M3 |
| 3 | A signing secret leaks from storage. | Information disclosure | Secrets encrypted with KMS (the cloud key service) and shown once. Rotation and revocation. The secret never travels on the wire. | M3, M6 |
| 4 | One marketplace reads or moves another's money by guessing identifiers. | Elevation of privilege | Tenant taken only from the credential. Every query scoped. Row-level security in `ledger` and `payments`. A test per endpoint. | M2, M3, M6 |
| 5 | Two racing requests pay out the same money twice. | Tampering | Reservation in the ledger under row locks (I3). Idempotency keys. | M2, M3 |
| 6 | An attacker with marketplace credentials swaps a seller's payout destination. | Tampering | The change is audited and announced by webhook. No cooling-off period in version 1: see residual risks. | M3 |
| 7 | A webhook endpoint URL points into Atlas's own network (server-side request forgery). | Information disclosure | Private and link-local addresses refused at registration and again at send time. No redirects. Egress limited by network policy on Kubernetes. | M4, M6 |
| 8 | Someone forges a webhook to a marketplace. | Spoofing | Signed payload with timestamp. Per-endpoint secret in Secrets Manager. Rotation. | M4 |
| 9 | An operator misuses adjustments. | Tampering | Every adjustment is a journal entry with the operator's identity and a reason. The journal is append-only. An alert fires when suspense is not zero. Approval by a second operator is not in version 1: see residual risks. | M4 |
| 10 | The journal is altered in the database. | Tampering | The application role cannot update or delete journal rows. Migrations run under a separate role. The invariant checker recomputes balances from postings. Backups with a restore drill. | M2, M5 |
| 11 | Personal data leaks into logs or traces. | Information disclosure | Structured logging with an allow-list of fields. Account numbers masked. A test scans logs for account-number patterns. | M3, M5 |
| 12 | Personal data is read from a stolen database copy. | Information disclosure | Envelope encryption of payout account numbers with KMS (data key per value, itself encrypted by KMS). Only the last four digits in clear. | M3 |
| 13 | A secret is committed to the public repository or exposed in CI. | Information disclosure | Secret scanning with push protection. Environment files ignored. CI secrets. No long-lived cloud credentials exist. | M1 |
| 14 | A dependency or build step is compromised. | Tampering | Automated dependency updates and review. Workflow actions pinned by commit. Software bill of materials. Build provenance attestations. Small base images. | M1, M6 |
| 15 | The edge is flooded. | Denial of service | Rate limits per marketplace. Body size limits. Timeouts. Bounded pools and queues. Kafka absorbs bursts. | M3, M5 |
| 16 | A poison message (one that always fails) blocks a partition. | Denial of service | Bounded retries, then the dead-letter topic and an alert. | M3 |
| 17 | A compromised or rogue internal caller impersonates `edge-api`. | Spoofing | Internal token signed by `edge-api` and verified by every service. Network policy. Mutual TLS as a stretch goal. | M3, M6 |
| 18 | A console session is stolen or a script is injected. | Spoofing | Authorisation-code flow with PKCE (a proof that protects the login code). Tokens kept in memory. Content security policy. No raw HTML rendering. | M6 |
| 19 | A marketplace denies having asked for a payout. | Repudiation | Signed requests recorded with key id, idempotency key and request hash. Append-only audit trail. | M3 |
| 20 | A statement file is altered or replayed. | Tampering | Opening and closing balance proof. Idempotent on object key and checksum. Only the bank's role may write to the bucket. | M4 |

## 4. What version 1 does not defend against

These are residual risks: known and accepted for now.

| Risk | What it means |
|---|---|
| No second-operator approval | One operator can post an adjustment alone. It is recorded, not prevented. |
| No cooling-off after a payout destination change | A payout can go to a new destination at once. |
| No mutual TLS until milestone 6 | Internal traffic is not mutually authenticated at the transport level. It stays a stretch goal. |
| The bank is simulated | It cannot prove resistance to the quirks of a real bank. |
| No screening of sellers | Atlas does not check who a seller is. |
| One region and one database server | Losing either stops the system. |
