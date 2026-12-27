output "regions" {
  description = "Regions in which the security account manages GuardDuty. Must equal the output of modules/guardduty."
  value       = sort([for a in aws_guardduty_organization_admin_account.this : a.region])
}

output "security_hub_regions" {
  description = "Regions whose settings Security Hub checks. Must equal the output of modules/security-hub."
  value       = sort(var.security_hub_regions)
}

output "organization_root_id" {
  description = "Input of modules/security-hub."
  value       = data.aws_organizations_organization.current.roots[0].id
}

output "rendered" {
  description = "The policies as sent to AWS. ci-cd/scripts/detection_render_check.py compares them with the reviewed files."
  value       = { ai_opt_out = local.opt_out, security_hub_plan = local.hub_plan }
}
