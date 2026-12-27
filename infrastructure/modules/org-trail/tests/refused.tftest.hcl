# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {
  mock_resource "aws_cloudwatch_log_group" {
    defaults = { arn = "arn:aws:logs:eu-central-1:555555555555:log-group:psc-organisation-trail" }
  }
  mock_resource "aws_iam_role" {
    defaults = { arn = "arn:aws:iam::555555555555:role/psc-trail-delivery" }
  }
  mock_resource "aws_sns_topic" {
    defaults = { arn = "arn:aws:sns:eu-central-1:555555555555:psc-alarms-p1-security" }
  }
}

override_data {
  target = data.aws_region.current
  values = { region = "eu-central-1" }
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
    aws_service_access_principals = ["cloudtrail.amazonaws.com"]
  }
}

variables {
  environment            = "prod"
  region                 = "eu-central-1"
  management_account_id  = "555555555555"
  log_archive_account_id = "444444444444"
  security_account_id    = "777777777777"
  organization_id        = "o-a1b2c3d4e5"
  trail_name             = "psc-organisation"
  bucket_name            = "psc-prod-trail-eu-north-1-a1b2c3d4"
  anchor_buckets         = ["psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4", "psc-cell-1-staging-audit-anchors-eu-north-1-a1b2c3d4"]
  evidence_buckets       = ["psc-cell-1-prod-evidence-eu-central-1-a1b2c3d4"]
}

run "staging_has_no_trail_of_its_own" {
  command = plan
  variables {
    environment = "staging"
  }
  expect_failures = [var.environment]
}

run "home_region_that_accounts_may_lack" {
  command = plan
  variables {
    region = "eu-south-1"
  }
  expect_failures = [var.region]
}

run "home_region_not_approved" {
  command = plan
  variables {
    region = "ap-south-1"
  }
  expect_failures = [var.region]
}

run "management_malformed" {
  command = plan
  variables {
    management_account_id = "*"
  }
  expect_failures = [var.management_account_id]
}

run "archive_is_the_management_account" {
  command = plan
  variables {
    log_archive_account_id = "555555555555"
  }
  expect_failures = [var.log_archive_account_id]
}

run "security_is_the_archive_account" {
  command = plan
  variables {
    security_account_id = "444444444444"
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

run "trail_name_with_a_star" {
  command = plan
  variables {
    trail_name = "psc-*"
  }
  expect_failures = [var.trail_name]
}

run "bucket_of_another_environment" {
  command = plan
  variables {
    bucket_name = "psc-dev-trail-eu-north-1-a1b2c3d4"
  }
  expect_failures = [var.bucket_name]
}

run "foreign_bucket" {
  command = plan
  variables {
    bucket_name = "somebody-elses-bucket"
  }
  expect_failures = [var.bucket_name]
}

run "evidence_bucket_among_the_anchors" {
  command = plan
  variables {
    anchor_buckets = ["psc-cell-1-prod-evidence-eu-central-1-a1b2c3d4"]
  }
  expect_failures = [var.anchor_buckets]
}

run "quarantine_bucket_among_the_evidence" {
  command = plan
  variables {
    evidence_buckets = ["psc-cell-1-prod-quarantine-eu-central-1-a1b2c3d4"]
  }
  expect_failures = [var.evidence_buckets]
}

run "bucket_named_twice" {
  command = plan
  variables {
    anchor_buckets = ["psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4", "psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4"]
  }
  expect_failures = [var.anchor_buckets]
}

run "other_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [aws_cloudwatch_log_group.this]
}

run "other_region" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  expect_failures = [aws_cloudwatch_log_group.this]
}

run "other_organisation" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = {
      id                            = "o-zzzzzzzzzz"
      master_account_id             = "555555555555"
      aws_service_access_principals = ["cloudtrail.amazonaws.com"]
    }
  }
  expect_failures = [aws_cloudwatch_log_group.this]
}

run "not_the_management_account_of_the_organisation" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = {
      id                            = "o-a1b2c3d4e5"
      master_account_id             = "111111111111"
      aws_service_access_principals = ["cloudtrail.amazonaws.com"]
    }
  }
  expect_failures = [aws_cloudwatch_log_group.this]
}

run "cloudtrail_without_trusted_access" {
  command = plan
  override_data {
    target = data.aws_organizations_organization.current
    values = {
      id                            = "o-a1b2c3d4e5"
      master_account_id             = "555555555555"
      aws_service_access_principals = ["config.amazonaws.com"]
    }
  }
  expect_failures = [aws_cloudwatch_log_group.this]
}

