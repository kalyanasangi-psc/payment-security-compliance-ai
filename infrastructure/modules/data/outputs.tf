output "addresses" {
  description = "Host name of each database. Clients check it against the server's certificate (sslmode=verify-full). The address stands for a name, not for a database: only because no name is used twice does it tell a restored copy from the original."
  value       = { for db, instance in aws_db_instance.this : db => instance.address }
}

output "port" {
  description = "Port of both databases."
  value       = local.port
}

output "client_security_group_ids" {
  description = "For the workloads listed in infrastructure/README.md and for nobody else (ADR-0021): business for Core and the programs around its database, checkpoint for the AI service."
  value       = { for db, group in aws_security_group.client : db => group.id }
}

output "database_arns" {
  description = "For modules/data-copy in the second region."
  value       = { for db, instance in aws_db_instance.this : db => instance.arn }
}

output "resource_ids" {
  description = "AWS's own id of each database. It stays when the instance is renamed, and a copy should get another one (to confirm in the dev account)."
  value       = { for db, instance in aws_db_instance.this : db => instance.resource_id }
}

output "master_secret_arns" {
  description = "Where AWS keeps the emergency password of each database. The address only, never the value."
  value       = { for db, instance in aws_db_instance.this : db => one(instance.master_user_secret[*].secret_arn) }
}
