# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {
  mock_resource "aws_iam_role" {
    defaults = { arn = "arn:aws:iam::777777777777:role/psc-findings-forwarder" }
  }
  mock_resource "aws_sns_topic" {
    defaults = { arn = "arn:aws:sns:eu-central-1:777777777777:psc-alarms-p1-findings" }
  }
}

override_data {
  target = data.aws_region.current
  values = { region = "eu-central-1" }
}
override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "777777777777" }
}
override_data {
  target = data.aws_organizations_organization.current
  values = {
    id                            = "o-a1b2c3d4e5"
    master_account_id             = "555555555555"
    aws_service_access_principals = ["cloudtrail.amazonaws.com", "guardduty.amazonaws.com"]
    enabled_policy_types          = ["SERVICE_CONTROL_POLICY", "AISERVICES_OPT_OUT_POLICY"]
    roots                         = [{ id = "r-ab12", arn = "", name = "Root", policy_types = [] }]
    accounts                      = [{ id = "555555555555", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }]
  }
}

variables {
  environment         = "prod"
  home_region         = "eu-central-1"
  security_account_id = "777777777777"
  organization_id     = "o-a1b2c3d4e5"
}

run "staging_is_no_organisation" {
  command = plan
  variables {
    environment = "staging"
  }
  expect_failures = [var.environment]
}

run "security_malformed" {
  command = plan
  variables {
    security_account_id = "*"
  }
  expect_failures = [var.security_account_id]
}

run "organisation_malformed" {
  command = plan
  variables {
    organization_id = "o-*"
  }
  expect_failures = [var.organization_id]
}

run "region_named_twice" {
  command = plan
  variables {
    optin_regions = ["me-central-1", "me-central-1"]
  }
  expect_failures = [var.optin_regions]
}

run "region_that_is_there_already" {
  command = plan
  variables {
    optin_regions = ["eu-west-1"]
  }
  expect_failures = [var.optin_regions]
}

run "no_region" {
  command = plan
  variables {
    optin_regions = ["*"]
  }
  expect_failures = [var.optin_regions]
}

run "home_region_that_accounts_may_lack" {
  command = plan
  variables {
    home_region = "eu-south-1"
  }
  expect_failures = [var.home_region]
}

run "home_region_not_approved" {
  command = plan
  variables {
    home_region = "sa-east-1"
  }
  expect_failures = [var.home_region]
}

run "other_region" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  expect_failures = [aws_guardduty_detector.this]
}

run "other_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [aws_guardduty_detector.this]
}

run "other_organisation" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = {
      id                            = "o-zzzzzzzzzz"
      master_account_id             = "555555555555"
      aws_service_access_principals = ["guardduty.amazonaws.com"]
      enabled_policy_types          = ["AISERVICES_OPT_OUT_POLICY"]
      roots                         = [{ id = "r-ab12", arn = "", name = "Root", policy_types = [] }]
      accounts                      = [{ id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }]
    }
  }
  expect_failures = [aws_guardduty_detector.this]
}

run "management_account_as_administrator" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = {
      id                            = "o-a1b2c3d4e5"
      master_account_id             = "777777777777"
      aws_service_access_principals = ["guardduty.amazonaws.com"]
      enabled_policy_types          = ["AISERVICES_OPT_OUT_POLICY"]
      roots                         = [{ id = "r-ab12", arn = "", name = "Root", policy_types = [] }]
      accounts                      = [{ id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }]
    }
  }
  expect_failures = [aws_guardduty_detector.this]
}

