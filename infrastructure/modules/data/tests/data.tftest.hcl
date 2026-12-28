# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

override_data {
  target = data.aws_region.current
  values = { region = "eu-central-1" }
}
override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "111111111111" }
}
override_resource {
  target = aws_security_group.client["business"]
  values = { id = "sg-client-business" }
}
override_resource {
  target = aws_security_group.client["checkpoint"]
  values = { id = "sg-client-checkpoint" }
}
override_resource {
  target = aws_security_group.database["business"]
  values = { id = "sg-database-business" }
}
override_resource {
  target = aws_security_group.database["checkpoint"]
  values = { id = "sg-database-checkpoint" }
}

variables {
  cell             = "cell-1"
  environment      = "dev"
  geography        = "eu"
  region           = "eu-central-1"
  account_id       = "111111111111"
  vpc_id           = "vpc-00000000000000001"
  database_key_arn = "arn:aws:kms:eu-central-1:111111111111:key/00000000-0000-0000-0000-000000000000"
  subnet_ids = {
    business   = { a = "subnet-0000000000000000a", b = "subnet-0000000000000000b", c = "subnet-0000000000000000c" }
    checkpoint = { a = "subnet-0000000000000001a", b = "subnet-0000000000000001b", c = "subnet-0000000000000001c" }
  }
  generations = { business = 1, checkpoint = 2 }
  sizes = {
    business   = { instance_class = "db.t4g.medium", storage_gb = 50, max_storage_gb = 200 }
    checkpoint = { instance_class = "db.t4g.large", storage_gb = 20, max_storage_gb = 100 }
  }
}

