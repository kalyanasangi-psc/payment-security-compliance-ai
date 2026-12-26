output "rendered_policy" {
  description = "The SCP as sent to AWS. ci-cd/scripts/scp_render_check.py compares it with the reviewed template."
  value       = local.policy
  precondition {
    condition     = !strcontains(local.policy, "$${")
    error_message = "The policy still contains a placeholder."
  }
}
