# ADR-0016: Delivery with GitHub Actions, Compose and kind

- Status: Accepted
- Date: 2026-12-31

## Context

The repository is public and has one owner. Changes must be checked before they land, and releases must be traceable.
There is no permanently hosted environment. GitHub's standard hosted runners are free for public repositories, so the
heavy runs can live in CI.

## Decision

- Trunk-based. All work lands through pull requests with required checks, filtered by changed paths.
- On merge to `main`: build images and push to the GitHub Container Registry, tagged with the commit.
- Nightly: full end-to-end suite, Terraform apply against LocalStack, Helm deploy to a kind cluster (Kubernetes in
  Docker), a short load test and the invariant checker.
- On a version tag: versioned images, a software bill of materials, a build provenance attestation and a GitHub
  Release with notes. One version number for the whole repository.
- GitHub Pages publishes the documents and the latest reports.
- Environments: `local`, `ci` and `kind`. Nothing is hosted permanently.
- Database changes follow expand, migrate, contract, each in its own release. A service must run against the schema
  before and after.

The full list of checks is in the [operations view](../05-operations-view.md#4-delivery-pipeline).

## Consequences

- Better: every change passes the same gates, and anyone can see the results.
- Better: no hosting bill.
- Cost: kind shows deployment mechanics, not running a long-lived cluster.
- Cost: pipelines and path filters need upkeep.

## Alternatives considered

- **GitOps with a deployment controller.** Worth it with a long-lived cluster, which does not exist here.
- **A version per service.** Not chosen: one repository and one owner need one version.
- **A self-hosted CI server.** Not chosen: a server to run, when hosted runners are free for this repository.