# Plans only: the databases carry prevent_destroy, which a test's clean-up would run into.
run "dev" {
  command = plan
  variables {
    environment = "dev"
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => i.identifier } == { business = "psc-cell-1-dev-business-g1", checkpoint = "psc-cell-1-dev-checkpoint-g2" }
    error_message = "Two databases, each with its generation in the name."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.engine == "postgres" && i.engine_version == "18.7" && !i.auto_minor_version_upgrade && !i.allow_major_version_upgrade && !i.apply_immediately && i.engine_lifecycle_support == "open-source-rds-extended-support-disabled"])
    error_message = "The tested PostgreSQL version, changed by review only."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.storage_encrypted && i.kms_key_id == var.database_key_arn && i.storage_type == "gp3" && i.multi_az])
    error_message = "Encrypted with the cell database key, with a standby in another zone."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : !i.publicly_accessible && i.port == 5432 && i.ca_cert_identifier == "rds-ca-rsa2048-g1"])
    error_message = "Not reachable from the internet."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => i.iam_database_authentication_enabled } == { business = true, checkpoint = false }
    error_message = "Login with an AWS role is for the business database only."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => toset(i.enabled_cloudwatch_logs_exports) } == { business = toset(["postgresql", "upgrade", "iam-db-auth-error"]), checkpoint = toset(["postgresql", "upgrade"]) }
    error_message = "These logs and no other leave the databases."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.username == "psc_master" && i.manage_master_user_password])
    error_message = "AWS keeps the emergency password."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.backup_retention_period == 35 && !i.delete_automated_backups && i.deletion_protection && !i.skip_final_snapshot && i.copy_tags_to_snapshot && i.final_snapshot_identifier == "${i.identifier}-final"])
    error_message = "Backups for 35 days that outlive the instance, and protection against deletion."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : !i.performance_insights_enabled && i.database_insights_mode == "standard" && coalesce(i.monitoring_interval, 0) == 0])
    error_message = "The logs are exported, and no service stores the text of queries."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => [i.instance_class, i.allocated_storage, i.max_allocated_storage] } == { business = ["db.t4g.medium", 50, 200], checkpoint = ["db.t4g.large", 20, 100] }
    error_message = "Each database has its own size."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => [i.db_subnet_group_name, i.parameter_group_name] } == { for db in ["business", "checkpoint"] : db => ["psc-cell-1-dev-${db}", "psc-cell-1-dev-${db}-postgres18"] }
    error_message = "Each database uses its own subnets and settings."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => i.vpc_security_group_ids } == { business = toset(["sg-database-business"]), checkpoint = toset(["sg-database-checkpoint"]) }
    error_message = "Each database has its own security group and no other."
  }
  assert {
    condition     = { for db, g in aws_db_subnet_group.this : db => g.subnet_ids } == { for db in ["business", "checkpoint"] : db => toset(values(var.subnet_ids[db])) }
    error_message = "Each subnet group holds the subnets of its own database."
  }
  assert {
    condition     = { for db, r in aws_vpc_security_group_ingress_rule.database_from_client : db => [r.security_group_id, r.referenced_security_group_id] } == { for db in ["business", "checkpoint"] : db => ["sg-database-${db}", "sg-client-${db}"] }
    error_message = "A database admits its own clients only."
  }
  assert {
    condition     = { for db, r in aws_vpc_security_group_egress_rule.client_to_database : db => [r.security_group_id, r.referenced_security_group_id] } == { for db in ["business", "checkpoint"] : db => ["sg-client-${db}", "sg-database-${db}"] }
    error_message = "Clients reach their own database only."
  }
  assert {
    condition     = alltrue([for r in concat(values(aws_vpc_security_group_ingress_rule.database_from_client), values(aws_vpc_security_group_egress_rule.client_to_database)) : r.ip_protocol == "tcp" && r.from_port == 5432 && r.to_port == 5432 && r.cidr_ipv4 == null && r.cidr_ipv6 == null && r.prefix_list_id == null])
    error_message = "The rules open one port and name no address range."
  }
  assert {
    condition     = { for db, r in aws_vpc_security_group_rules_exclusive.database : db => [r.security_group_id, length(r.ingress_rule_ids), length(r.egress_rule_ids)] } == { for db in ["business", "checkpoint"] : db => ["sg-database-${db}", 1, 0] }
    error_message = "No other rule on a database, and no way out."
  }
  assert {
    condition = alltrue([for g in values(aws_db_parameter_group.this) : g.family == "postgres18" && { for p in g.parameter : p.name => p.value } == {
      "idle_in_transaction_session_timeout" = "60000", "log_connections" = "1", "log_disconnections" = "1", "log_error_verbosity" = "terse",
      "log_min_duration_sample"             = "-1", "log_min_duration_statement" = "-1", "log_min_error_statement" = "panic", "log_min_messages" = "log",
      "log_parameter_max_length"            = "0", "log_parameter_max_length_on_error" = "0", "log_statement" = "none", "max_prepared_transactions" = "0",
      "password_encryption"                 = "scram-sha-256", "pgaudit.log" = "ddl,role", "pgaudit.log_parameter" = "0", "rds.accepted_password_auth_method" = "scram",
      "rds.force_ssl"                       = "1", "shared_preload_libraries" = "pgaudit", "ssl_min_protocol_version" = "TLSv1.2", "track_commit_timestamp" = "1"
    } && alltrue([for p in g.parameter : p.apply_method == "pending-reboot"])])
    error_message = "Both databases have the reviewed settings."
  }
  assert {
    condition     = { for k, g in aws_cloudwatch_log_group.this : k => g.name } == merge(concat([for db in ["business", "checkpoint"] : { for log in ["postgresql", "upgrade"] : "${db}-${log}" => "/aws/rds/instance/psc-cell-1-dev-${db}-g${var.generations[db]}/${log}" }], [{ "business-iam-db-auth-error" = "/aws/rds/instance/psc-cell-1-dev-business-g${var.generations.business}/iam-db-auth-error" }])...) && alltrue([for g in values(aws_cloudwatch_log_group.this) : g.retention_in_days == 365 && g.skip_destroy])
    error_message = "The logs stay a year, in the groups RDS writes to."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.tags["psc:cell"] == "cell-1" && i.tags["psc:unit"] == "data" && i.tags["psc:env"] == "dev"])
    error_message = "The databases carry the psc tags."
  }
}

