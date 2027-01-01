# ADR-0013: Cloud edges on LocalStack with Terraform

- Status: Accepted
- Date: 2026-12-31

## Context

Atlas needs:
- object storage and a queue, because banks deliver statements as files;
- a key service, because account numbers are stored;
- a place for secrets.

It also uses a key-value store, which PostgreSQL could replace. It is there to show a second kind of store with expiry
([included to show a practice](../01-scope.md#included-to-show-a-practice)).

These resources should be described as code, with no hosting bill and no cloud credentials in a public pipeline.
LocalStack emulates AWS services on one machine.

## Decision

| Service | Used for |
|---|---|
| S3 | Statement files and database backups |
| SQS | S3 notifications to `recon`, with a dead-letter queue |
| KMS | Envelope encryption of account numbers and API signing secrets; encryption of the statement bucket |
| Secrets Manager | Webhook signing secrets, bank secrets and the services' token signing keys |
| DynamoDB | Edge idempotency records and rate-limit counters, with expiry. First on the [cut line](../01-scope.md#cut-line) |

- All are created by Terraform in `infra/terraform`, applied to LocalStack locally, in CI and in `kind`.
- In `kind`, LocalStack runs once. That is acceptable because it stands in for services that a cloud provider keeps
  redundant itself. So the drills do not show the loss of these services.
- The same modules can target AWS by changing provider settings.
- The PostgreSQL backups in `kind` go to S3 too. A spike in milestone 5 checks that the operator's backup plugin accepts
  LocalStack's endpoint.
- LocalStack runs on its free plan. That needs an account and an auth token: a local `.env` file that is never
  committed, and a CI secret.
- The free plan is licensed for non-commercial use, which fits a personal showcase.
- Anyone cloning the repository brings their own free token. The README will explain how, from milestone 1.
- A spike (a short experiment) in milestone 1 is to confirm that the free plan covers every service used, including S3
  notifications to SQS, when the resources are created by Terraform and when the stack runs in CI. It also checks that
  fixed KMS key material survives a restart. If a service is not covered, that piece moves to an open-source emulator
  or into PostgreSQL, and this ADR is amended.
- An earlier check by hand is recorded in [the spike note](../spikes/0001-localstack-free-plan.md).
- Milestone 1 spike (2027-01-01, [spike note 0002](../spikes/0002-localstack-through-terraform.md)): the free plan
  covers the S3, SQS, KMS and Secrets Manager resources created by Terraform, including notifications and redrive. A
  value encrypted before a LocalStack restart decrypts after Terraform is applied again. One change to the rule below:
  the `_custom_key_material_` tag does not work from Terraform, so the fixed material is imported with
  `aws_kms_external_key`. The `_custom_id_` tag still fixes the id. Not yet checked: the run in CI.

### What the free plan leaves out

Keeping state across restarts is not part of the free plan (LocalStack licensing page, read 2026-12-31). Three rules
follow.
- In the local, CI and `kind` profiles, Terraform creates the KMS keys with a fixed key id and fixed key material. The id
  comes from LocalStack's `_custom_id_` tag, which exists only in LocalStack. The material is imported into an
  external key (`aws_kms_external_key`): the `_custom_key_material_` tag does not work from Terraform (milestone 1
  spike). Applying Terraform again after a restart then gives the same keys, and the encrypted values in the
  databases stay readable.
- Secrets created while running (webhook signing secrets) and queued messages are still lost on a restart. So locally
  the stack starts and stops together, and the way back from a LocalStack restart is a documented reset that wipes the
  databases, LocalStack and the simulated bank's volume together and seeds again.
- The same holds in `kind` if the one LocalStack instance restarts or moves to another node.

IAM (access) policy enforcement is not part of the free plan either (same page, same date). A rule such as "only the
bank's role may write to the statement bucket" is for a real deployment and cannot be tested here. The control that will
be tested is the statement's signature ([threat 20](../06-threat-model.md#3-threats)).

The same limit applies to secrets and keys.
- Each is meant for named services only ([who may use which](../03-architecture.md#46-database-roles)). The policies are
  written in Terraform and checked by the policy scan.
- LocalStack's free plan does not enforce them. So in every environment of this project a compromised service could read
  another's secret. The isolation is designed and reviewed, not demonstrated.

### Failure drills

Drills for the loss of KMS, the key-value store or S3 block the connection to it. They do not stop LocalStack, which
would destroy its state.

## Consequences

- Better: no cloud cost, and the cloud resources are described in code.
- Better: the same Terraform modules serve local runs, CI and `kind`.
- Cost: an account and token are needed to run the cloud parts.
- Cost: an emulator is not AWS. Behaviour can differ.
- Cost: access policies on secrets, keys and buckets are written but not enforced.
- Cost: the free plan's terms can change.

## Alternatives considered

- **Real AWS.** Not chosen: cost, and credentials in a public pipeline.
- **Open-source emulators only.** Not chosen: coverage and upkeep are uncertain. Looked at only if the spike fails.
- **No cloud services.** Not chosen: statements would be read from a local folder, account numbers would have no key
  service, and these resources would not be described as code.
