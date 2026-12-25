output "repository_urls" {
  description = "Address of each repository in this region. modules/parser takes the one of psc-parser with a digest: <address>@sha256:<digest>."
  value       = { for name, _ in aws_ecr_repository.this : name => "${var.account_id}.dkr.ecr.${var.region}.amazonaws.com/${name}" }
}

output "rendered_policies" {
  description = "Repository policies as sent to AWS. ci-cd/scripts/ecr_render_check.py compares them with the reviewed templates."
  value       = local.policies
  precondition {
    condition     = !anytrue([for p in values(local.policies) : strcontains(p, "$${")])
    error_message = "A repository policy still contains a placeholder."
  }
}
