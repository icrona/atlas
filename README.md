# Atlas

Atlas is a wallet and payout platform for marketplaces, with a double-entry ledger at its core.

**Status: design approved. Milestone 1 is being built. A first slice runs.**

It is a demonstration system. It will move no real money and will talk to a simulated bank.

**Four things to read**

1. Exactly once with a bank that times out: [how one instruction takes effect once](docs/04-system-design.md#2-exactly-once)
   and [a payout with an unknown outcome](docs/04-system-design.md#s6-payout-with-an-unknown-outcome).
2. [The journal entry recipes](docs/02-domain-model.md#7-journal-entry-recipes): the ledger entry for each business
   event.
3. [Reconciliation](docs/04-system-design.md#8-reconciliation-and-webhook-rules) and
   [the hot account](docs/04-system-design.md#3-how-an-entry-is-posted), the one ledger account that every movement
   through the bank touches.
4. [Running as a distributed system](docs/03-architecture.md#7-running-as-a-distributed-system): several instances of
   every service, and staying correct when one is lost.

```mermaid
flowchart LR
    MKT["Marketplace backend"]
    USERS["Console users<br/>marketplace staff and operators"]
    ATLAS["Atlas<br/>wallet and payout platform"]
    BANK["Bank<br/>simulated"]

    MKT -->|"API calls"| ATLAS
    ATLAS -->|"webhooks"| MKT
    USERS -->|"console"| ATLAS
    ATLAS -->|"transfers and enquiries"| BANK
    BANK -->|"notifications, statement file"| ATLAS
```

The full design starts at [`docs/README.md`](docs/README.md).
If you develop for a marketplace, start with the [integration guide](docs/integration-guide.md).

## Run what exists

Today a console page, two services, PostgreSQL and a telemetry stack run: the page shows a balance that `edge-api`
(Go) reads from `ledger` (Java) over gRPC. You need Docker with the Compose plugin, `make` and `curl`. `make smoke` and
`make trace-check` also need Python 3. `make e2e` needs Node and [a browser download](e2e/README.md).

```sh
make up      # build, start and wait until healthy; the first build takes several minutes
curl -i http://127.0.0.1:8080/dev/v1/accounts/00000000-0000-7000-8000-000000000001/balance
make smoke   # check the running stack
make trace-check  # check that one request is one trace
make e2e     # open the console in a browser and check the balance
make down    # remove the containers and their data
```

The console is at <http://127.0.0.1:8090>. It shows the balance of the bank safeguarding account, `0.00 SGD`, because
no money moves yet. It has no login.

Grafana is at <http://127.0.0.1:3000>, with no login: [how to find a trace](infra/observability/README.md).
`make up-core` starts the stack without the console and telemetry.

The `X-Trace-Id` header is not built yet. More: [the Compose stack](infra/compose/README.md),
[the console](web/README.md).

### The cloud part

Terraform creates the first cloud resources (a bucket, queues, keys, a secret) on LocalStack, a local emulator of AWS.
Nothing else needs it yet, and everything above runs without it. It needs a token of your own:

1. Create a free account at <https://app.localstack.cloud/> and copy your auth token. The free plan is for
   non-commercial use.
2. Put it in a file `.env` at the root of the repository, as `LOCALSTACK_AUTH_TOKEN=<your token>`
   (see [`.env.example`](.env.example)). The file is git-ignored. An exported variable works too.
3. Run `make up`, or `make cloud-up` for the cloud part alone. Then `make spike` checks it.

More: [the Terraform code](infra/terraform/README.md).

## How this project is built

Claude Code, Anthropic's coding agent, writes Atlas under the direction and review of the repository owner. The owner
chooses the problem, makes the design decisions, reviews every change and will operate the result.

- Decisions are recorded as ADRs (architecture decision records) in [`docs/adr/`](docs/adr/).
- Each milestone will be built from a written brief in `docs/handover/`.
- The rules the agent works under are in [`CLAUDE.md`](CLAUDE.md).

## Planned layout

| Path | What it will hold |
|---|---|
| `services/` | Backend services, in Java and Go, one folder per bounded context |
| `sim/` | Simulated external systems, such as the bank |
| `web/` | The React console |
| `contracts/` | protobuf, OpenAPI and event schemas |
| `e2e/` | End-to-end tests |
| `infra/` | Docker Compose, Terraform, Helm charts for Kubernetes and observability configuration |
| `ops/` | The invariant checker, game days (failure drills), runbooks and load tests |
| `docs/` | The design now. Later also milestone briefs, deep dives and postmortems. |

## Licence

[MIT](LICENSE)
