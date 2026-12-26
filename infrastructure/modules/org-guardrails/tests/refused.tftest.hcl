# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "555555555555" }
}
override_data {
  target = data.aws_organizations_organization.current
  values = {
    master_account_id = "555555555555"
    accounts          = [{ id = "555555555555", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "333333333333", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }]
  }
}

variables {
  environment           = "dev"
  management_account_id = "555555555555"
  ci_account_id         = "333333333333"
  registry_regions      = ["eu-west-1", "eu-central-1"]
}

run "other_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "444444444444" }
  }
  expect_failures = [aws_organizations_policy.ci_account]
}

run "not_the_management_account" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = { master_account_id = "666666666666", accounts = [{ id = "333333333333", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }] }
  }
  expect_failures = [aws_organizations_policy.ci_account]
}

run "ci_account_outside_the_organisation" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = { master_account_id = "555555555555", accounts = [{ id = "555555555555", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }] }
  }
  expect_failures = [aws_organizations_policy.ci_account]
}

run "ci_is_the_management_account" {
  command = plan
  variables {
    ci_account_id = "555555555555"
  }
  expect_failures = [var.ci_account_id]
}

run "ci_account_malformed" {
  command = plan
  variables {
    ci_account_id = "*"
  }
  expect_failures = [var.ci_account_id]
}

run "management_account_malformed" {
  command = plan
  variables {
    management_account_id = "5555"
  }
  expect_failures = [var.management_account_id]
}

run "no_region" {
  command = plan
  variables {
    registry_regions = []
  }
  expect_failures = [var.registry_regions]
}

run "region_not_approved" {
  command = plan
  variables {
    registry_regions = ["eu-central-1", "ap-south-1"]
  }
  expect_failures = [var.registry_regions]
}

run "unknown_environment" {
  command = plan
  variables {
    environment = "test"
  }
  expect_failures = [var.environment]
}
