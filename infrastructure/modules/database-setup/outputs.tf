output "role_arn" {
  description = "Role of the job's pods."
  value       = aws_iam_role.this.arn
}
