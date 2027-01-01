# Spike note 0001: LocalStack free plan

- Date: 2026-12-31
- Decision it informs: [ADR-0013](../adr/0013-cloud-edges-on-localstack-with-terraform.md)

A spike is a short experiment. This one asks whether LocalStack's free plan covers the cloud services Atlas needs.
`lstk` is LocalStack's command-line tool.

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
