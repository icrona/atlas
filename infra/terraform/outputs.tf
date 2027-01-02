# What the services will need, from milestone 3 on.

output "region" {
  value = var.region
}

output "statements_bucket" {
  value = aws_s3_bucket.statements.bucket
}

output "statements_bucket_arn" {
  value = aws_s3_bucket.statements.arn
}

output "statements_queue_url" {
  value = aws_sqs_queue.statements.url
}

output "statements_queue_arn" {
  value = aws_sqs_queue.statements.arn
}

output "statements_dead_letter_queue_url" {
  value = aws_sqs_queue.statements_dead_letter.url
}

output "statements_dead_letter_queue_arn" {
  value = aws_sqs_queue.statements_dead_letter.arn
}

output "kms_key_arns" {
  value = local.kms_key_arns
}

output "kms_key_aliases" {
  value = { for name, alias in aws_kms_alias.this : name => alias.name }
}

output "bank_statement_secret_arn" {
  value = aws_secretsmanager_secret.bank_statement.arn
}
