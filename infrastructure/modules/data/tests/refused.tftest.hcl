# Mocked provider: no credentials and no AWS call. Synthetic values only.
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
  cell             = "cell-1"
  environment      = "dev"
  geography        = "eu"
  region           = "eu-central-1"
  account_id       = "111111111111"
  vpc_id           = "vpc-00000000000000001"
  database_key_arn = "arn:aws:kms:eu-central-1:111111111111:key/00000000-0000-0000-0000-000000000000"
  subnet_ids = {
    business   = { a = "subnet-0000000000000000a", b = "subnet-0000000000000000b", c = "subnet-0000000000000000c" }
    checkpoint = { a = "subnet-0000000000000001a", b = "subnet-0000000000000001b", c = "subnet-0000000000000001c" }
  }
  generations = { business = 1, checkpoint = 2 }
  sizes = {
    business   = { instance_class = "db.t4g.medium", storage_gb = 50, max_storage_gb = 200 }
    checkpoint = { instance_class = "db.t4g.large", storage_gb = 20, max_storage_gb = 100 }
  }
}

run "another_region" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  expect_failures = [aws_db_instance.this]
}

run "another_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "222222222222" }
  }
  expect_failures = [aws_db_instance.this]
}

run "cell_malformed" {
  command = plan
  variables {
    cell = "one"
  }
  expect_failures = [var.cell]
}

run "unknown_environment" {
  command = plan
  variables {
    environment = "test"
  }
  expect_failures = [var.environment]
}

run "vpc_malformed" {
  command = plan
  variables {
    vpc_id = "*"
  }
  expect_failures = [var.vpc_id]
}

run "key_of_another_region" {
  command = plan
  variables {
    database_key_arn = "arn:aws:kms:eu-west-1:111111111111:key/00000000-0000-0000-0000-000000000000"
  }
  expect_failures = [var.database_key_arn]
}

run "key_of_another_account" {
  command = plan
  variables {
    database_key_arn = "arn:aws:kms:eu-central-1:222222222222:key/00000000-0000-0000-0000-000000000000"
  }
  expect_failures = [var.database_key_arn]
}

run "tenant_key_instead" {
  command = plan
  variables {
    database_key_arn = "arn:aws:kms:eu-central-1:111111111111:key/mrk-00000000000000000000000000000001"
  }
  expect_failures = [var.database_key_arn]
}

run "geography_not_approved" {
  command = plan
  variables {
    geography = "me"
  }
  expect_failures = [var.geography]
}

run "region_of_another_geography" {
  command = plan
  variables {
    region = "us-east-1"
  }
  expect_failures = [var.region]
}

run "account_malformed" {
  command = plan
  variables {
    account_id = "1111"
  }
  expect_failures = [var.account_id]
}

run "a_subnet_shared_by_both" {
  command = plan
  variables {
    subnet_ids = {
      business   = { a = "subnet-0000000000000000a", b = "subnet-0000000000000000b", c = "subnet-0000000000000000c" }
      checkpoint = { a = "subnet-0000000000000001a", b = "subnet-0000000000000001b", c = "subnet-0000000000000000c" }
    }
  }
  expect_failures = [var.subnet_ids]
}

run "subnet_malformed" {
  command = plan
  variables {
    subnet_ids = {
      business   = { a = "subnet-0000000000000000a", b = "subnet-0000000000000000b", c = "subnet-0000000000000000c" }
      checkpoint = { a = "subnet-0000000000000001a", b = "subnet-0000000000000001b", c = "*" }
    }
  }
  expect_failures = [var.subnet_ids]
}

run "class_not_reviewed" {
  command = plan
  variables {
    sizes = {
      business   = { instance_class = "db.t4g.medium", storage_gb = 50, max_storage_gb = 200 }
      checkpoint = { instance_class = "db.r7g.16xlarge", storage_gb = 20, max_storage_gb = 100 }
    }
  }
  expect_failures = [var.sizes]
}

run "storage_too_small" {
  command = plan
  variables {
    sizes = {
      business   = { instance_class = "db.t4g.medium", storage_gb = 50, max_storage_gb = 200 }
      checkpoint = { instance_class = "db.t4g.large", storage_gb = 10, max_storage_gb = 100 }
    }
  }
  expect_failures = [var.sizes]
}

run "storage_without_room" {
  command = plan
  variables {
    sizes = {
      business   = { instance_class = "db.t4g.medium", storage_gb = 50, max_storage_gb = 200 }
      checkpoint = { instance_class = "db.t4g.large", storage_gb = 100, max_storage_gb = 100 }
    }
  }
  expect_failures = [var.sizes]
}

run "storage_too_large" {
  command = plan
  variables {
    sizes = {
      business   = { instance_class = "db.t4g.medium", storage_gb = 50, max_storage_gb = 200 }
      checkpoint = { instance_class = "db.t4g.large", storage_gb = 20, max_storage_gb = 5000 }
    }
  }
  expect_failures = [var.sizes]
}

run "storage_not_whole" {
  command = plan
  variables {
    sizes = {
      business   = { instance_class = "db.t4g.medium", storage_gb = 50, max_storage_gb = 200 }
      checkpoint = { instance_class = "db.t4g.large", storage_gb = 20.5, max_storage_gb = 100 }
    }
  }
  expect_failures = [var.sizes]
}

run "generation_zero" {
  command = plan
  variables {
    generations = { business = 0, checkpoint = 1 }
  }
  expect_failures = [var.generations]
}

run "generation_not_whole" {
  command = plan
  variables {
    generations = { business = 1.5, checkpoint = 1 }
  }
  expect_failures = [var.generations]
}
