# Cloud resources: Terraform on LocalStack

The statements bucket and its queue, three KMS keys and three secrets, on [LocalStack](https://docs.localstack.cloud/), a
local emulator of AWS ([ADR-0013](../../docs/adr/0013-cloud-edges-on-localstack-with-terraform.md)). `edge-api` reads
the ones of `edge.tf` when its store is on; the Compose stack does not switch that on yet.

> **The key material and the secret value in this folder are development values, public on purpose.** Anyone can read
> them and decrypt what they protect. Never use them for anything real.

## You need

Docker with the Compose plugin, `make`, and a free LocalStack token of your own
([how](../../README.md#the-cloud-part)). Terraform runs in a container, so you do not install it.

## Use

| Command | Does |
|---|---|
| `make cloud-up` | Starts LocalStack, applies Terraform, then checks that a second apply would change nothing |
| `make spike` | Checks the resources through real API calls. It restarts LocalStack on the way. |
| `make up` | Also runs `make cloud-up` when the token is set |
| `make down` | Removes LocalStack, the Terraform state and everything else of the stack |
| `make lint-terraform` | `fmt -check`, `validate` and the policy scan. Needs no token. |

- Outputs: `tools/compose.sh --profile cloud run --rm terraform-apply output`.
- LocalStack answers on `http://127.0.0.1:4566` (`ATLAS_LOCALSTACK_PORT`).

**Reset.** `make down && make cloud-up`. LocalStack's free plan keeps nothing when its container stops. Applying again
(`make cloud-up`) creates it all again, with the same keys.

## What is created

| File | Resources |
|---|---|
| `kms.tf` | Keys `alias/atlas-statements` and `alias/atlas-secrets` |
| `statements.tf` | Bucket `atlas-statements`: default encryption under its key, public access blocked, versioning. Queue `atlas-statements` and its dead-letter queue (after 3 receives). The notification from the bucket to the queue, and the queue policy that allows it. |
| `secrets.tf` | Secret `atlas/bank/statement-signing-secret`, encrypted under its key |
| `edge.tf` | Key `alias/atlas-api-secrets`. Secrets `atlas/edge-api/token-signing-key` and `atlas/bank/api-signing-secret` |

Every resource that can carry tags has `project`, `environment` and `managed-by`, from the provider's default tags.

## The fixed keys

A restart of LocalStack loses every key. Values encrypted in a database must stay readable, so on LocalStack each key
has a fixed id and fixed material:

- The id comes from LocalStack's `_custom_id_` tag.
- The material is imported, as one imports key material on AWS (`aws_kms_external_key`). LocalStack's
  `_custom_key_material_` tag does not work from Terraform
  ([spike note 0002](../../docs/spikes/0002-localstack-through-terraform.md)).
Both exist only when `target` is `localstack`.

## State

Local state, in the volume `atlas_tfstate`. It is never committed. It holds the development key material and secret
value, and never the LocalStack token, which Terraform does not get.

## The same code against real AWS

`target = "aws"` removes the LocalStack endpoints, the dummy credentials, the fixed keys (AWS makes the material and
rotates it) and the placeholder secret value. That is the start, not the whole job. Before a real apply:

1. Move the state to a shared, encrypted backend with locking.
2. Change `name_prefix`: bucket names are global.
3. Give the provider real, short-lived credentials from its usual sources.
4. Write the key, secret and queue policies that name who may use what. The identities arrive with the services.
5. Add a log bucket and turn on access logging (the scan finding suppressed in `statements.tf`).
6. Refuse requests without TLS on the bucket and the queues, and decide how long old object versions are kept.
7. Put the secret's value into Secrets Manager by hand or from its owner, never through Terraform.
8. Widen the `environment` variable, which allows only `local`, `ci` and `kind`.

## Changing versions

- Terraform: `TERRAFORM_VERSION` and `TERRAFORM_IMAGE` in `versions.env`, and `required_version` in `versions.tf`.
- The AWS provider: `versions.tf`, then renew the lock file for all four platforms:

```sh
terraform -chdir=infra/terraform providers lock -platform=linux_amd64 -platform=linux_arm64 \
  -platform=darwin_amd64 -platform=darwin_arm64
```
