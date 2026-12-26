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
  environment            = "prod"
  management_account_id  = "555555555555"
  organization_id        = "o-a1b2c3d4e5"
  trail_name             = "psc-organisation"
  trail_region           = "eu-central-1"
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

run "staging_has_no_trail_of_its_own" {
  command = plan
  variables {
    environment = "staging"
  }
  expect_failures = [var.environment]
}

run "management_malformed" {
  command = plan
  variables {
    management_account_id = "*"
  }
  expect_failures = [var.management_account_id]
}

run "management_is_the_log_archive" {
  command = plan
  variables {
    management_account_id = "444444444444"
  }
  expect_failures = [var.management_account_id]
}

run "organisation_malformed" {
  command = plan
  variables {
    organization_id = "o-*"
  }
  expect_failures = [var.organization_id]
}

run "trail_with_a_star" {
  command = plan
  variables {
    trail_name = "psc-*"
  }
  expect_failures = [var.trail_name]
}

run "trail_region_not_approved" {
  command = plan
  variables {
    trail_region = "ap-south-1"
  }
  expect_failures = [var.trail_region]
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
