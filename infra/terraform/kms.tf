locals {
  # DEVELOPMENT VALUES, PUBLIC ON PURPOSE. NEVER USE THIS KEY MATERIAL FOR ANYTHING REAL.
  # Anyone who reads this repository can decrypt what these keys encrypt on LocalStack.
  #
  # LocalStack's free plan keeps no state across restarts. A fixed key id and fixed key material give the same key
  # again after a restart, so that values encrypted before it stay readable (ADR-0013). The material is base64 of
  # 32 readable bytes.
  kms_keys = {
    statements = {
      description  = "Default encryption of the statements bucket"
      dev_key_id   = "00000000-0000-4000-8000-000000000001"
      dev_material = base64encode("dev-only-atlas-statements-key-01")
    }
    secrets = {
      description  = "Encryption of secrets in Secrets Manager"
      dev_key_id   = "00000000-0000-4000-8000-000000000002"
      dev_material = base64encode("dev-only-atlas-secrets-key-00001")
    }
    api-secrets = {
      description  = "Data keys for the secrets of API keys"
      dev_key_id   = "00000000-0000-4000-8000-000000000003"
      dev_material = base64encode("dev-only-atlas-api-secrets-key-1")
    }
  }

  kms_key_arns = merge(
    { for name, key in aws_kms_external_key.development : name => key.arn },
    { for name, key in aws_kms_key.this : name => key.arn },
  )
}

# LocalStack only: keys with our own fixed material, imported as on real AWS. The id is fixed by _custom_id_, a tag
# that only LocalStack understands.
#
# LocalStack also has a tag for the material, _custom_key_material_. It cannot be used from Terraform: LocalStack
# removes the tag from the key, and the provider waits for it until it gives up (spike note 0002).
resource "aws_kms_external_key" "development" {
  for_each = local.localstack ? local.kms_keys : {}

  description             = each.value.description
  key_material_base64     = each.value.dev_material
  deletion_window_in_days = 30
  # Must be said: the provider disables the key after the import otherwise.
  enabled = true

  tags = {
    _custom_id_ = each.value.dev_key_id
  }
}

# A real account: AWS makes the material and rotates it. The public material above never reaches it.
resource "aws_kms_key" "this" {
  for_each = local.localstack ? {} : local.kms_keys

  description             = each.value.description
  enable_key_rotation     = true
  deletion_window_in_days = 30
}

resource "aws_kms_alias" "this" {
  for_each = local.kms_keys

  name          = "alias/${var.name_prefix}-${each.key}"
  target_key_id = local.kms_key_arns[each.key]
}
