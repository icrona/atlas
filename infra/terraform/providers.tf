locals {
  localstack = var.target == "localstack"
}

provider "aws" {
  region = var.region

  # Dummy credentials that only LocalStack accepts. For a real account they are null, and the provider finds
  # credentials in the usual way.
  access_key = local.localstack ? "test" : null
  secret_key = local.localstack ? "test" : null

  # LocalStack has no account to look up and no instance metadata, and it serves buckets by path.
  skip_credentials_validation = local.localstack
  skip_metadata_api_check     = local.localstack
  skip_requesting_account_id  = local.localstack
  s3_use_path_style           = local.localstack

  dynamic "endpoints" {
    for_each = local.localstack ? [var.localstack_endpoint] : []

    content {
      kms            = endpoints.value
      s3             = endpoints.value
      secretsmanager = endpoints.value
      sqs            = endpoints.value
      sts            = endpoints.value
    }
  }

  default_tags {
    tags = {
      project     = "atlas"
      environment = var.environment
      managed-by  = "terraform"
    }
  }
}
