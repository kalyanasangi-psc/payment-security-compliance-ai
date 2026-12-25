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
  cell                  = "cell-1"
  environment           = "dev"
  geography             = "eu"
  region                = "eu-central-1"
  account_id            = "111111111111"
  availability_zone_ids = { a = "tst1-az1", b = "tst1-az2", c = "tst1-az3" }
  vpc_cidr              = "10.99.0.0/24"
  quarantine_bucket     = "psc-cell-1-dev-quarantine-eu-central-1-a1b2c3d4"
  intermediate_bucket   = "psc-cell-1-dev-intermediate-eu-central-1-a1b2c3d4"
  image                 = "222222222222.dkr.ecr.eu-central-1.amazonaws.com/psc-parser@sha256:0000000000000000000000000000000000000000000000000000000000000000"
  eks_cluster_arn       = "arn:aws:eks:eu-central-1:111111111111:cluster/psc-cell-1-dev"
}

# A cell name of another form.
run "bad_cell" {
  command = plan
  variables {
    cell = "cell-0"
  }
  expect_failures = [var.cell]
}

# An unknown environment.
run "bad_environment" {
  command = plan
  variables {
    environment = "test"
  }
  expect_failures = [var.environment]
}

# London is not in the EU.
run "region_outside_geography" {
  command = plan
  variables {
    region = "eu-west-2"
  }
  expect_failures = [var.region]
}

# A geography that is not approved.
run "unknown_geography" {
  command = plan
  variables {
    geography = "me"
  }
  expect_failures = [var.geography]
}

# Not an account id.
run "bad_account" {
  command = plan
  variables {
    account_id = "1111"
  }
  expect_failures = [var.account_id]
}

# The same zone twice.
run "repeated_zone" {
  command = plan
  variables {
    availability_zone_ids = { a = "tst1-az1", b = "tst1-az1", c = "tst1-az3" }
  }
  expect_failures = [var.availability_zone_ids]
}

# A public range.
run "public_range" {
  command = plan
  variables {
    vpc_cidr = "52.10.0.0/24"
  }
  expect_failures = [var.vpc_cidr]
}

# A range with host bits.
run "host_bits" {
  command = plan
  variables {
    vpc_cidr = "10.99.0.1/24"
  }
  expect_failures = [var.vpc_cidr]
}

# Too few addresses.
run "tiny_range" {
  command = plan
  variables {
    vpc_cidr = "10.99.0.0/25"
  }
  expect_failures = [var.vpc_cidr]
}

# An IPv6 range.
run "ipv6_range" {
  command = plan
  variables {
    vpc_cidr = "fd00::/24"
  }
  expect_failures = [var.vpc_cidr]
}

# The intermediate bucket as quarantine.
run "swapped_buckets" {
  command = plan
  variables {
    quarantine_bucket = "psc-cell-1-dev-intermediate-eu-central-1-a1b2c3d4"
  }
  expect_failures = [var.quarantine_bucket]
}

# Another cell's bucket.
run "bucket_of_another_cell" {
  command = plan
  variables {
    intermediate_bucket = "psc-cell-2-dev-intermediate-eu-central-1-a1b2c3d4"
  }
  expect_failures = [var.intermediate_bucket]
}

# The evidence bucket.
run "evidence_bucket" {
  command = plan
  variables {
    intermediate_bucket = "psc-cell-1-dev-evidence-eu-central-1-a1b2c3d4"
  }
  expect_failures = [var.intermediate_bucket]
}

# A tag can be moved to another image.
run "image_by_tag" {
  command = plan
  variables {
    image = "222222222222.dkr.ecr.eu-central-1.amazonaws.com/psc-parser:latest"
  }
  expect_failures = [var.image]
}

# A tag besides the digest.
run "image_with_tag_and_digest" {
  command = plan
  variables {
    image = "222222222222.dkr.ecr.eu-central-1.amazonaws.com/psc-parser:v1@sha256:0000000000000000000000000000000000000000000000000000000000000000"
  }
  expect_failures = [var.image]
}

# Another repository.
run "another_image" {
  command = plan
  variables {
    image = "222222222222.dkr.ecr.eu-central-1.amazonaws.com/psc-core@sha256:0000000000000000000000000000000000000000000000000000000000000000"
  }
  expect_failures = [var.image]
}

# A public registry.
run "image_from_elsewhere" {
  command = plan
  variables {
    image = "docker.io/psc-parser@sha256:0000000000000000000000000000000000000000000000000000000000000000"
  }
  expect_failures = [var.image]
}

# Another region's registry.
run "image_from_another_region" {
  command = plan
  variables {
    image = "222222222222.dkr.ecr.eu-west-1.amazonaws.com/psc-parser@sha256:0000000000000000000000000000000000000000000000000000000000000000"
  }
  expect_failures = [var.image]
}

# Another account's EKS cluster.
run "cluster_of_another_account" {
  command = plan
  variables {
    eks_cluster_arn = "arn:aws:eks:eu-central-1:333333333333:cluster/psc-cell-1-dev"
  }
  expect_failures = [var.eks_cluster_arn]
}

# The provider would build in Ireland.
run "provider_in_another_region" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  expect_failures = [aws_vpc.parser]
}

# Credentials of another account.
run "provider_in_another_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "333333333333" }
  }
  expect_failures = [aws_vpc.parser]
}
