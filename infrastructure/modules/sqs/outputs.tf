output "queue_urls" {
  description = "Queue URLs: scan, parse and dlp, and their dead-letter queues with the suffix -dead."
  value       = { for name, queue in aws_sqs_queue.this : name => queue.id }
  depends_on  = [aws_sqs_queue_redrive_policy.this]
}

output "queue_names" {
  description = "Queue names, for alarms (documentation/operations/ALARMS.md D-08)."
  value       = local.names
}

output "rendered_policies" {
  description = "Queue policies as sent to AWS. ci-cd/scripts/sqs_render_check.py compares them with the reviewed templates."
  value       = local.policies
  precondition {
    condition     = !anytrue([for p in values(local.policies) : strcontains(p, "$${")])
    error_message = "A queue policy still contains a placeholder."
  }
}
