# Inputs that must be refused before anything is planned. Mocked provider, synthetic values.
mock_provider "aws" {}

override_data {
  target = data.aws_region.current
  values = { region = "eu-central-1" }
}
override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "111111111111" }
}

variables {
  cell              = "cell-1"
  environment       = "dev"
  geography         = "eu"
  region            = "eu-central-1"
  account_id        = "111111111111"
  eks_cluster_arn   = "arn:aws:eks:eu-central-1:111111111111:cluster/psc-cell-1-dev"
  master_secret_arn = "arn:aws:secretsmanager:eu-central-1:111111111111:secret:rds!db-01234567-89ab-cdef-0123-456789abcdef-AbC123"
}

run "bad_cell" {
  command = plan
  variables {
    cell = "cell-0"
  }
  expect_failures = [var.cell]
}

run "bad_environment" {
  command = plan
  variables {
    environment = "test"
  }
  expect_failures = [var.environment]
}

run "region_outside_geography" {
  command = plan
  variables {
    region = "eu-west-2"
  }
  expect_failures = [var.region]
}

run "bad_account" {
  command = plan
  variables {
    account_id = "1111"
  }
  expect_failures = [var.account_id]
}

run "cluster_of_another_account" {
  command = plan
  variables {
    eks_cluster_arn = "arn:aws:eks:eu-central-1:222222222222:cluster/x"
  }
  expect_failures = [var.eks_cluster_arn]
}

run "every_secret" {
  command = plan
  variables {
    master_secret_arn = "*"
  }
  expect_failures = [var.master_secret_arn]
}

run "another_secret" {
  command = plan
  variables {
    master_secret_arn = "arn:aws:secretsmanager:eu-central-1:111111111111:secret:psc/tenants/x-AbC123"
  }
  expect_failures = [var.master_secret_arn]
}

run "secret_pattern" {
  command = plan
  variables {
    master_secret_arn = "arn:aws:secretsmanager:eu-central-1:111111111111:secret:rds!*"
  }
  expect_failures = [var.master_secret_arn]
}

run "secret_of_another_account" {
  command = plan
  variables {
    master_secret_arn = "arn:aws:secretsmanager:eu-central-1:222222222222:secret:rds!db-01234567-89ab-cdef-0123-456789abcdef-AbC123"
  }
  expect_failures = [var.master_secret_arn]
}

run "secret_of_another_region" {
  command = plan
  variables {
    master_secret_arn = "arn:aws:secretsmanager:eu-west-1:111111111111:secret:rds!db-01234567-89ab-cdef-0123-456789abcdef-AbC123"
  }
  expect_failures = [var.master_secret_arn]
}

run "provider_in_another_region" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  expect_failures = [aws_iam_role.this]
}

run "provider_in_another_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "222222222222" }
  }
  expect_failures = [aws_iam_role.this]
}
