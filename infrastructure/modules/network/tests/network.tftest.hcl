# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

# The mock gives every instance of a resource the same id. Distinct ids make the wiring checks real.
override_data {
  target = data.aws_region.current
  values = { region = "eu-central-1" }
}
override_resource {
  target = aws_security_group.endpoint["shared"]
  values = { id = "sg-shared" }
}
override_resource {
  target = aws_security_group.endpoint["s3"]
  values = { id = "sg-s3" }
}
override_resource {
  target = aws_security_group.endpoint["bedrock"]
  values = { id = "sg-bedrock" }
}
override_resource {
  target = aws_subnet.this["alb-a"]
  values = { id = "subnet-alb-a" }
}
override_resource {
  target = aws_route_table.this["alb-a"]
  values = { id = "rtb-alb-a" }
}
override_resource {
  target = aws_subnet.this["alb-b"]
  values = { id = "subnet-alb-b" }
}
override_resource {
  target = aws_route_table.this["alb-b"]
  values = { id = "rtb-alb-b" }
}
override_resource {
  target = aws_subnet.this["alb-c"]
  values = { id = "subnet-alb-c" }
}
override_resource {
  target = aws_route_table.this["alb-c"]
  values = { id = "rtb-alb-c" }
}
override_resource {
  target = aws_subnet.this["app-a"]
  values = { id = "subnet-app-a" }
}
override_resource {
  target = aws_route_table.this["app-a"]
  values = { id = "rtb-app-a" }
}
override_resource {
  target = aws_subnet.this["app-b"]
  values = { id = "subnet-app-b" }
}
override_resource {
  target = aws_route_table.this["app-b"]
  values = { id = "rtb-app-b" }
}
override_resource {
  target = aws_subnet.this["app-c"]
  values = { id = "subnet-app-c" }
}
override_resource {
  target = aws_route_table.this["app-c"]
  values = { id = "rtb-app-c" }
}
override_resource {
  target = aws_subnet.this["parser-a"]
  values = { id = "subnet-parser-a" }
}
override_resource {
  target = aws_route_table.this["parser-a"]
  values = { id = "rtb-parser-a" }
}
override_resource {
  target = aws_subnet.this["parser-b"]
  values = { id = "subnet-parser-b" }
}
override_resource {
  target = aws_route_table.this["parser-b"]
  values = { id = "rtb-parser-b" }
}
override_resource {
  target = aws_subnet.this["parser-c"]
  values = { id = "subnet-parser-c" }
}
override_resource {
  target = aws_route_table.this["parser-c"]
  values = { id = "rtb-parser-c" }
}
override_resource {
  target = aws_subnet.this["endpoint-a"]
  values = { id = "subnet-endpoint-a" }
}
override_resource {
  target = aws_route_table.this["endpoint-a"]
  values = { id = "rtb-endpoint-a" }
}
override_resource {
  target = aws_subnet.this["endpoint-b"]
  values = { id = "subnet-endpoint-b" }
}
override_resource {
  target = aws_route_table.this["endpoint-b"]
  values = { id = "rtb-endpoint-b" }
}
override_resource {
  target = aws_subnet.this["endpoint-c"]
  values = { id = "subnet-endpoint-c" }
}
override_resource {
  target = aws_route_table.this["endpoint-c"]
  values = { id = "rtb-endpoint-c" }
}
override_resource {
  target = aws_subnet.this["business_db-a"]
  values = { id = "subnet-business_db-a" }
}
override_resource {
  target = aws_route_table.this["business_db-a"]
  values = { id = "rtb-business_db-a" }
}
override_resource {
  target = aws_subnet.this["business_db-b"]
  values = { id = "subnet-business_db-b" }
}
override_resource {
  target = aws_route_table.this["business_db-b"]
  values = { id = "rtb-business_db-b" }
}
override_resource {
  target = aws_subnet.this["business_db-c"]
  values = { id = "subnet-business_db-c" }
}
override_resource {
  target = aws_route_table.this["business_db-c"]
  values = { id = "rtb-business_db-c" }
}
override_resource {
  target = aws_subnet.this["checkpoint_db-a"]
  values = { id = "subnet-checkpoint_db-a" }
}
override_resource {
  target = aws_route_table.this["checkpoint_db-a"]
  values = { id = "rtb-checkpoint_db-a" }
}
override_resource {
  target = aws_subnet.this["checkpoint_db-b"]
  values = { id = "subnet-checkpoint_db-b" }
}
override_resource {
  target = aws_route_table.this["checkpoint_db-b"]
  values = { id = "rtb-checkpoint_db-b" }
}
override_resource {
  target = aws_subnet.this["checkpoint_db-c"]
  values = { id = "subnet-checkpoint_db-c" }
}
override_resource {
  target = aws_route_table.this["checkpoint_db-c"]
  values = { id = "rtb-checkpoint_db-c" }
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

run "layout" {
  assert {
    condition     = alltrue([for k, s in aws_subnet.this : s.availability_zone_id == var.availability_zone_ids[split("-", k)[1]] && s.cidr_block == var.subnet_cidrs[split("-", k)[0]][split("-", k)[1]]])
    error_message = "Every subnet must have its own range and lie in its own zone."
  }
  assert {
    condition     = length(aws_subnet.this) == 18 && alltrue([for s in aws_subnet.this : s.map_public_ip_on_launch == false])
    error_message = "Six groups in three zones, and no subnet hands out public addresses."
  }
  # That no other route, gateway or rule resource exists is checked by iac_lint.py, not here.
  assert {
    condition     = { for k, r in aws_route.alb_internet : k => r.route_table_id } == { for z in ["a", "b", "c"] : "alb-${z}" => "rtb-alb-${z}" }
    error_message = "The internet route must be on the three ALB route tables."
  }
  assert {
    condition = alltrue([
      for k in keys(aws_subnet.this) :
      aws_route_table_association.this[k].subnet_id == "subnet-${k}" && aws_route_table_association.this[k].route_table_id == "rtb-${k}"
    ]) && length(aws_route_table_association.this) == 18
    error_message = "Each subnet must be associated with the route table of the same name."
  }
  assert {
    condition = alltrue([
      for r in concat(
        [aws_vpc.core, aws_default_security_group.locked, aws_default_route_table.locked, aws_internet_gateway.core],
        values(aws_subnet.this), values(aws_route_table.this), values(aws_security_group.endpoint),
        values(aws_vpc_endpoint.interface), values(aws_vpc_security_group_ingress_rule.endpoint_from_app),
      ) : r.tags["psc:cell"] == "cell-1" && r.tags["psc:unit"] == "network" && r.tags["psc:env"] == "dev"
    ])
    error_message = "Every resource that takes tags needs the psc tags."
  }
}

run "endpoints" {
  assert {
    condition = alltrue([
      for k, e in aws_vpc_endpoint.interface :
      e.service_name == "com.amazonaws.eu-central-1.${k}" && e.subnet_ids == toset(["subnet-endpoint-a", "subnet-endpoint-b", "subnet-endpoint-c"])
    ]) && length(aws_vpc_endpoint.interface) == 12
    error_message = "Every endpoint must be in the cell's region and in the three endpoint subnets."
  }
  assert {
    condition     = one(aws_vpc_endpoint.interface["s3"].dns_options).private_dns_only_for_inbound_resolver_endpoint == false
    error_message = "S3 private DNS must not depend on a gateway endpoint."
  }
  assert {
    condition     = alltrue([for k, e in aws_vpc_endpoint.interface : e.vpc_endpoint_type == "Interface" && e.private_dns_enabled && jsondecode(e.policy) == jsondecode(var.endpoint_policies[k])])
    error_message = "Every endpoint is an interface endpoint with private DNS and its own policy."
  }
  assert {
    condition = { for k, e in aws_vpc_endpoint.interface : k => one(e.security_group_ids) } == {
      for k in keys(var.endpoint_policies) : k => k == "bedrock-runtime" ? "sg-bedrock" : k == "s3" ? "sg-s3" : "sg-shared"
    }
    error_message = "Bedrock and S3 have security groups of their own; the rest share one."
  }
  assert {
    condition     = toset([for r in aws_vpc_security_group_ingress_rule.endpoint_from_app : r.security_group_id]) == toset(["sg-shared", "sg-s3"])
    error_message = "The app rules must cover the shared and S3 groups, and not Bedrock."
  }
  assert {
    condition     = length(aws_vpc_security_group_ingress_rule.endpoint_from_app) == 6 && alltrue([for r in aws_vpc_security_group_ingress_rule.endpoint_from_app : r.from_port == 443 && r.to_port == 443 && r.ip_protocol == "tcp" && contains(values(var.subnet_cidrs.app), r.cidr_ipv4)])
    error_message = "Only HTTPS from the three app subnets."
  }
}

# The CIDR placeholders the reviewed NetworkPolicies use are exactly the ones this module fills.
run "k8s_placeholders" {
  assert {
    condition = toset(keys(output.k8s_cidr_values)) == toset(flatten([
      for f in fileset("${path.module}/../../k8s", "**/*.yaml") : flatten(regexall("[$]{([a-z_]+)}", file("${path.module}/../../k8s/${f}")))
    ]))
    error_message = "infrastructure/k8s uses a CIDR placeholder this module does not fill, or the reverse."
  }
  assert {
    condition     = output.k8s_cidr_values["business_db_subnet_cidr_b"] == "10.20.13.0/24" && output.k8s_cidr_values["checkpoint_db_subnet_cidr_b"] == "10.20.17.0/24"
    error_message = "Placeholders must carry their own group's range."
  }
}
