# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

variables {
  cell                  = "cell-1"
  environment           = "dev"
  geography             = "eu"
  region                = "eu-central-1"
  account_id            = "111111111111"
  name_suffix           = "a1b2c3d4"
  quarantine_key_arn    = "arn:aws:kms:eu-central-1:111111111111:key/00000000-0000-4000-8000-00000000000a"
  s3_endpoint_ids       = ["vpce-0123456789abcdef0"]
  parser_s3_endpoint_id = "vpce-0cccccccccccccccc"
  portal_origins        = ["https://portal.example.com"]
}

run "other_region" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [aws_s3_bucket.this]
}

run "other_account" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "222222222222" }
  }
  expect_failures = [aws_s3_bucket.this]
}

run "shared_cell" {
  command = plan
  variables {
    cell = "shared"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.cell]
}

run "unknown_environment" {
  command = plan
  variables {
    environment = "test"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.environment]
}

run "region_outside_geography" {
  command = plan
  variables {
    region             = "us-east-1"
    quarantine_key_arn = "arn:aws:kms:us-east-1:111111111111:key/00000000-0000-4000-8000-00000000000a"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.region]
}

run "suffix_with_dash" {
  command = plan
  variables {
    name_suffix = "a1b2-c3d"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.name_suffix]
}

run "suffix_digits_only" {
  command = plan
  variables {
    name_suffix = "11111111"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.name_suffix]
}

run "key_of_another_account" {
  command = plan
  variables {
    quarantine_key_arn = "arn:aws:kms:eu-central-1:222222222222:key/00000000-0000-4000-8000-00000000000a"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.quarantine_key_arn]
}

run "key_of_another_region" {
  command = plan
  variables {
    quarantine_key_arn = "arn:aws:kms:eu-west-1:111111111111:key/00000000-0000-4000-8000-00000000000a"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.quarantine_key_arn]
}

run "tenant_key" {
  command = plan
  variables {
    quarantine_key_arn = "arn:aws:kms:eu-central-1:111111111111:key/mrk-00000000000000000000000000000000"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.quarantine_key_arn]
}

run "key_alias" {
  command = plan
  variables {
    quarantine_key_arn = "arn:aws:kms:eu-central-1:111111111111:alias/quarantine"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.quarantine_key_arn]
}

run "no_endpoint" {
  command = plan
  variables {
    s3_endpoint_ids = []
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.s3_endpoint_ids]
}

run "endpoint_wildcard" {
  command = plan
  variables {
    s3_endpoint_ids = ["vpce-*"]
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.s3_endpoint_ids]
}

run "http_origin" {
  command = plan
  variables {
    portal_origins = ["http://portal.example.com"]
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.portal_origins]
}

run "wildcard_origin" {
  command = plan
  variables {
    portal_origins = ["https://*.example.com"]
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.portal_origins]
}

run "any_origin" {
  command = plan
  variables {
    portal_origins = ["*"]
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.portal_origins]
}

run "origin_with_path" {
  command = plan
  variables {
    portal_origins = ["https://portal.example.com/"]
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.portal_origins]
}

run "no_origin" {
  command = plan
  variables {
    portal_origins = []
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.portal_origins]
}

# The parsers' endpoint must be one of its own.
run "evidence_through_the_parsers_endpoint" {
  command = plan
  variables {
    parser_s3_endpoint_id = "vpce-0123456789abcdef0"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.parser_s3_endpoint_id]
}

# The parsers' endpoint must be one of its own.
run "no_parser_endpoint" {
  command = plan
  variables {
    parser_s3_endpoint_id = ""
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.parser_s3_endpoint_id]
}
