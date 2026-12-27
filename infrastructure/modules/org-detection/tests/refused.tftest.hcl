# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {
  mock_resource "aws_organizations_policy" {
    defaults = { id = "p-ab12cd34" }
  }
}

override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "555555555555" }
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
  environment           = "prod"
  management_account_id = "555555555555"
  security_account_id   = "777777777777"
  organization_id       = "o-a1b2c3d4e5"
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

run "management_malformed" {
  command = plan
  variables {
    management_account_id = "x"
  }
  expect_failures = [var.management_account_id]
}

run "management_account_as_administrator" {
  command = plan
  variables {
    security_account_id = "555555555555"
  }
  expect_failures = [var.security_account_id]
}

run "other_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "777777777777" }
  }
  expect_failures = [aws_organizations_policy.ai_opt_out]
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
  expect_failures = [aws_organizations_policy.ai_opt_out]
}

run "not_the_management_account" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = {
      id                            = "o-a1b2c3d4e5"
      master_account_id             = "111111111111"
      aws_service_access_principals = ["guardduty.amazonaws.com"]
      enabled_policy_types          = ["AISERVICES_OPT_OUT_POLICY"]
      roots                         = [{ id = "r-ab12", arn = "", name = "Root", policy_types = [] }]
      accounts                      = [{ id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }]
    }
  }
  expect_failures = [aws_organizations_policy.ai_opt_out]
}

run "security_account_outside" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = {
      id                            = "o-a1b2c3d4e5"
      master_account_id             = "555555555555"
      aws_service_access_principals = ["guardduty.amazonaws.com"]
      enabled_policy_types          = ["AISERVICES_OPT_OUT_POLICY"]
      roots                         = [{ id = "r-ab12", arn = "", name = "Root", policy_types = [] }]
      accounts                      = [{ id = "111111111111", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }]
    }
  }
  expect_failures = [aws_organizations_policy.ai_opt_out]
}

run "no_trusted_access" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = {
      id                            = "o-a1b2c3d4e5"
      master_account_id             = "555555555555"
      aws_service_access_principals = ["cloudtrail.amazonaws.com"]
      enabled_policy_types          = ["AISERVICES_OPT_OUT_POLICY"]
      roots                         = [{ id = "r-ab12", arn = "", name = "Root", policy_types = [] }]
      accounts                      = [{ id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }]
    }
  }
  expect_failures = [aws_organizations_policy.ai_opt_out]
}

run "policy_type_not_enabled" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = {
      id                            = "o-a1b2c3d4e5"
      master_account_id             = "555555555555"
      aws_service_access_principals = ["guardduty.amazonaws.com"]
      enabled_policy_types          = ["SERVICE_CONTROL_POLICY"]
      roots                         = [{ id = "r-ab12", arn = "", name = "Root", policy_types = [] }]
      accounts                      = [{ id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }]
    }
  }
  expect_failures = [aws_organizations_policy.ai_opt_out]
}

