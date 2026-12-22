# Inputs that must be refused before anything is planned. Mocked provider, synthetic values.
mock_provider "aws" {}

override_data {
  target = data.aws_region.current
  values = { region = "eu-central-1" }
}

variables {
  cell                  = "cell-1"
  environment           = "dev"
  geography             = "eu"
  region                = "eu-central-1"
  availability_zone_ids = { a = "tst1-az1", b = "tst1-az2", c = "tst1-az3" }
  vpc_cidr              = "10.20.0.0/16"
  service_cidr          = "172.20.0.0/16"
  subnet_cidrs = {
    alb           = { a = "10.20.0.0/24", b = "10.20.1.0/24", c = "10.20.2.0/24" }
    app           = { a = "10.20.32.0/19", b = "10.20.64.0/19", c = "10.20.96.0/19" }
    parser        = { a = "10.20.4.0/24", b = "10.20.5.0/24", c = "10.20.6.0/24" }
    endpoint      = { a = "10.20.8.0/24", b = "10.20.9.0/24", c = "10.20.10.0/24" }
    business_db   = { a = "10.20.12.0/24", b = "10.20.13.0/24", c = "10.20.14.0/24" }
    checkpoint_db = { a = "10.20.16.0/24", b = "10.20.17.0/24", c = "10.20.18.0/24" }
  }
  endpoint_policies = {
    for s in ["bedrock-runtime", "ec2", "ecr.api", "ecr.dkr", "eks-auth", "elasticloadbalancing", "kms", "logs", "s3", "secretsmanager", "sqs", "sts"] :
    s => "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"${replace(s, ".", "")}\",\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"*\",\"Resource\":\"*\"}]}"
  }
}


# A checkpoint database subnet inside the business database subnet.
run "overlapping_subnets" {
  command = plan
  variables {
    subnet_cidrs = {
      alb           = { a = "10.20.0.0/24", b = "10.20.1.0/24", c = "10.20.2.0/24" }
      app           = { a = "10.20.32.0/19", b = "10.20.64.0/19", c = "10.20.96.0/19" }
      parser        = { a = "10.20.4.0/24", b = "10.20.5.0/24", c = "10.20.6.0/24" }
      endpoint      = { a = "10.20.8.0/24", b = "10.20.9.0/24", c = "10.20.10.0/24" }
      business_db   = { a = "10.20.12.0/24", b = "10.20.13.0/24", c = "10.20.14.0/24" }
      checkpoint_db = { a = "10.20.12.128/25", b = "10.20.17.0/24", c = "10.20.18.0/24" }
    }
  }
  expect_failures = [aws_vpc.core]
}

# A subnet outside the VPC.
run "subnet_outside_vpc" {
  command = plan
  variables {
    subnet_cidrs = {
      alb           = { a = "10.20.0.0/24", b = "10.20.1.0/24", c = "10.20.2.0/24" }
      app           = { a = "10.20.32.0/19", b = "10.20.64.0/19", c = "10.20.96.0/19" }
      parser        = { a = "10.20.4.0/24", b = "10.21.5.0/24", c = "10.20.6.0/24" }
      endpoint      = { a = "10.20.8.0/24", b = "10.20.9.0/24", c = "10.20.10.0/24" }
      business_db   = { a = "10.20.12.0/24", b = "10.20.13.0/24", c = "10.20.14.0/24" }
      checkpoint_db = { a = "10.20.16.0/24", b = "10.20.17.0/24", c = "10.20.18.0/24" }
    }
  }
  expect_failures = [aws_vpc.core]
}

# A service range inside the VPC.
run "service_range_in_vpc" {
  command = plan
  variables {
    service_cidr = "10.20.128.0/20"
  }
  expect_failures = [aws_vpc.core]
}

# A subnet with host bits.
run "host_bits" {
  command = plan
  variables {
    subnet_cidrs = {
      alb           = { a = "10.20.0.5/24", b = "10.20.1.0/24", c = "10.20.2.0/24" }
      app           = { a = "10.20.32.0/19", b = "10.20.64.0/19", c = "10.20.96.0/19" }
      parser        = { a = "10.20.4.0/24", b = "10.20.5.0/24", c = "10.20.6.0/24" }
      endpoint      = { a = "10.20.8.0/24", b = "10.20.9.0/24", c = "10.20.10.0/24" }
      business_db   = { a = "10.20.12.0/24", b = "10.20.13.0/24", c = "10.20.14.0/24" }
      checkpoint_db = { a = "10.20.16.0/24", b = "10.20.17.0/24", c = "10.20.18.0/24" }
    }
  }
  expect_failures = [var.subnet_cidrs]
}

