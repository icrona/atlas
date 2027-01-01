terraform {
  # The same as TERRAFORM_VERSION in versions.env. The pinned image refuses to run if the two drift apart.
  required_version = "= 1.17.3"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.75.0"
    }
  }

  # Local state on purpose. It describes an emulator that forgets everything when it stops.
  backend "local" {}
}
