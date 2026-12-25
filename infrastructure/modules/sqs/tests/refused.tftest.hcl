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

variables {
  cell              = "cell-1"
  environment       = "dev"
  geography         = "eu"
  region            = "eu-central-1"
  account_id        = "111111111111"
  quarantine_bucket = "psc-cell-1-dev-quarantine-eu-central-1-a1b2c3d4"
  sqs_endpoint_ids  = ["vpce-0123456789abcdef0"]
}

run "other_region" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  expect_failures = [aws_sqs_queue.this]
}

run "other_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "222222222222" }
  }
  expect_failures = [aws_sqs_queue.this]
}

run "shared_cell" {
  command = plan
  variables {
    cell = "shared"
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

run "unknown_geography" {
  command = plan
  variables {
    geography = "mars"
  }
  expect_failures = [var.geography]
}

run "region_outside_geography" {
  command = plan
  variables {
    region            = "us-east-1"
    quarantine_bucket = "psc-cell-1-dev-quarantine-us-east-1-a1b2c3d4"
  }
  expect_failures = [var.region]
}

run "short_account" {
  command = plan
  variables {
    account_id = "1111"
  }
  expect_failures = [var.account_id]
}

run "bucket_of_another_cell" {
  command = plan
  variables {
    quarantine_bucket = "psc-cell-2-dev-quarantine-eu-central-1-a1b2c3d4"
  }
  expect_failures = [var.quarantine_bucket]
}

run "bucket_of_another_environment" {
  command = plan
  variables {
    quarantine_bucket = "psc-cell-1-prod-quarantine-eu-central-1-a1b2c3d4"
  }
  expect_failures = [var.quarantine_bucket]
}

run "evidence_bucket" {
  command = plan
  variables {
    quarantine_bucket = "psc-cell-1-dev-evidence-eu-central-1-a1b2c3d4"
  }
  expect_failures = [var.quarantine_bucket]
}

run "bucket_wildcard" {
  command = plan
  variables {
    quarantine_bucket = "psc-cell-1-dev-quarantine-eu-central-1-*"
  }
  expect_failures = [var.quarantine_bucket]
}

run "no_endpoint" {
  command = plan
  variables {
    sqs_endpoint_ids = []
  }
  expect_failures = [var.sqs_endpoint_ids]
}

run "endpoint_wildcard" {
  command = plan
  variables {
    sqs_endpoint_ids = ["vpce-*"]
  }
  expect_failures = [var.sqs_endpoint_ids]
}
