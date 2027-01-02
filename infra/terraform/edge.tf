# What edge-api keeps in the cloud: the key that encrypts the secrets of API keys (kms.tf), its token signing key and
# the secret that checks the bank's calls. The resource policies that name who may read them arrive with the services'
# identities. LocalStack's free plan would not enforce them.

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
