output "security_hub_regions" {
  description = "Regions whose settings are checked. Must equal the output of modules/org-detection."
  value       = sort(concat([var.home_region], tolist(aws_securityhub_finding_aggregator.this.specified_regions)))
}

output "rendered" {
  description = "Rule, message and checks as sent to AWS. ci-cd/scripts/detection_render_check.py compares them with the reviewed file."
  value = {
    pattern   = local.pattern
    message   = local.message
    standards = local.standards
    off       = local.off
  }
}
