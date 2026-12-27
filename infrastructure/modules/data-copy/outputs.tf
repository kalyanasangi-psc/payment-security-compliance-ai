output "replication_ids" {
  description = "The copied backups of each database, for the restore procedure and alarm D-07."
  value       = { for db, copy in aws_db_instance_automated_backups_replication.this : db => copy.id }
}