# An IPv6 subnet.
run "ipv6_subnet" {
  command = plan
  variables {
    subnet_cidrs = {
      alb           = { a = "fd00::/64", b = "10.20.1.0/24", c = "10.20.2.0/24" }
      app           = { a = "10.20.32.0/19", b = "10.20.64.0/19", c = "10.20.96.0/19" }
      parser        = { a = "10.20.4.0/24", b = "10.20.5.0/24", c = "10.20.6.0/24" }
      endpoint      = { a = "10.20.8.0/24", b = "10.20.9.0/24", c = "10.20.10.0/24" }
      business_db   = { a = "10.20.12.0/24", b = "10.20.13.0/24", c = "10.20.14.0/24" }
      checkpoint_db = { a = "10.20.16.0/24", b = "10.20.17.0/24", c = "10.20.18.0/24" }
    }
  }
  expect_failures = [var.subnet_cidrs]
}

# A public address range.
run "public_vpc" {
  command = plan
  variables {
    vpc_cidr = "52.10.0.0/16"
  }
  expect_failures = [var.vpc_cidr]
}

# Just outside RFC 1918.
run "almost_private_vpc" {
  command = plan
  variables {
    vpc_cidr = "172.32.0.0/16"
  }
  expect_failures = [var.vpc_cidr]
}

# A geography that is not approved.
run "unknown_geography" {
  command = plan
  variables {
    geography = "me"
    region    = "me-central-1"
  }
  expect_failures = [var.geography]
}

# London is not in the EU.
run "region_outside_geography" {
  command = plan
  variables {
    region = "eu-west-2"
  }
  expect_failures = [var.region]
}

# The same zone twice.
run "repeated_zone" {
  command = plan
  variables {
    availability_zone_ids = { a = "tst1-az1", b = "tst1-az1", c = "tst1-az3" }
  }
  expect_failures = [var.availability_zone_ids]
}

# An endpoint left with the AWS default policy.
run "missing_endpoint_policy" {
  command = plan
  variables {
    endpoint_policies = { s3 = "{\"Statement\":[{}]}" }
  }
  expect_failures = [var.endpoint_policies]
}

# Policies without statements.
run "empty_endpoint_policy" {
  command = plan
  variables {
    endpoint_policies = {
      for s in ["bedrock-runtime", "ec2", "ecr.api", "ecr.dkr", "eks-auth", "elasticloadbalancing", "kms", "logs", "s3", "secretsmanager", "sqs", "sts"] : s => "{\"Statement\":[]}"
    }
  }
  expect_failures = [var.endpoint_policies]
}

# The variable says Frankfurt, but the provider would build in Ireland.
run "provider_in_another_region" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  expect_failures = [aws_vpc.core]
}

# The same as the AWS default.
run "allow_all_policy" {
  command = plan
  variables {
    endpoint_policies = {
      for s in ["bedrock-runtime", "ec2", "ecr.api", "ecr.dkr", "eks-auth", "elasticloadbalancing", "kms", "logs", "s3", "secretsmanager", "sqs", "sts"] :
      s => s == "sqs" ? "{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"*\",\"Resource\":\"*\"}]}" : "{\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"*\",\"Resource\":\"*\"}]}"
    }
  }
  expect_failures = [var.endpoint_policies]
}

