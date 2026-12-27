output "topic_arn" {
  description = "The topic for findings of high severity. Subscribe the on-call to it by hand."
  value       = aws_sns_topic.this.arn
}

output "regions" {
  description = "Regions that GuardDuty watches. Must equal the output of modules/org-detection."
  value       = sort(tolist(local.regions))
}

output "rendered" {
  description = "Rule, message and policies as sent to AWS. ci-cd/scripts/detection_render_check.py compares them with the reviewed files."
  value = {
    pattern               = local.pattern
    message               = local.message
    topic_policy          = local.topic_policy
    forwarder_trust       = local.forwarder_trust
    forwarder_permissions = local.forwarder_permissions
  }
}
