# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

override_data {
  target = data.aws_region.current
  values = { region = "eu-central-1" }
}
override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "333333333333" }
}

variables {
  environment      = "dev"
  region           = "eu-central-1"
  home_region      = "eu-central-1"
  copy_regions     = ["eu-west-1", "us-east-1"]
  account_id       = "333333333333"
  core_account_ids = ["111111111111", "222222222222"]
}

run "other_region" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  expect_failures = [aws_ecr_repository.this]
}

run "other_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "444444444444" }
  }
  expect_failures = [aws_ecr_repository.this]
}

run "unknown_environment" {
  command = plan
  variables {
    environment = "test"
  }
  expect_failures = [var.environment]
}

run "region_neither_home_nor_copy" {
  command = plan
  variables {
    region = "eu-north-1"
  }
  expect_failures = [var.region]
}

run "home_region_not_approved" {
  command = plan
  variables {
    home_region = "eu-west-2"
    region      = "eu-west-1"
  }
  expect_failures = [var.home_region]
}

run "copy_region_not_approved" {
  command = plan
  variables {
    copy_regions = ["eu-west-1", "ap-south-1"]
  }
  expect_failures = [var.copy_regions]
}

run "home_region_among_copies" {
  command = plan
  variables {
    copy_regions = ["eu-central-1"]
  }
  expect_failures = [var.copy_regions]
}

run "account_id_malformed" {
  command = plan
  variables {
    account_id = "33333333333"
  }
  expect_failures = [var.account_id]
}

run "no_core_account" {
  command = plan
  variables {
    core_account_ids = []
  }
  expect_failures = [var.core_account_ids]
}

run "core_account_malformed" {
  command = plan
  variables {
    core_account_ids = ["*"]
  }
  expect_failures = [var.core_account_ids]
}

run "ci_account_among_core" {
  command = plan
  variables {
    core_account_ids = ["111111111111", "333333333333"]
  }
  expect_failures = [var.core_account_ids]
}