run "staging" {
  command = plan
  variables {
    environment = "staging"
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => i.identifier } == { business = "psc-cell-1-staging-business-g1", checkpoint = "psc-cell-1-staging-checkpoint-g2" }
    error_message = "Two databases, each with its generation in the name."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.engine == "postgres" && i.engine_version == "18.7" && !i.auto_minor_version_upgrade && !i.allow_major_version_upgrade && !i.apply_immediately && i.engine_lifecycle_support == "open-source-rds-extended-support-disabled"])
    error_message = "The tested PostgreSQL version, changed by review only."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.storage_encrypted && i.kms_key_id == var.database_key_arn && i.storage_type == "gp3" && i.multi_az])
    error_message = "Encrypted with the cell database key, with a standby in another zone."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : !i.publicly_accessible && i.port == 5432 && i.ca_cert_identifier == "rds-ca-rsa2048-g1"])
    error_message = "Not reachable from the internet."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => i.iam_database_authentication_enabled } == { business = true, checkpoint = false }
    error_message = "Login with an AWS role is for the business database only."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => toset(i.enabled_cloudwatch_logs_exports) } == { business = toset(["postgresql", "upgrade", "iam-db-auth-error"]), checkpoint = toset(["postgresql", "upgrade"]) }
    error_message = "These logs and no other leave the databases."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.username == "psc_master" && i.manage_master_user_password])
    error_message = "AWS keeps the emergency password."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.backup_retention_period == 35 && !i.delete_automated_backups && i.deletion_protection && !i.skip_final_snapshot && i.copy_tags_to_snapshot && i.final_snapshot_identifier == "${i.identifier}-final"])
    error_message = "Backups for 35 days that outlive the instance, and protection against deletion."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : !i.performance_insights_enabled && i.database_insights_mode == "standard" && coalesce(i.monitoring_interval, 0) == 0])
    error_message = "The logs are exported, and no service stores the text of queries."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => [i.instance_class, i.allocated_storage, i.max_allocated_storage] } == { business = ["db.t4g.medium", 50, 200], checkpoint = ["db.t4g.large", 20, 100] }
    error_message = "Each database has its own size."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => [i.db_subnet_group_name, i.parameter_group_name] } == { for db in ["business", "checkpoint"] : db => ["psc-cell-1-staging-${db}", "psc-cell-1-staging-${db}-postgres18"] }
    error_message = "Each database uses its own subnets and settings."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => i.vpc_security_group_ids } == { business = toset(["sg-database-business"]), checkpoint = toset(["sg-database-checkpoint"]) }
    error_message = "Each database has its own security group and no other."
  }
  assert {
    condition     = { for db, g in aws_db_subnet_group.this : db => g.subnet_ids } == { for db in ["business", "checkpoint"] : db => toset(values(var.subnet_ids[db])) }
    error_message = "Each subnet group holds the subnets of its own database."
  }
  assert {
    condition     = { for db, r in aws_vpc_security_group_ingress_rule.database_from_client : db => [r.security_group_id, r.referenced_security_group_id] } == { for db in ["business", "checkpoint"] : db => ["sg-database-${db}", "sg-client-${db}"] }
    error_message = "A database admits its own clients only."
  }
  assert {
    condition     = { for db, r in aws_vpc_security_group_egress_rule.client_to_database : db => [r.security_group_id, r.referenced_security_group_id] } == { for db in ["business", "checkpoint"] : db => ["sg-client-${db}", "sg-database-${db}"] }
    error_message = "Clients reach their own database only."
  }
  assert {
    condition     = alltrue([for r in concat(values(aws_vpc_security_group_ingress_rule.database_from_client), values(aws_vpc_security_group_egress_rule.client_to_database)) : r.ip_protocol == "tcp" && r.from_port == 5432 && r.to_port == 5432 && r.cidr_ipv4 == null && r.cidr_ipv6 == null && r.prefix_list_id == null])
    error_message = "The rules open one port and name no address range."
  }
  assert {
    condition     = { for db, r in aws_vpc_security_group_rules_exclusive.database : db => [r.security_group_id, length(r.ingress_rule_ids), length(r.egress_rule_ids)] } == { for db in ["business", "checkpoint"] : db => ["sg-database-${db}", 1, 0] }
    error_message = "No other rule on a database, and no way out."
  }
  assert {
    condition = alltrue([for g in values(aws_db_parameter_group.this) : g.family == "postgres18" && { for p in g.parameter : p.name => p.value } == {
      "idle_in_transaction_session_timeout" = "60000", "log_connections" = "1", "log_disconnections" = "1", "log_error_verbosity" = "terse",
      "log_min_duration_sample"             = "-1", "log_min_duration_statement" = "-1", "log_min_error_statement" = "panic", "log_min_messages" = "log",
      "log_parameter_max_length"            = "0", "log_parameter_max_length_on_error" = "0", "log_statement" = "none", "max_prepared_transactions" = "0",
      "password_encryption"                 = "scram-sha-256", "pgaudit.log" = "ddl,role", "pgaudit.log_parameter" = "0", "rds.accepted_password_auth_method" = "scram",
      "rds.force_ssl"                       = "1", "shared_preload_libraries" = "pgaudit", "ssl_min_protocol_version" = "TLSv1.2", "track_commit_timestamp" = "1"
    } && alltrue([for p in g.parameter : p.apply_method == "pending-reboot"])])
    error_message = "Both databases have the reviewed settings."
  }
  assert {
    condition     = { for k, g in aws_cloudwatch_log_group.this : k => g.name } == merge(concat([for db in ["business", "checkpoint"] : { for log in ["postgresql", "upgrade"] : "${db}-${log}" => "/aws/rds/instance/psc-cell-1-staging-${db}-g${var.generations[db]}/${log}" }], [{ "business-iam-db-auth-error" = "/aws/rds/instance/psc-cell-1-staging-business-g${var.generations.business}/iam-db-auth-error" }])...) && alltrue([for g in values(aws_cloudwatch_log_group.this) : g.retention_in_days == 365 && g.skip_destroy])
    error_message = "The logs stay a year, in the groups RDS writes to."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.tags["psc:cell"] == "cell-1" && i.tags["psc:unit"] == "data" && i.tags["psc:env"] == "staging"])
    error_message = "The databases carry the psc tags."
  }
}

