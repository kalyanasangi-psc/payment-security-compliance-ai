# The two databases of a cell (ADR-0021 rev 2, ADR-0024 rev 5): RDS for PostgreSQL, one instance for business
# data and one for the AI service's checkpoints, each with a standby in another zone.
#
# Not here: database roles and what they may do, which need a connection; the copy of the backups in the
# second region (modules/data-copy); and psc.cluster_id, because RDS takes only settings it knows
# (ADR-0017). Every environment gets the same protection; only the size differs.

data "aws_region" "current" {}
data "aws_caller_identity" "current" {}

locals {
  name_prefix = "psc-${var.cell}-${var.environment}"
  tags = {
    "psc:cell" = var.cell
    "psc:unit" = "data"
    "psc:env"  = var.environment
  }

  databases = toset(["business", "checkpoint"])
  names     = { for db in local.databases : db => "${local.name_prefix}-${db}" }
  # The audit programs tell databases apart by their address, which AWS builds from this name. A restored
  # database gets the next generation, so that it never takes over the name of the one it replaces.
  identifiers = { for db in local.databases : db => "${local.names[db]}-g${var.generations[db]}" }
  settings    = jsondecode(file("${path.module}/../../policies/database/parameters.json"))
  port        = 5432

  # RDS writes to these names and would create the groups itself, without an end to the retention.
  # iam-db-auth-error says why a login with an AWS role was refused.
  logs = {
    business   = ["postgresql", "upgrade", "iam-db-auth-error"]
    checkpoint = ["postgresql", "upgrade"]
  }
  log_groups = merge([
    for db in local.databases : { for log in local.logs[db] : "${db}-${log}" => "/aws/rds/instance/${local.identifiers[db]}/${log}" }
  ]...)
}

resource "aws_db_subnet_group" "this" {
  for_each = local.databases

  name        = local.names[each.key]
  description = "The ${each.key} database's own subnets"
  subnet_ids  = values(var.subnet_ids[each.key])
  tags        = merge(local.tags, { Name = local.names[each.key] })
}

# Whoever carries the client group may open a connection. README.md lists the workloads that may.
resource "aws_security_group" "client" {
  for_each = local.databases

  name        = "${local.names[each.key]}-client"
  description = "May connect to the ${each.key} database"
  vpc_id      = var.vpc_id
  tags        = merge(local.tags, { Name = "${local.names[each.key]}-client" })
}

resource "aws_security_group" "database" {
  for_each = local.databases

  name        = local.names[each.key]
  description = "The ${each.key} database"
  vpc_id      = var.vpc_id
  tags        = merge(local.tags, { Name = local.names[each.key] })
}

resource "aws_vpc_security_group_ingress_rule" "database_from_client" {
  for_each = local.databases

  security_group_id            = aws_security_group.database[each.key].id
  referenced_security_group_id = aws_security_group.client[each.key].id
  description                  = "PostgreSQL from the ${each.key} clients"
  ip_protocol                  = "tcp"
  from_port                    = local.port
  to_port                      = local.port
  tags                         = local.tags
}

resource "aws_vpc_security_group_egress_rule" "client_to_database" {
  for_each = local.databases

  security_group_id            = aws_security_group.client[each.key].id
  referenced_security_group_id = aws_security_group.database[each.key].id
  description                  = "PostgreSQL to the ${each.key} database"
  ip_protocol                  = "tcp"
  from_port                    = local.port
  to_port                      = local.port
  tags                         = local.tags
}

# A rule added by hand is removed by the next apply. The database itself opens no connection.
resource "aws_vpc_security_group_rules_exclusive" "database" {
  for_each = local.databases

  security_group_id = aws_security_group.database[each.key].id
  ingress_rule_ids  = [aws_vpc_security_group_ingress_rule.database_from_client[each.key].id]
  egress_rule_ids   = []
}

resource "aws_db_parameter_group" "this" {
  for_each = local.databases

  name        = "${local.names[each.key]}-${local.settings.family}"
  family      = local.settings.family
  description = "Settings of the ${each.key} database, from policies/database/parameters.json"
  tags        = merge(local.tags, { Name = local.names[each.key] })

  dynamic "parameter" {
    for_each = local.settings.parameters
    content {
      name  = parameter.key
      value = parameter.value
      # Some take effect only at a start. All wait for one, so a change never runs half applied.
      apply_method = "pending-reboot"
    }
  }

  # A new major version needs a new group while the old one is still in use.
  lifecycle {
    create_before_destroy = true
  }
}

resource "aws_cloudwatch_log_group" "this" {
  for_each = local.log_groups

  name              = each.value
  retention_in_days = 365 # NFR-SEC-12
  skip_destroy      = true
  tags              = merge(local.tags, { Name = each.value })

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_db_instance" "this" {
  for_each   = local.databases
  depends_on = [aws_cloudwatch_log_group.this, aws_vpc_security_group_rules_exclusive.database]

  identifier               = local.identifiers[each.key]
  engine                   = "postgres"
  engine_version           = local.settings.engine_version
  engine_lifecycle_support = "open-source-rds-extended-support-disabled"
  # A new version is a reviewed change, tried in the tests first.
  auto_minor_version_upgrade  = false
  allow_major_version_upgrade = false
  apply_immediately           = false
  parameter_group_name        = aws_db_parameter_group.this[each.key].name

  instance_class        = var.sizes[each.key].instance_class
  storage_type          = "gp3"
  allocated_storage     = var.sizes[each.key].storage_gb
  max_allocated_storage = var.sizes[each.key].max_storage_gb
  storage_encrypted     = true
  kms_key_id            = var.database_key_arn
  multi_az              = true

  db_subnet_group_name   = aws_db_subnet_group.this[each.key].name
  vpc_security_group_ids = [aws_security_group.database[each.key].id]
  publicly_accessible    = false
  port                   = local.port
  ca_cert_identifier     = "rds-ca-rsa2048-g1" # the one AWS offers in every region

  # For the setup job and emergencies only. AWS creates and changes the password, and it never enters our state.
  username                    = "psc_master"
  manage_master_user_password = true
  # Every program of Core logs in with its AWS role (ADR-0024 rev 6). How the AI service does is not decided.
  iam_database_authentication_enabled = each.key == "business"

  backup_retention_period   = 35 # the most AWS allows, and our limit for deletion (ADR-0024)
  backup_window             = "01:00-02:00"
  maintenance_window        = "sun:03:00-sun:04:00"
  copy_tags_to_snapshot     = true
  delete_automated_backups  = false
  deletion_protection       = true
  skip_final_snapshot       = false
  final_snapshot_identifier = "${local.identifiers[each.key]}-final"

  enabled_cloudwatch_logs_exports = local.logs[each.key]
  # It stores the text of queries.
  performance_insights_enabled = false
  database_insights_mode       = "standard"
  tags                         = merge(local.tags, { Name = local.identifiers[each.key] })

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = data.aws_region.current.region == var.region
      error_message = "The provider is configured for another region than the cell's."
    }
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.account_id
      error_message = "The provider's credentials belong to another account than the cell's."
    }
  }
}
