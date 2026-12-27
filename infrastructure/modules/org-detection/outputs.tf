output "regions" {
  description = "Regions in which the security account manages GuardDuty. Must equal the output of modules/guardduty."
  value       = sort([for a in aws_guardduty_organization_admin_account.this : a.region])
}

output "rendered" {
  description = "The policy as sent to AWS. ci-cd/scripts/detection_render_check.py compares it with the reviewed file."
  value       = { ai_opt_out = local.opt_out }
}
