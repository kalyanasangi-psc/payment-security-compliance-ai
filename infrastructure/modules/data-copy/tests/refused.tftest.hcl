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

run "another_region" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  expect_failures = [aws_db_instance_automated_backups_replication.this]
}

run "another_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "222222222222" }
  }
  expect_failures = [aws_db_instance_automated_backups_replication.this]
}

run "copy_in_the_same_region" {
  command = plan
  variables {
    region           = "eu-central-1"
    database_key_arn = "arn:aws:kms:eu-central-1:111111111111:key/00000000-0000-0000-0000-000000000000"
  }
  expect_failures = [var.region]
}

run "copy_in_another_geography" {
  command = plan
  variables {
    region           = "us-east-1"
    database_key_arn = "arn:aws:kms:us-east-1:111111111111:key/00000000-0000-0000-0000-000000000000"
  }
  expect_failures = [var.region]
}

run "key_of_the_first_region" {
  command = plan
  variables {
    database_key_arn = "arn:aws:kms:eu-central-1:111111111111:key/00000000-0000-0000-0000-000000000000"
  }
  expect_failures = [var.database_key_arn]
}

run "databases_of_another_account" {
  command = plan
  variables {
    database_arns = { business = "arn:aws:rds:eu-central-1:222222222222:db:psc-cell-1-dev-business-g1", checkpoint = "arn:aws:rds:eu-central-1:222222222222:db:psc-cell-1-dev-checkpoint-g2" }
  }
  expect_failures = [var.database_arns]
}

run "databases_of_another_environment" {
  command = plan
  variables {
    database_arns = { business = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-prod-business-g1", checkpoint = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-prod-checkpoint-g2" }
  }
  expect_failures = [var.database_arns]
}

run "database_without_generation" {
  command = plan
  variables {
    database_arns = { business = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-dev-business", checkpoint = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-dev-checkpoint-g2" }
  }
  expect_failures = [var.database_arns]
}

run "the_same_database_twice" {
  command = plan
  variables {
    database_arns = { business = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-dev-business-g1", checkpoint = "arn:aws:rds:eu-central-1:111111111111:db:psc-cell-1-dev-business-g2" }
  }
  expect_failures = [var.database_arns]
}

run "first_region_of_another_geography" {
  command = plan
  variables {
    primary_region = "us-east-1"
    database_arns  = { business = "arn:aws:rds:us-east-1:111111111111:db:psc-cell-1-dev-business-g1", checkpoint = "arn:aws:rds:us-east-1:111111111111:db:psc-cell-1-dev-checkpoint-g2" }
  }
  expect_failures = [var.primary_region]
}

run "cell_malformed" {
  command = plan
  variables {
    cell = "one"
  }
  expect_failures = [var.cell]
}

run "unknown_environment" {
  command = plan
  variables {
    environment = "test"
  }
  expect_failures = [var.environment]
}

run "account_malformed" {
  command = plan
  variables {
    account_id = "1111"
  }
  expect_failures = [var.account_id]
}

run "geography_not_approved" {
  command = plan
  variables {
    geography = "me"
  }
  expect_failures = [var.geography]
}
