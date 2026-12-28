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
  cell                 = "cell-1"
  environment          = "dev"
  geography            = "eu"
  region               = "eu-central-1"
  account_id           = "111111111111"
  eks_cluster_arn      = "arn:aws:eks:eu-central-1:111111111111:cluster/psc-cell-1-dev"
  database_resource_id = "db-ABCDEFGHIJKL01234"
  anchor_bucket        = "psc-cell-1-dev-audit-anchors-eu-north-1-a1b2c3d4"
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

run "every_database" {
  command = plan
  variables {
    database_resource_id = "*"
  }
  expect_failures = [var.database_resource_id]
}

run "database_pattern" {
  command = plan
  variables {
    database_resource_id = "db-ABCDEFGHIJKL*"
  }
  expect_failures = [var.database_resource_id]
}

run "name_instead_of_id" {
  command = plan
  variables {
    database_resource_id = "psc-cell-1-dev-business-g1"
  }
  expect_failures = [var.database_resource_id]
}

run "proxy_instead_of_database" {
  command = plan
  variables {
    database_resource_id = "prx-ABCDEFGHIJKL01234"
  }
  expect_failures = [var.database_resource_id]
}

run "bucket_of_another_cell" {
  command = plan
  variables {
    anchor_bucket = "psc-cell-2-dev-audit-anchors-eu-north-1-a1b2c3d4"
  }
  expect_failures = [var.anchor_bucket]
}

run "bucket_of_another_environment" {
  command = plan
  variables {
    anchor_bucket = "psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4"
  }
  expect_failures = [var.anchor_bucket]
}

run "bucket_pattern" {
  command = plan
  variables {
    anchor_bucket = "psc-cell-1-dev-audit-anchors-*"
  }
  expect_failures = [var.anchor_bucket]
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
