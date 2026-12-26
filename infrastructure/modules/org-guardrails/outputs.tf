output "rendered_policies" {
  description = "The SCPs as sent to AWS, by name. ci-cd/scripts/scp_render_check.py compares them with the reviewed templates."
  value       = local.policies
  precondition {
    condition     = !strcontains(replace(jsonencode(local.policies), "$${aws:PrincipalAccount}", ""), "$${")
    error_message = "A policy still contains a placeholder."
  }
}
