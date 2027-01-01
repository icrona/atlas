# ADR-0016: Delivery with GitHub Actions, Compose and kind

- Status: Accepted
- Date: 2026-12-31

## Context

The repository is public and has one owner. Changes must be checked before they land, and releases must be traceable.
There is no permanently hosted environment. GitHub's standard hosted runners are free for public repositories, so the
heavy runs can live in CI.

## Decision

- Trunk-based. All work lands through pull requests.
- One required check: a final `gate` job that always runs. Path filtering happens inside the workflow, and `gate` passes
  only if every job that was needed passed. A required check skipped by a path filter would stay pending and block the
  merge.
- Jobs that need the LocalStack token are separate from those that do not. Pull requests from forks get no secrets:
  their token jobs are skipped, `gate` says so, and a maintainer runs them after reading the change. Dependency update
  pull requests read the token from the dependency-update secret store.
- A workflow never combines the `pull_request_target` trigger with a checkout of the pull request's code.
- On merge to `main`: build images and push to the GitHub Container Registry, tagged with the commit.
- Nightly: full end-to-end suite and Terraform apply against LocalStack. From milestone 5, also a Helm deploy of the
  reference topology to a kind cluster (Kubernetes in Docker), a short load test and the invariant checker.
- On a version tag: versioned images, a software bill of materials, a build provenance attestation and a GitHub
  Release with notes. One version number for the whole repository.
- GitHub Pages will publish the documents and the latest reports.
- Environments: `local`, `ci` and `kind`, below. Nothing is hosted permanently.
- Database changes follow [expand, migrate, contract](../05-operations-view.md#database-changes). Migrations run as a
  separate job under the migrator role before the service starts. A running service never holds the migrator's
  credentials.
- Rollback is redeploying the previous image tag.
- An instance is ready when the schema version is at or above the lowest version its image needs, not only when it is
  equal. So old instances stay ready after the migration Job, and a rollback works.
- A rolling update waits a minimum ready time, 15 seconds (an estimate), before a new instance counts as available.
  Clients resolve service names again when a connection closes. Milestone 5 measures how fast they see a new address.
- The target of no failed request during a rolling update is counted at the edge, by a client that does not retry.

| Environment | Runs on | Shape | Used for |
|---|---|---|---|
| `local` | Docker Compose | One instance of each service, one PostgreSQL server, one Kafka broker | The developer loop |
| `ci` | Docker Compose on a runner | As `local`, but two instances of every Atlas service from milestone 3 | Every pull request |
| `kind` | Kubernetes, four nodes on one runner | The reference topology: two instances of every service, replicated PostgreSQL, three Kafka brokers | Nightly, and on demand. Failover and rollout drills. |

- Compose stays because it starts in seconds and fits a laptop.
- The development routes `/dev/v1` exist only in `local` and `ci`, on the operator host. In `kind` the drill and load
  jobs call the simulated bank inside the cluster.
- The `kind` run is the reference topology. Why Kubernetes, and what runs there, is in
  [ADR-0020](0020-kubernetes-as-the-reference-runtime.md).

The full list of checks is in the [operations view](../05-operations-view.md#4-delivery-pipeline).

## Consequences

- Better: every change passes the same gates, and anyone can see the results.
- Better: no hosting bill.
- Cost: two ways to run the system must be kept working.
- Cost: kind's nodes are containers on one machine. It cannot show the loss of a machine, a zone or a region, and
  nothing here shows running a long-lived cluster.
- Cost: pipelines and path filters need upkeep.

## Alternatives considered

- **GitOps with a deployment controller.** Worth it with a long-lived cluster, which does not exist here.
- **A version per service.** Not chosen: one repository and one owner need one version.
- **A self-hosted CI server.** Not chosen: a server to run, when hosted runners are free for this repository.
