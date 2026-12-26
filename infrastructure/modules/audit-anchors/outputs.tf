output "bucket_name" {
  description = "Name of the bucket."
  value       = aws_s3_bucket.this.id
}

output "bucket_arn" {
  description = "ARN of the bucket."
  value       = aws_s3_bucket.this.arn
}

output "rendered_policy" {
  description = "The bucket policy as sent to AWS. ci-cd/scripts/log_archive_render_check.py compares it with the reviewed template."
  value       = local.policy
  precondition {
    condition     = !strcontains(local.policy, "$${")
    error_message = "The bucket policy still contains a placeholder."
  }
}
