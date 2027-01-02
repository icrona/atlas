# Spike note 0002: LocalStack through Terraform

- Date: 2027-01-01
- Decision it informs: [ADR-0013](../adr/0013-cloud-edges-on-localstack-with-terraform.md)

This spike repeats the [early check](0001-localstack-free-plan.md) through Terraform, and asks whether a value
encrypted before a LocalStack restart can be decrypted after Terraform is applied again.

## Setup

- LocalStack 2026.12.2 on the free plan, in a Compose container. It activated a `freemium` licence.
- Terraform 1.17.3 in a container, with the AWS provider 6.75.0.
- API calls with the AWS CLI 1.46.3 that ships in the LocalStack container.
- One Intel Mac, with Docker on Colima.
- Run it with `make cloud-up` and then `make spike`.

## Through Terraform

- Apply from nothing: 15 resources (bucket and its settings, two queues and their policies, notification, two keys and
  aliases, secret). Passed, in about 2.5 minutes with the start of LocalStack.
- A second apply changes nothing (`terraform plan -detailed-exitcode`). Passed.
- Fixed key material through the `_custom_key_material_` tag: **Failed.** LocalStack creates the key and then removes
  the tag from it. The AWS provider waits to read back every tag it sent, and gives up after 10 minutes.
- Fixed key material by import (`aws_kms_external_key`), with the fixed id from `_custom_id_`: Passed.

## Checks through API calls

- S3: put and get. The object is stored with `aws:kms` under the statements key. Versioning is on. Passed.
- S3 notification to SQS: an uploaded object produced an `ObjectCreated` message on the queue. Passed.
- Redrive: a message received three times and not deleted was not delivered a fourth time, and was on the dead-letter
  queue. Passed.
- Secrets Manager: read. Passed.
- KMS: encrypt and decrypt. Passed.
- **Restart.** A value was encrypted with the statements key. The LocalStack container was removed and started again.
  The bucket and the key were gone. Terraform applied again. The earlier ciphertext decrypted. **Passed.**
- Control for the restart: a ciphertext from a key with no fixed material did not decrypt afterwards
  (`NotFoundException`). So the restart did lose the keys.
- DynamoDB, through the CLI only (no Terraform until milestone 3a): conditional write, and a duplicate rejected. Passed.
- DynamoDB expiry: an item that had already expired was still there after 90 seconds. **Not observed.** LocalStack's
  own trigger, `DELETE /_aws/dynamodb/expired`, removed it. That trigger does not exist on AWS.

## Measured

- Memory: 559 to 573 MiB for the LocalStack container, idle or after the checks. Its limit is 768 MB.

## Seen on the way

- The image has no `curl`, so the health check uses Python.
- It runs with no Linux capability, as root, with a writable file system.
- The CLI in the container did not honour `AWS_ENDPOINT_URL` for SQS: the call went to real AWS and was refused. Every
  call now passes `--endpoint-url`.
- `awslocal` in the image says it is deprecated in favour of `lstk aws`. The checks call `aws`.

## Still not checked

- **A run in CI.** The workflow has the job. It is skipped until the token is a CI secret.
- The `kind` profile, and the backup plugin that will write to S3 (milestone 5).
- Whether DynamoDB removes expired items by itself over a longer time. Milestone 3a must not depend on it: a reader
  checks the expiry time itself.
- Access policies: the free plan does not enforce them.
