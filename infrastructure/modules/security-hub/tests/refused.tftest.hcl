# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {
  mock_resource "aws_securityhub_configuration_policy" {
    defaults = { id = "11111111-2222-3333-4444-555555555555" }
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
  target = data.aws_sns_topic.findings
  values = { arn = "arn:aws:sns:eu-central-1:777777777777:psc-alarms-p1-findings" }
}
override_data {
  target = data.aws_organizations_organization.current
  values = { id = "o-a1b2c3d4e5", master_account_id = "555555555555" }
}

variables {
  environment          = "prod"
  home_region          = "eu-central-1"
  security_account_id  = "777777777777"
  organization_id      = "o-a1b2c3d4e5"
  organization_root_id = "r-ab12"
  security_hub_regions = ["eu-central-1", "eu-north-1", "eu-west-1", "us-east-1"]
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

run "unit_instead_of_the_root" {
  command = plan
  variables {
    organization_root_id = "ou-ab12-cdefgh34"
  }
  expect_failures = [var.organization_root_id]
}

run "hub_region_named_twice" {
  command = plan
  variables {
    security_hub_regions = ["eu-central-1", "us-east-1", "us-east-1"]
  }
  expect_failures = [var.security_hub_regions]
}

run "hub_without_global_services" {
  command = plan
  variables {
    security_hub_regions = ["eu-central-1", "eu-west-1"]
  }
  expect_failures = [var.security_hub_regions]
}

run "hub_without_home" {
  command = plan
  variables {
    security_hub_regions = ["eu-west-1", "us-east-1"]
  }
  expect_failures = [var.security_hub_regions]
}

run "hub_region_not_approved" {
  command = plan
  variables {
    security_hub_regions = ["eu-central-1", "us-east-1", "sa-east-1"]
  }
  expect_failures = [var.security_hub_regions]
}

run "home_region_that_accounts_may_lack" {
  command = plan
  variables {
    home_region          = "eu-south-1"
    security_hub_regions = ["eu-south-1", "us-east-1"]
  }
  expect_failures = [var.home_region]
}

run "other_region" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  expect_failures = [aws_securityhub_finding_aggregator.this]
}

run "other_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [aws_securityhub_finding_aggregator.this]
}

run "other_organisation" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = { id = "o-zzzzzzzzzz", master_account_id = "555555555555" }
  }
  expect_failures = [aws_securityhub_finding_aggregator.this]
}

run "management_account_as_administrator" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = { id = "o-a1b2c3d4e5", master_account_id = "777777777777" }
  }
  expect_failures = [aws_securityhub_finding_aggregator.this]
}
