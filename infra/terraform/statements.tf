# The bank writes statement files to this bucket. The queue tells recon that a file has arrived.

# AWS-0089, access logging: LocalStack writes no access logs. A real account needs a log bucket first (README.md).
#trivy:ignore:AWS-0089
resource "aws_s3_bucket" "statements" {
  bucket = "${var.name_prefix}-statements"
}

resource "aws_s3_bucket_public_access_block" "statements" {
  bucket = aws_s3_bucket.statements.id

  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

# A replaced or deleted statement file stays readable.
resource "aws_s3_bucket_versioning" "statements" {
  bucket = aws_s3_bucket.statements.id

  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "statements" {
  bucket = aws_s3_bucket.statements.id

  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = local.kms_key_arns["statements"]
    }
    bucket_key_enabled = true
  }
}

# A message that recon fails to process three times moves to the dead-letter queue, where a person can look at it.
resource "aws_sqs_queue" "statements_dead_letter" {
  name                      = "${var.name_prefix}-statements-dead-letter"
  message_retention_seconds = 1209600 # 14 days, the longest SQS keeps a message.
  sqs_managed_sse_enabled   = true
}

resource "aws_sqs_queue" "statements" {
  name                      = "${var.name_prefix}-statements"
  message_retention_seconds = 345600 # 4 days.
  # SQS's own key. A KMS key of ours would also need a policy that lets S3 use it.
  sqs_managed_sse_enabled = true

  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.statements_dead_letter.arn
    maxReceiveCount     = 3
  })
}

resource "aws_sqs_queue_redrive_allow_policy" "statements_dead_letter" {
  queue_url = aws_sqs_queue.statements_dead_letter.id

  redrive_allow_policy = jsonencode({
    redrivePermission = "byQueue"
    sourceQueueArns   = [aws_sqs_queue.statements.arn]
  })
}

# Only this bucket, in this account, may put messages on the queue.
data "aws_caller_identity" "current" {}

resource "aws_sqs_queue_policy" "statements" {
  queue_url = aws_sqs_queue.statements.id

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "AllowStatementsBucket"
      Effect    = "Allow"
      Principal = { Service = "s3.amazonaws.com" }
      Action    = "sqs:SendMessage"
      Resource  = aws_sqs_queue.statements.arn
      Condition = {
        ArnEquals    = { "aws:SourceArn" = aws_s3_bucket.statements.arn }
        StringEquals = { "aws:SourceAccount" = data.aws_caller_identity.current.account_id }
      }
    }]
  })
}

resource "aws_s3_bucket_notification" "statements" {
  bucket = aws_s3_bucket.statements.id

  queue {
    queue_arn = aws_sqs_queue.statements.arn
    events    = ["s3:ObjectCreated:*"]
  }

  # S3 checks that it may send before it accepts the notification.
  depends_on = [aws_sqs_queue_policy.statements]
}
