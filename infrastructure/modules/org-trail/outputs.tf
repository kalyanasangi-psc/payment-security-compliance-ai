output "trail_arn" {
  description = "ARN of the trail."
  value       = aws_cloudtrail.this.arn
}

output "topic_arn" {
  description = "The topic for P1 security alarms. Subscribe the on-call to it by hand."
  value       = aws_sns_topic.this.arn
}

output "rendered" {
  description = "Filters and policies as sent to AWS. ci-cd/scripts/detection_render_check.py compares them with the reviewed files."
  value = {
    filters          = { for name, f in local.filters : name => f.pattern }
    role_trust       = local.role_trust
    role_permissions = local.role_permissions
    topic_policy     = local.topic_policy
  }
}

output "watched_buckets" {
  description = "Buckets whose object events are recorded. Compare them with the buckets of every cell: one that is missing raises no C-04, C-12 or D-09."
  value       = concat([var.bucket_name], var.anchor_buckets, var.evidence_buckets)
}
