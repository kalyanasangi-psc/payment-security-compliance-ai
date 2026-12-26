# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

override_data {
  target = data.aws_region.current
  values = { region = "eu-north-1" }
}
override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "444444444444" }
}

variables {
  geography              = "eu"
  region                 = "eu-north-1"
  cell_regions           = ["eu-central-1", "eu-west-1"]
  log_archive_account_id = "444444444444"
  name_suffix            = "a1b2c3d4"
  cell                   = "cell-1"
  environment            = "prod"
  core_account_id        = "111111111111"
  current_epoch          = "0"
}

run "geography_not_approved" {
  command = plan
  variables {
    geography = "in"
  }
  expect_failures = [var.geography]
}

run "region_not_approved" {
  command = plan
  variables {
    region = "ap-south-1"
  }
  expect_failures = [var.region]
}

run "region_of_another_geography" {
  command = plan
  variables {
    region = "us-east-1"
  }
  expect_failures = [var.region]
}

run "region_of_the_cell" {
  command = plan
  variables {
    region = "eu-central-1"
  }
  expect_failures = [var.region]
}

run "only_one_cell_region" {
  command = plan
  variables {
    cell_regions = ["eu-central-1"]
  }
  expect_failures = [var.cell_regions]
}

run "log_archive_malformed" {
  command = plan
  variables {
    log_archive_account_id = "*"
  }
  expect_failures = [var.log_archive_account_id]
}

run "suffix_malformed" {
  command = plan
  variables {
    name_suffix = "12345678"
  }
  expect_failures = [var.name_suffix]
}

run "cell_malformed" {
  command = plan
  variables {
    cell = "cell"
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

run "core_malformed" {
  command = plan
  variables {
    core_account_id = "*"
  }
  expect_failures = [var.core_account_id]
}

run "core_is_the_log_archive" {
  command = plan
  variables {
    core_account_id = "444444444444"
  }
  expect_failures = [var.core_account_id]
}

run "epoch_with_zeros" {
  command = plan
  variables {
    current_epoch = "0001"
  }
  expect_failures = [var.current_epoch]
}

run "epoch_too_high" {
  command = plan
  variables {
    current_epoch = "10000"
  }
  expect_failures = [var.current_epoch]
}

run "epoch_with_a_star" {
  command = plan
  variables {
    current_epoch = "*"
  }
  expect_failures = [var.current_epoch]
}

run "epoch_empty" {
  command = plan
  variables {
    current_epoch = ""
  }
  expect_failures = [var.current_epoch]
}

run "other_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [aws_s3_bucket.this]
}

run "other_region" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  expect_failures = [aws_s3_bucket.this]
}
