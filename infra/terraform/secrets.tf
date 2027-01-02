# The secret that will check the signature at the end of a statement file. Only recon is meant to read it.
# The resource policy that says so arrives with recon's identity. LocalStack's free plan would not enforce it.

resource "aws_secretsmanager_secret" "bank_statement" {
  name       = "${var.name_prefix}/bank/statement-signing-secret"
  kms_key_id = local.kms_key_arns["secrets"]
}

# A DEVELOPMENT PLACEHOLDER, PUBLIC ON PURPOSE. It is written to LocalStack only. On a real account a value is put
# into the secret by hand or by the system that owns it, never through Terraform, which would keep it in its state.
resource "aws_secretsmanager_secret_version" "bank_statement" {
  count = local.localstack ? 1 : 0

  secret_id     = aws_secretsmanager_secret.bank_statement.id
  secret_string = "dev-only-bank-statement-secret"
}
