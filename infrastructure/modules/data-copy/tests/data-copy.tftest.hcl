# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

override_data {
  target = data.aws_region.current
  values = { region = "eu-west-1" }
}
override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "111111111111" }
}

variables {
  cell             = "cell-1"
  environment      = "dev"
  geography        = "eu"
  primary_region   = "eu-central-1"
  region           = "eu-west-1"
  account_id       = "111111111111"
  database_arns    = { business = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-dev-business-g1", checkpoint = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-dev-checkpoint-g2" }
  database_key_arn = "arn:aws:kms:eu-west-1:111111111111:key/00000000-0000-0000-0000-000000000000"
}

# Plans only: the copies carry prevent_destroy, which a test's clean-up would run into.
run "dev" {
  command = plan
  variables {
    environment   = "dev"
    database_arns = { business = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-dev-business-g1", checkpoint = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-dev-checkpoint-g2" }
  }
  assert {
    condition     = { for db, c in aws_db_instance_automated_backups_replication.this : db => c.source_db_instance_arn } == { for db in ["business", "checkpoint"] : db => "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-dev-${db}-g${db == "business" ? 1 : 2}" }
    error_message = "The backups of both databases are copied."
  }
  assert {
    condition     = alltrue([for c in values(aws_db_instance_automated_backups_replication.this) : c.kms_key_id == var.database_key_arn && c.retention_period == 35])
    error_message = "Encrypted with the second region's key and kept for 35 days."
  }
}

run "staging" {
  command = plan
  variables {
    environment   = "staging"
    database_arns = { business = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-staging-business-g1", checkpoint = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-staging-checkpoint-g2" }
  }
  assert {
    condition     = { for db, c in aws_db_instance_automated_backups_replication.this : db => c.source_db_instance_arn } == { for db in ["business", "checkpoint"] : db => "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-staging-${db}-g${db == "business" ? 1 : 2}" }
    error_message = "The backups of both databases are copied."
  }
  assert {
    condition     = alltrue([for c in values(aws_db_instance_automated_backups_replication.this) : c.kms_key_id == var.database_key_arn && c.retention_period == 35])
    error_message = "Encrypted with the second region's key and kept for 35 days."
  }
}

run "prod" {
  command = plan
  variables {
    environment   = "prod"
    database_arns = { business = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-prod-business-g1", checkpoint = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-prod-checkpoint-g2" }
  }
  assert {
    condition     = { for db, c in aws_db_instance_automated_backups_replication.this : db => c.source_db_instance_arn } == { for db in ["business", "checkpoint"] : db => "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-prod-${db}-g${db == "business" ? 1 : 2}" }
    error_message = "The backups of both databases are copied."
  }
  assert {
    condition     = alltrue([for c in values(aws_db_instance_automated_backups_replication.this) : c.kms_key_id == var.database_key_arn && c.retention_period == 35])
    error_message = "Encrypted with the second region's key and kept for 35 days."
  }
}
