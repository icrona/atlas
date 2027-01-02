# Atlas

Atlas is a wallet and payout platform for marketplaces, with a double-entry ledger at its core. It is a demonstration
system: it will move no real money and will talk to a simulated bank.

**Status: design approved. Milestones 1 (walking skeleton) and 2 (ledger core) are built.** The ledger posts journal
entries. Nothing in Atlas posts to it yet: `payments` arrives in milestone 3, so the only callers are the tests and the
load tool.

What works today:

- A console page shows a balance that `edge-api` (Go) reads from `ledger` (Java) over gRPC, with one trace across both
  and the database.
- The [ledger](services/ledger/README.md) opens accounts and posts entries: exactly once for a key, no overdraft, row
  locks in one order. It checks an internal token on every call.
- Scheduled jobs compute the trial balance and make the journal's monthly partitions.
- An [invariant checker](ops/invariant-checker/README.md) recomputes the ledger's promises from its rows.
- A [load tool](ops/loadgen/README.md) posts entries and measures them.
- [Mutation testing](services/ledger/README.md#mutation-testing) of the ledger's domain.

**Where to go**

| If you want | Read |
|---|---|
| To judge the design in five minutes | The four links below |
| To run it | [Prerequisites](#prerequisites), then [Run it](#run-it) |
| To see what is proven, and what is not | The results of [milestone 2](docs/handover/M2-results.md) and [milestone 1](docs/handover/M1-results.md) |
| To see it measured and broken | [The hot account](docs/deep-dives/hot-accounts.md) and [the deadlock game day](docs/postmortems/2027-01-02-reversed-lock-order.md) |
| The whole design | [`docs/README.md`](docs/README.md) |
| To integrate a marketplace with it (designed, not built) | [The integration guide](docs/integration-guide.md) |

**Four things to read** (the design; only the ledger's part of it is built)

1. Exactly once with a bank that times out: [how one instruction takes effect once](docs/04-system-design.md#2-exactly-once)
   and [a payout with an unknown outcome](docs/04-system-design.md#s6-payout-with-an-unknown-outcome).
2. [The journal entry recipes](docs/02-domain-model.md#7-journal-entry-recipes): the ledger entry for each business
   event.
3. [Reconciliation](docs/04-system-design.md#8-reconciliation-and-webhook-rules) and
   [the hot account](docs/04-system-design.md#3-how-an-entry-is-posted), the one ledger account that every movement
   through the bank touches.
4. [Running as a distributed system](docs/03-architecture.md#7-running-as-a-distributed-system): several instances of
   every service, and staying correct when one is lost.

The system as designed:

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

## Prerequisites

To run the stack:

- Docker with the Compose plugin. Give Docker 8 GB of memory and several GB of free disk. It has only been run with
  8 GB and 4 CPUs; idle, the containers use about 1.3 GiB.
- `make`, `git`, `bash` and `curl`.
- A connection to the internet for the first build.

To check it, test it and lint it, also:

| Tool | Version | Needed by |
|---|---|---|
| Python 3 | any recent one | `make smoke`, `make trace-check`, `make lint-docs`, `make lint-env` |
| Node | as in [`versions.env`](versions.env) | `make e2e`, `make test-web`, `make lint-web`, `make lint-e2e` |
| JDK | as in [`versions.env`](versions.env) | `make test-java`, `make lint-java` |
| Go | as in [`versions.env`](versions.env) | `make test-go`, `make lint-go` |

It has been run on an Intel Mac with Docker on Colima. The pull-request workflow runs it on Ubuntu. If Docker is not at
its default socket, see [the Compose stack](infra/compose/README.md#a-docker-that-is-not-at-the-default-socket).

## Run it

```sh
git clone https://github.com/icrona/atlas.git
cd atlas
make up
```

The first build is slow. It took about 16 minutes on an Intel laptop with the base images already downloaded, and a
later start between 40 seconds and 3 minutes. `make up` ends with the addresses and a `curl` line to try. No token and no
`.env` file are needed for it.

| What | Where |
|---|---|
| The console | <http://127.0.0.1:8090>: the balance of the bank safeguarding account, `0.00 SGD`, because no money moves yet |
| The API | <http://127.0.0.1:8080/dev/v1/accounts/00000000-0000-7000-8000-000000000001/balance> |
| Grafana | <http://127.0.0.1:3000>: [how to find the trace of a request](infra/observability/README.md#find-a-trace-in-grafana) |

Neither the console nor Grafana has a login yet. All ports are bound to your machine only.

```sh
make smoke        # check the running stack; stops and restarts the ledger and PostgreSQL
make trace-check  # check that one request is one trace
(cd e2e && npm ci && npx playwright install chromium)   # once: downloads the browser
make e2e          # open the console in a browser and check the balance
make load         # post entries to the ledger for 30 s and print the rate
make invariants   # recompute the ledger's promises from its rows
make down         # remove the containers and their data
```

`make smoke` and `make e2e` expect a zero bank balance, so run them before `make load`, or after
`make down && make up`.

`make up-core` starts the stack without the console and telemetry. `make help` lists every target.

### The cloud part

Terraform creates the first cloud resources (a bucket, queues, keys, a secret) on LocalStack, a local emulator of AWS.
No service uses them yet, and everything above runs without it. It needs a token of your own:

1. Create a free account at <https://app.localstack.cloud/> and copy your auth token. The free plan is for
   non-commercial use.
2. Put it in a file `.env` at the root of the repository, as `LOCALSTACK_AUTH_TOKEN=<your token>`
   (see [`.env.example`](.env.example)). The file is git-ignored. An exported variable works too.
3. Run `make up`, or `make cloud-up` for the cloud part alone. Then `make spike` checks it.

More: [the Terraform code](infra/terraform/README.md).

## Tests and linters

| Command | Does | Needs |
|---|---|---|
| `make test` | Unit and integration tests of Java, Go and the console | Docker, JDK, Go, Node |
| `make lint` | All linters, the architecture rules, the contract checks and the document links | All of the tools above |
| `make generate` | Writes the code generated from `contracts/` | Docker, JDK, Go, Node |

The Java tests start containers with Testcontainers. With Colima, [two variables](services/ledger/README.md#build-and-test)
say where Docker is. The pull-request workflow is [`.github/workflows/pr.yml`](.github/workflows/pr.yml); code scanning
is [`codeql.yml`](.github/workflows/codeql.yml). Mutation testing of the ledger's domain runs
nightly and on demand in [`mutation.yml`](.github/workflows/mutation.yml).

## Pinned images

Dependabot proposes updates for the actions, the Gradle, Go and npm packages, the Dockerfiles and the Terraform
provider. It does not see [`versions.env`](versions.env). The images and tool versions there are updated by hand:

1. `make pins` lists every pinned image with its tag.
2. Check each against the publisher's releases. Change the tag and the digest together.
3. Some versions are written twice (a Dockerfile, `go.mod`, `.nvmrc`, `versions.tf`). Change both.
   `make pins` fails when `versions.env` and a Dockerfile pin one image differently, or when the Node, Go or JDK
   version is not the same everywhere. CI runs it.

## Repository map

| Path | What it holds |
|---|---|
| [`services/`](services/README.md) | `edge-api` (Go), `ledger` (Java, the ledger core) and `payments` (Java) |
| [`web/`](web/README.md) | The React console, one page |
| [`contracts/`](contracts/README.md) | protobuf (`ledger` and `payments`, calls and events) and OpenAPI files |
| [`e2e/`](e2e/README.md) | The Playwright test |
| [`infra/`](infra/README.md) | Docker Compose, Terraform and the telemetry configuration |
| `tools/` | The scripts behind the `make` targets |
| [`docs/`](docs/README.md) | The design, the decisions, the briefs and results, the deep dive and the postmortem |
| [`ops/`](ops/README.md) | The operations tooling: the invariant checker and the load tool. No runbooks yet |
| [`sim/`](sim/README.md) | The simulated bank |

## How this project is built

Claude Code, Anthropic's coding agent, writes Atlas under the direction of the repository owner. The owner chooses the
problem, makes the design decisions and will operate the result.

- The owner reviewed and approved the design.
- From milestone 1 on, a separate Claude reviewer reviews each change, and the change must pass the checks before it is
  merged. The owner reviews afterwards.
- Decisions are recorded as ADRs (architecture decision records) in [`docs/adr/`](docs/adr/).
- Each milestone is built from a written brief in [`docs/handover/`](docs/handover/M1.md).
- The rules the agent works under are in [`CLAUDE.md`](CLAUDE.md).

## Licence

[MIT](LICENSE)
