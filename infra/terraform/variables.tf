variable "target" {
  description = "What the provider talks to: \"localstack\", or \"aws\" for a real account."
  type        = string
  default     = "localstack"

  validation {
    condition     = contains(["localstack", "aws"], var.target)
    error_message = "target must be \"localstack\" or \"aws\"."
  }
}

variable "localstack_endpoint" {
  description = "Where LocalStack answers. Used only when target is \"localstack\"."
  type        = string
  default     = "http://localhost:4566"
}

variable "region" {
  description = "The region of every resource."
  type        = string
  default     = "ap-southeast-1"
}

variable "environment" {
  description = "The profile the resources belong to."
  type        = string
  default     = "local"

  validation {
    condition     = contains(["local", "ci", "kind"], var.environment)
    error_message = "environment must be local, ci or kind. A real environment needs its own design first."
  }
}

variable "name_prefix" {
  description = "Starts every resource name. Bucket names are global on real AWS, so change it there."
  type        = string
  default     = "atlas"
}
