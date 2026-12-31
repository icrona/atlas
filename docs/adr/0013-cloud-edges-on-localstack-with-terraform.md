# ADR-0013: Cloud edges on LocalStack with Terraform

- Status: Accepted
- Date: 2026-12-31

## Context

Atlas needs object storage, queues, key management, secrets and a key-value store. It should show cloud integration
and infrastructure as code, with no hosting bill and no cloud credentials in a public pipeline. LocalStack emulates
AWS services on one machine.

## Decision

| Service | Used for |
|---|---|
| S3 | Statement files |
| SQS | S3 notifications to `recon`, with a dead-letter queue |
| KMS | Envelope encryption of payout destinations and API signing secrets |
| Secrets Manager | Webhook signing secrets and bank credentials |
| DynamoDB | Edge idempotency records and rate-limit counters, with expiry. First on the [cut line](../01-scope.md#cut-line) |

- All are created by Terraform in `infra/terraform`, applied to LocalStack locally and in CI.
- The same modules can target AWS by changing provider settings.
- LocalStack runs on its free plan. That needs an account and an auth token: a local `.env` file that is never
  committed, and a CI secret.
- The free plan is licensed for non-commercial use, which fits a personal showcase.
- Anyone cloning the repository brings their own free token. The README explains how.
- A spike (a short experiment) in milestone 1 confirms that the free plan covers every service used, including S3
  notifications to SQS, when the resources are created by Terraform and when the stack runs in CI. If it does not,
  that piece moves to an open-source emulator or into PostgreSQL, and this ADR is amended.

## Early check

Run by hand on 2026-12-31, with the AWS CLI inside the container. It is not the milestone 1 spike.

- Setup: the `lstk` CLI 2.1.4 and LocalStack 2026.12.2 on a free account. The CLI reported a valid Community licence.
- S3: bucket, put and get, default encryption with a KMS key. Passed.
- SQS: queue, second queue for dead letters, send and receive. Passed.
- S3 notifications to SQS: an uploaded object produced a message on the queue. Passed.
- KMS: key, alias, encrypt and decrypt, data key. Passed.
- Secrets Manager: create and read. Passed.
- DynamoDB: table, conditional write, duplicate rejected, expiry setting. Passed.
- Memory: about 600 MiB for the container after the checks.
- Not checked: Terraform, a run in CI with the token as a secret, keeping state across restarts, redrive to the
  dead-letter queue, and whether expired DynamoDB items are removed.

## Consequences

- Better: no cloud cost, and the cloud resources are described in code.
- Better: the same Terraform modules serve local runs and CI.
- Cost: an account and token are needed to run the cloud parts.
- Cost: an emulator is not AWS. Behaviour can differ.
- Cost: the free plan's terms can change.

## Alternatives considered

- **Real AWS.** Not chosen: cost, and credentials in a public pipeline.
- **Open-source emulators only.** Not chosen: coverage and upkeep are uncertain. Looked at only if the spike fails.
- **No cloud services.** Not chosen: loses the infrastructure-as-code and cloud-integration story.