# The same, as one object and with lists.
run "allow_all_as_single_object" {
  command = plan
  variables {
    endpoint_policies = {
      for s in ["bedrock-runtime", "ec2", "ecr.api", "ecr.dkr", "eks-auth", "elasticloadbalancing", "kms", "logs", "s3", "secretsmanager", "sqs", "sts"] :
      s => s == "sqs" ? "{\"Statement\":{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":[\"*\"],\"Resource\":[\"*\"]}}" : "{\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"*\",\"Resource\":\"*\"}]}"
    }
  }
  expect_failures = [var.endpoint_policies]
}

# Everything the endpoint can do.
run "allow_whole_service" {
  command = plan
  variables {
    endpoint_policies = {
      for s in ["bedrock-runtime", "ec2", "ecr.api", "ecr.dkr", "eks-auth", "elasticloadbalancing", "kms", "logs", "s3", "secretsmanager", "sqs", "sts"] :
      s => s == "sqs" ? "{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"sqs:*\",\"Resource\":\"*\"}]}" : "{\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"*\",\"Resource\":\"*\"}]}"
    }
  }
  expect_failures = [var.endpoint_policies]
}

# Every queue, written as an ARN.
run "allow_all_as_arn" {
  command = plan
  variables {
    endpoint_policies = {
      for s in ["bedrock-runtime", "ec2", "ecr.api", "ecr.dkr", "eks-auth", "elasticloadbalancing", "kms", "logs", "s3", "secretsmanager", "sqs", "sts"] :
      s => s == "sqs" ? "{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"*\",\"Resource\":\"arn:aws:sqs:*:*:*\"}]}" : "{\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"*\",\"Resource\":\"*\"}]}"
    }
  }
  expect_failures = [var.endpoint_policies]
}

# A condition that restricts nothing.
run "allow_all_with_empty_condition" {
  command = plan
  variables {
    endpoint_policies = {
      for s in ["bedrock-runtime", "ec2", "ecr.api", "ecr.dkr", "eks-auth", "elasticloadbalancing", "kms", "logs", "s3", "secretsmanager", "sqs", "sts"] :
      s => s == "sqs" ? "{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"sqs:*\",\"Resource\":\"*\",\"Condition\":{}}]}" : "{\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"*\",\"Resource\":\"*\"}]}"
    }
  }
  expect_failures = [var.endpoint_policies]
}

# Allow everything except.
run "allow_by_exclusion" {
  command = plan
  variables {
    endpoint_policies = {
      for s in ["bedrock-runtime", "ec2", "ecr.api", "ecr.dkr", "eks-auth", "elasticloadbalancing", "kms", "logs", "s3", "secretsmanager", "sqs", "sts"] :
      s => s == "sqs" ? "{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\",\"NotAction\":\"sqs:DeleteQueue\",\"Resource\":\"*\"}]}" : "{\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"*\",\"Resource\":\"*\"}]}"
    }
  }
  expect_failures = [var.endpoint_policies]
}

# Not a usable statement.
run "statement_without_effect" {
  command = plan
  variables {
    endpoint_policies = {
      for s in ["bedrock-runtime", "ec2", "ecr.api", "ecr.dkr", "eks-auth", "elasticloadbalancing", "kms", "logs", "s3", "secretsmanager", "sqs", "sts"] :
      s => s == "sqs" ? "{\"Statement\":[{}]}" : "{\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"*\",\"Resource\":\"*\"}]}"
    }
  }
  expect_failures = [var.endpoint_policies]
}

# An IPv6 subnet that is large enough to pass the size rule.
run "large_ipv6_subnet" {
  command = plan
  variables {
    subnet_cidrs = {
      alb           = { a = "fd00::/28", b = "10.20.1.0/24", c = "10.20.2.0/24" }
      app           = { a = "10.20.32.0/24", b = "10.20.33.0/24", c = "10.20.34.0/24" }
      parser        = { a = "10.20.4.0/24", b = "10.20.5.0/24", c = "10.20.6.0/24" }
      endpoint      = { a = "10.20.8.0/24", b = "10.20.9.0/24", c = "10.20.10.0/24" }
      business_db   = { a = "10.20.12.0/24", b = "10.20.13.0/24", c = "10.20.14.0/24" }
      checkpoint_db = { a = "10.20.16.0/24", b = "10.20.17.0/24", c = "10.20.18.0/24" }
    }
  }
  expect_failures = [var.subnet_cidrs]
}

# An IPv6 service range.
run "ipv6_service_range" {
  command = plan
  variables {
    service_cidr = "fd00::/16"
  }
  expect_failures = [var.service_cidr]
}

# Public service addresses.
run "public_service_range" {
  command = plan
  variables {
    service_cidr = "52.20.0.0/16"
  }
  expect_failures = [var.service_cidr]
}

# Scoped and conditional statements pass, so the checks above do not refuse every Allow.
run "scoped_policy_is_accepted" {
  command = plan
  variables {
    endpoint_policies = {
      for s in ["bedrock-runtime", "ec2", "ecr.api", "ecr.dkr", "eks-auth", "elasticloadbalancing", "kms", "logs", "s3", "secretsmanager", "sqs", "sts"] :
      s => s == "sqs" ? "{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":[\"sqs:SendMessage\"],\"Resource\":\"*\"},{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"sqs:*\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:ResourceOrgID\":\"o-synthetic\"}}}]}" : "{\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"*\",\"Resource\":\"*\"}]}"
    }
  }
}
