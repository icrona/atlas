# What edge-api keeps in the cloud: the key that encrypts the secrets of API keys, its token signing key and the secret
# that checks the bank's calls. The resource policies that name who may read them arrive with the services'
# identities. LocalStack's free plan would not enforce them.

# As the keys of kms.tf: on LocalStack a fixed id and DEVELOPMENT MATERIAL, PUBLIC ON PURPOSE, so that what was
# encrypted before a restart stays readable. A real account makes and rotates its own.
resource "aws_kms_external_key" "api_secrets" {
  count = local.localstack ? 1 : 0

  description             = "Data keys for the secrets of API keys"
  key_material_base64     = base64encode("dev-only-atlas-api-secrets-key-1")
  deletion_window_in_days = 30
  enabled                 = true

  tags = {
    _custom_id_ = "00000000-0000-4000-8000-000000000003"
  }
}

resource "aws_kms_key" "api_secrets" {
  count = local.localstack ? 0 : 1

  description             = "Data keys for the secrets of API keys"
  enable_key_rotation     = true
  deletion_window_in_days = 30
}

resource "aws_kms_alias" "api_secrets" {
  name          = "alias/${var.name_prefix}-api-secrets"
  target_key_id = one(concat(aws_kms_external_key.api_secrets[*].arn, aws_kms_key.api_secrets[*].arn))
}

resource "aws_secretsmanager_secret" "edge_token_key" {
  name       = "${var.name_prefix}/edge-api/token-signing-key"
  kms_key_id = local.kms_key_arns["secrets"]
}

resource "aws_secretsmanager_secret" "bank_api" {
  name       = "${var.name_prefix}/bank/api-signing-secret"
  kms_key_id = local.kms_key_arns["secrets"]
}

# DEVELOPMENT VALUES, PUBLIC ON PURPOSE. They are the ones of infra/compose/dev.env and are written to LocalStack only.
# The services refuse them outside the local and ci profiles.
resource "aws_secretsmanager_secret_version" "edge_token_key" {
  count = local.localstack ? 1 : 0

  secret_id     = aws_secretsmanager_secret.edge_token_key.id
  secret_string = "MC4CAQAwBQYDK2VwBCIEIG1cAvxQdsNtv08uuPL0b+aLxQEAb5+Kt+b32DoTs22b"
}

resource "aws_secretsmanager_secret_version" "bank_api" {
  count = local.localstack ? 1 : 0

  secret_id     = aws_secretsmanager_secret.bank_api.id
  secret_string = "dev-only-bank-api-secret"
}
