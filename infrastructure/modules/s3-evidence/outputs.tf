output "bucket_names" {
  description = "Bucket names: quarantine, intermediate and evidence."
  value       = { for name, bucket in aws_s3_bucket.this : name => bucket.id }
}

output "bucket_arns" {
  description = "Bucket ARNs: quarantine, intermediate and evidence."
  value       = { for name, bucket in aws_s3_bucket.this : name => bucket.arn }
}

output "rendered_policies" {
  description = "Bucket policies as sent to AWS. ci-cd/scripts/s3_render_check.py compares them with the reviewed templates."
  value       = local.policies
  precondition {
    condition     = !anytrue([for p in values(local.policies) : strcontains(p, "$${")])
    error_message = "A bucket policy still contains a placeholder."
  }
}