run "prod" {
  command = plan
  variables {
    environment = "prod"
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => i.identifier } == { business = "psc-cell-1-prod-business-g1", checkpoint = "psc-cell-1-prod-checkpoint-g2" }
    error_message = "Two databases, each with its generation in the name."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.engine == "postgres" && i.engine_version == "18.7" && !i.auto_minor_version_upgrade && !i.allow_major_version_upgrade && !i.apply_immediately && i.engine_lifecycle_support == "open-source-rds-extended-support-disabled"])
    error_message = "The tested PostgreSQL version, changed by review only."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.storage_encrypted && i.kms_key_id == var.database_key_arn && i.storage_type == "gp3" && i.multi_az])
    error_message = "Encrypted with the cell database key, with a standby in another zone."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : !i.publicly_accessible && i.port == 5432 && i.ca_cert_identifier == "rds-ca-rsa2048-g1"])
    error_message = "Not reachable from the internet."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => i.iam_database_authentication_enabled } == { business = true, checkpoint = false }
    error_message = "Login with an AWS role is for the business database only."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => toset(i.enabled_cloudwatch_logs_exports) } == { business = toset(["postgresql", "upgrade", "iam-db-auth-error"]), checkpoint = toset(["postgresql", "upgrade"]) }
    error_message = "These logs and no other leave the databases."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.username == "psc_master" && i.manage_master_user_password])
    error_message = "AWS keeps the emergency password."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.backup_retention_period == 35 && !i.delete_automated_backups && i.deletion_protection && !i.skip_final_snapshot && i.copy_tags_to_snapshot && i.final_snapshot_identifier == "${i.identifier}-final"])
    error_message = "Backups for 35 days that outlive the instance, and protection against deletion."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : !i.performance_insights_enabled && i.database_insights_mode == "standard" && coalesce(i.monitoring_interval, 0) == 0])
    error_message = "The logs are exported, and no service stores the text of queries."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => [i.instance_class, i.allocated_storage, i.max_allocated_storage] } == { business = ["db.t4g.medium", 50, 200], checkpoint = ["db.t4g.large", 20, 100] }
    error_message = "Each database has its own size."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => [i.db_subnet_group_name, i.parameter_group_name] } == { for db in ["business", "checkpoint"] : db => ["psc-cell-1-prod-${db}", "psc-cell-1-prod-${db}-postgres18"] }
    error_message = "Each database uses its own subnets and settings."
  }
  assert {
    condition     = { for db, i in aws_db_instance.this : db => i.vpc_security_group_ids } == { business = toset(["sg-database-business"]), checkpoint = toset(["sg-database-checkpoint"]) }
    error_message = "Each database has its own security group and no other."
  }
  assert {
    condition     = { for db, g in aws_db_subnet_group.this : db => g.subnet_ids } == { for db in ["business", "checkpoint"] : db => toset(values(var.subnet_ids[db])) }
    error_message = "Each subnet group holds the subnets of its own database."
  }
  assert {
    condition     = { for db, r in aws_vpc_security_group_ingress_rule.database_from_client : db => [r.security_group_id, r.referenced_security_group_id] } == { for db in ["business", "checkpoint"] : db => ["sg-database-${db}", "sg-client-${db}"] }
    error_message = "A database admits its own clients only."
  }
  assert {
    condition     = { for db, r in aws_vpc_security_group_egress_rule.client_to_database : db => [r.security_group_id, r.referenced_security_group_id] } == { for db in ["business", "checkpoint"] : db => ["sg-client-${db}", "sg-database-${db}"] }
    error_message = "Clients reach their own database only."
  }
  assert {
    condition     = alltrue([for r in concat(values(aws_vpc_security_group_ingress_rule.database_from_client), values(aws_vpc_security_group_egress_rule.client_to_database)) : r.ip_protocol == "tcp" && r.from_port == 5432 && r.to_port == 5432 && r.cidr_ipv4 == null && r.cidr_ipv6 == null && r.prefix_list_id == null])
    error_message = "The rules open one port and name no address range."
  }
  assert {
    condition     = { for db, r in aws_vpc_security_group_rules_exclusive.database : db => [r.security_group_id, length(r.ingress_rule_ids), length(r.egress_rule_ids)] } == { for db in ["business", "checkpoint"] : db => ["sg-database-${db}", 1, 0] }
    error_message = "No other rule on a database, and no way out."
  }
  assert {
    condition = alltrue([for g in values(aws_db_parameter_group.this) : g.family == "postgres18" && { for p in g.parameter : p.name => p.value } == {
      "idle_in_transaction_session_timeout" = "60000", "log_connections" = "1", "log_disconnections" = "1", "log_error_verbosity" = "terse",
      "log_min_duration_sample"             = "-1", "log_min_duration_statement" = "-1", "log_min_error_statement" = "panic", "log_min_messages" = "log",
      "log_parameter_max_length"            = "0", "log_parameter_max_length_on_error" = "0", "log_statement" = "none", "max_prepared_transactions" = "0",
      "password_encryption"                 = "scram-sha-256", "pgaudit.log" = "ddl,role", "pgaudit.log_parameter" = "0", "rds.accepted_password_auth_method" = "scram",
      "rds.force_ssl"                       = "1", "shared_preload_libraries" = "pgaudit", "ssl_min_protocol_version" = "TLSv1.2", "track_commit_timestamp" = "1"
    } && alltrue([for p in g.parameter : p.apply_method == "pending-reboot"])])
    error_message = "Both databases have the reviewed settings."
  }
  assert {
    condition     = { for k, g in aws_cloudwatch_log_group.this : k => g.name } == merge(concat([for db in ["business", "checkpoint"] : { for log in ["postgresql", "upgrade"] : "${db}-${log}" => "/aws/rds/instance/psc-cell-1-prod-${db}-g${var.generations[db]}/${log}" }], [{ "business-iam-db-auth-error" = "/aws/rds/instance/psc-cell-1-prod-business-g${var.generations.business}/iam-db-auth-error" }])...) && alltrue([for g in values(aws_cloudwatch_log_group.this) : g.retention_in_days == 365 && g.skip_destroy])
    error_message = "The logs stay a year, in the groups RDS writes to."
  }
  assert {
    condition     = alltrue([for i in values(aws_db_instance.this) : i.tags["psc:cell"] == "cell-1" && i.tags["psc:unit"] == "data" && i.tags["psc:env"] == "prod"])
    error_message = "The databases carry the psc tags."
  }
}
