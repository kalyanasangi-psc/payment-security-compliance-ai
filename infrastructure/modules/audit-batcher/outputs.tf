output "role_arn" {
  description = "Role of the audit batcher's pods."
  value       = aws_iam_role.this.arn
}
