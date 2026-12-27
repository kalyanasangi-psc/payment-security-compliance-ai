# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "555555555555" }
}
override_data {
  target = data.aws_organizations_organization.current
  values = { master_account_id = "555555555555" }
}
override_data {
  target = data.aws_organizations_organizational_unit_descendant_accounts.platform
  values = { accounts = [{ id = "111111111111", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "222222222222", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "333333333333", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "444444444444", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "666666666666", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }] }
}

variables {
  environment            = "dev"
  management_account_id  = "555555555555"
  platform_unit_id       = "ou-abcd-12345678"
  ci_account_id          = "333333333333"
  log_archive_account_id = "444444444444"
  security_account_id    = "777777777777"
  core_accounts          = { "111111111111" = "eu-west-1", "222222222222" = "us-west-2" }
  other_accounts         = ["666666666666"]
  registry_regions       = ["eu-west-1", "eu-central-1"]
}

run "other_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "444444444444" }
  }
  expect_failures = [aws_organizations_policy.this]
}

run "not_the_management_account" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = { master_account_id = "666666666666" }
  }
  expect_failures = [aws_organizations_policy.this]
}

run "ci_account_outside_the_unit" {
  command = plan
  override_data {
    target = data.aws_organizations_organizational_unit_descendant_accounts.platform
    values = { accounts = [{ id = "111111111111", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "222222222222", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "444444444444", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "666666666666", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }] }
  }
  expect_failures = [aws_organizations_policy.this]
}

run "log_archive_outside_the_unit" {
  command = plan
  override_data {
    target = data.aws_organizations_organizational_unit_descendant_accounts.platform
    values = { accounts = [{ id = "111111111111", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "222222222222", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "333333333333", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "666666666666", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }] }
  }
  expect_failures = [aws_organizations_policy.this]
}

run "core_account_outside_the_unit" {
  command = plan
  override_data {
    target = data.aws_organizations_organizational_unit_descendant_accounts.platform
    values = { accounts = [{ id = "111111111111", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "333333333333", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "444444444444", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "666666666666", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }] }
  }
  expect_failures = [aws_organizations_policy.this]
}

run "ci_account_id_is_the_management_account" {
  command = plan
  variables {
    ci_account_id = "555555555555"
  }
  expect_failures = [var.ci_account_id]
}

run "ci_account_id_malformed" {
  command = plan
  variables {
    ci_account_id = "*"
  }
  expect_failures = [var.ci_account_id]
}

run "log_archive_account_id_is_the_management_account" {
  command = plan
  variables {
    log_archive_account_id = "555555555555"
  }
  expect_failures = [var.log_archive_account_id]
}

run "log_archive_account_id_malformed" {
  command = plan
  variables {
    log_archive_account_id = "*"
  }
  expect_failures = [var.log_archive_account_id]
}

run "log_archive_is_the_ci_account" {
  command = plan
  variables {
    log_archive_account_id = "333333333333"
  }
  expect_failures = [var.log_archive_account_id]
}

run "core_is_the_management_account" {
  command = plan
  variables {
    core_accounts = { "555555555555" = "eu-west-1" }
  }
  expect_failures = [var.core_accounts]
}

run "core_is_the_ci_account" {
  command = plan
  variables {
    core_accounts = { "333333333333" = "eu-west-1" }
  }
  expect_failures = [var.core_accounts]
}

run "core_is_the_log_archive_account" {
  command = plan
  variables {
    core_accounts = { "444444444444" = "eu-west-1" }
  }
  expect_failures = [var.core_accounts]
}

run "core_account_malformed" {
  command = plan
  variables {
    core_accounts = { "*" = "eu-west-1" }
  }
  expect_failures = [var.core_accounts]
}

run "dr_region_not_approved" {
  command = plan
  variables {
    core_accounts = { "111111111111" = "ap-south-1" }
  }
  expect_failures = [var.core_accounts]
}

run "management_account_malformed" {
  command = plan
  variables {
    management_account_id = "5555"
  }
  expect_failures = [var.management_account_id]
}

run "the_root_instead_of_a_unit" {
  command = plan
  variables {
    platform_unit_id = "r-abcd"
  }
  expect_failures = [var.platform_unit_id]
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

run "unnamed_account_in_the_unit" {
  command = plan
  override_data {
    target = data.aws_organizations_organizational_unit_descendant_accounts.platform
    values = { accounts = [{ id = "111111111111", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "222222222222", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "333333333333", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "444444444444", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "666666666666", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "888888888888", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }] }
  }
  expect_failures = [aws_organizations_policy.this]
}

run "other_account_malformed" {
  command = plan
  variables {
    other_accounts = ["*"]
  }
  expect_failures = [var.other_accounts]
}

run "core_account_named_as_another" {
  command = plan
  variables {
    other_accounts = ["111111111111", "666666666666"]
  }
  expect_failures = [var.other_accounts]
}

run "security_account_outside_the_unit" {
  command = plan
  override_data {
    target = data.aws_organizations_organizational_unit_descendant_accounts.platform
    values = { accounts = [{ id = "111111111111", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "222222222222", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "333333333333", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "444444444444", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "666666666666", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }] }
  }
  expect_failures = [aws_organizations_policy.this]
}

run "security_account_malformed" {
  command = plan
  variables {
    security_account_id = "*"
  }
  expect_failures = [var.security_account_id]
}

run "security_is_the_management_account" {
  command = plan
  variables {
    security_account_id = "555555555555"
  }
  expect_failures = [var.security_account_id]
}

run "security_is_the_ci_account" {
  command = plan
  variables {
    security_account_id = "333333333333"
  }
  expect_failures = [var.security_account_id]
}

run "security_is_the_log_archive_account" {
  command = plan
  variables {
    security_account_id = "444444444444"
  }
  expect_failures = [var.security_account_id]
}

run "core_is_the_security_account" {
  command = plan
  variables {
    core_accounts = { "777777777777" = "eu-west-1" }
  }
  expect_failures = [var.core_accounts]
}

run "security_account_named_as_another" {
  command = plan
  variables {
    other_accounts = ["666666666666", "777777777777"]
  }
  expect_failures = [var.other_accounts]
}
