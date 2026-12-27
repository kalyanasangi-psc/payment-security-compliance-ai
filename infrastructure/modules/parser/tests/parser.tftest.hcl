# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

# The mock gives every instance of a resource the same id. Distinct ids make the wiring checks real.
override_data {
  target = data.aws_region.current
  values = { region = "eu-central-1" }
}
override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "111111111111" }
}
override_resource {
  target = aws_vpc.parser
  values = { id = "vpc-0123456789abcdef0", default_route_table_id = "rtb-default" }
}
override_resource {
  target = aws_subnet.this["a"]
  values = { id = "subnet-0aaaaaaaaaaaaaaaa" }
}
override_resource {
  target = aws_subnet.this["b"]
  values = { id = "subnet-0bbbbbbbbbbbbbbbb" }
}
override_resource {
  target = aws_subnet.this["c"]
  values = { id = "subnet-0cccccccccccccccc" }
}
override_resource {
  target = aws_route_table.this
  values = { id = "rtb-parser" }
}
override_resource {
  target = aws_security_group.task
  values = { id = "sg-0aaaaaaaaaaaaaaaa" }
}
override_resource {
  target = aws_security_group.registry
  values = { id = "sg-0bbbbbbbbbbbbbbbb" }
}
override_resource {
  target = aws_vpc_endpoint.s3
  values = { id = "vpce-0123456789abcdef0", prefix_list_id = "pl-s3" }
}
override_resource {
  target = aws_route53_resolver_firewall_domain_list.allowed
  values = { id = "list-allowed" }
}
override_resource {
  target = aws_route53_resolver_firewall_domain_list.everything
  values = { id = "list-everything" }
}
override_resource {
  target = aws_route53_resolver_firewall_rule_group.this
  values = { id = "group-parser" }
}
override_resource {
  target = aws_iam_role.this["psc-parser-launcher"]
  values = { arn = "arn:aws:iam::111111111111:role/psc-parser-launcher" }
}
override_resource {
  target = aws_iam_role.this["psc-parser-execution"]
  values = { arn = "arn:aws:iam::111111111111:role/psc-parser-execution" }
}
override_resource {
  target = aws_ecs_cluster.this
  values = { arn = "arn:aws:ecs:eu-central-1:111111111111:cluster/psc-cell-1-dev-parser" }
}
override_resource {
  target = aws_ecs_task_definition.this
  values = { arn = "arn:aws:ecs:eu-central-1:111111111111:task-definition/psc-cell-1-dev-parser:7" }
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

run "network" {
  assert {
    condition     = { for z, s in aws_subnet.this : z => s.cidr_block } == { a = "10.99.0.0/26", b = "10.99.0.64/26", c = "10.99.0.128/26" }
    error_message = "Each zone has a quarter of the range."
  }
  assert {
    condition     = alltrue([for z, s in aws_subnet.this : s.map_public_ip_on_launch == false && s.availability_zone_id == var.availability_zone_ids[z]])
    error_message = "Subnets lie in their own zone and hand out no public addresses."
  }
  assert {
    condition     = alltrue([for z in ["a", "b", "c"] : aws_route_table_association.this[z].route_table_id == "rtb-parser" && aws_route_table_association.this[z].subnet_id == aws_subnet.this[z].id])
    error_message = "Every subnet uses the module's own route table."
  }
  assert {
    condition     = aws_vpc_endpoint.s3.vpc_endpoint_type == "Gateway" && aws_vpc_endpoint.s3.route_table_ids == toset(["rtb-parser"]) && aws_vpc_endpoint.s3.service_name == "com.amazonaws.eu-central-1.s3"
    error_message = "S3 is a gateway endpoint on the module's route table."
  }
  assert {
    condition = toset(keys(aws_vpc_endpoint.registry)) == toset(["ecr.api", "ecr.dkr"]) && alltrue([
      for k, e in aws_vpc_endpoint.registry : e.vpc_endpoint_type == "Interface" && e.private_dns_enabled && e.service_name == "com.amazonaws.eu-central-1.${k}" &&
      e.security_group_ids == toset(["sg-0bbbbbbbbbbbbbbbb"]) && length(e.subnet_ids) == 3
    ])
    error_message = "The ECR endpoints have private DNS, their own security group and all three zones."
  }
  assert {
    condition = alltrue([
      for e in concat([aws_vpc_endpoint.s3], values(aws_vpc_endpoint.registry)) : e.vpc_id == "vpc-0123456789abcdef0"
    ])
    error_message = "Every endpoint is in the parsers' VPC."
  }
}

# parser_render_check.py compares the module's locals with the reviewed files. These show that the
# resources use exactly those locals.
run "policies_reach_the_resources" {
  assert {
    condition     = jsondecode(aws_vpc_endpoint.s3.policy) == jsondecode(local.endpoint_policies["s3"]) && alltrue([for k, e in aws_vpc_endpoint.registry : jsondecode(e.policy) == jsondecode(local.endpoint_policies[k])])
    error_message = "Every endpoint has its reviewed policy."
  }
  assert {
    condition     = alltrue([for k, r in aws_iam_role.this : jsondecode(r.assume_role_policy) == jsondecode(local.trust_policies[k])])
    error_message = "Every role has its reviewed trust policy."
  }
  assert {
    condition     = jsondecode(aws_iam_role_policy.this["psc-parser-launcher"].policy) == jsondecode(local.permissions["psc-parser-launcher"])
    error_message = "The launcher has its reviewed rights."
  }
}

# That no other rule, route or gateway exists is checked by iac_lint.py, not here.
run "security_groups" {
  assert {
    condition     = aws_vpc_security_group_egress_rule.task_to_s3.security_group_id == "sg-0aaaaaaaaaaaaaaaa" && aws_vpc_security_group_egress_rule.task_to_s3.prefix_list_id == "pl-s3" && aws_vpc_security_group_egress_rule.task_to_s3.cidr_ipv4 == null
    error_message = "A task reaches S3's own addresses only."
  }
  assert {
    condition     = aws_vpc_security_group_egress_rule.task_to_registry.security_group_id == "sg-0aaaaaaaaaaaaaaaa" && aws_vpc_security_group_egress_rule.task_to_registry.referenced_security_group_id == "sg-0bbbbbbbbbbbbbbbb"
    error_message = "A task reaches the ECR endpoints."
  }
  assert {
    condition     = aws_vpc_security_group_ingress_rule.registry_from_task.security_group_id == "sg-0bbbbbbbbbbbbbbbb" && aws_vpc_security_group_ingress_rule.registry_from_task.referenced_security_group_id == "sg-0aaaaaaaaaaaaaaaa"
    error_message = "Only tasks reach the ECR endpoints, and nothing reaches a task."
  }
  assert {
    condition = alltrue([
      for r in [aws_vpc_security_group_egress_rule.task_to_s3, aws_vpc_security_group_egress_rule.task_to_registry] : r.ip_protocol == "tcp" && r.from_port == 443 && r.to_port == 443
    ]) && aws_vpc_security_group_ingress_rule.registry_from_task.ip_protocol == "tcp" && aws_vpc_security_group_ingress_rule.registry_from_task.from_port == 443 && aws_vpc_security_group_ingress_rule.registry_from_task.to_port == 443
    error_message = "HTTPS only."
  }
  assert {
    condition     = length(aws_default_security_group.locked.ingress) == 0 && length(aws_default_security_group.locked.egress) == 0 && length(aws_default_route_table.locked.route) == 0
    error_message = "The defaults are empty."
  }
}

run "dns" {
  assert {
    condition = aws_route53_resolver_firewall_domain_list.allowed.domains == toset([
      "psc-cell-1-dev-quarantine-eu-central-1-a1b2c3d4.s3.eu-central-1.amazonaws.com",
      "psc-cell-1-dev-intermediate-eu-central-1-a1b2c3d4.s3.eu-central-1.amazonaws.com",
      "prod-eu-central-1-starport-layer-bucket.s3.eu-central-1.amazonaws.com",
      "api.ecr.eu-central-1.amazonaws.com",
      "222222222222.dkr.ecr.eu-central-1.amazonaws.com",
    ])
    error_message = "Only these five names are resolved."
  }
  assert {
    condition     = aws_route53_resolver_firewall_domain_list.everything.domains == toset(["*"])
    error_message = "The second list is every name."
  }
  assert {
    condition     = aws_route53_resolver_firewall_rule.allow.action == "ALLOW" && aws_route53_resolver_firewall_rule.allow.firewall_domain_list_id == "list-allowed" && aws_route53_resolver_firewall_rule.allow.priority < aws_route53_resolver_firewall_rule.block.priority
    error_message = "The allowed names are looked at first."
  }
  assert {
    condition     = aws_route53_resolver_firewall_rule.block.action == "BLOCK" && aws_route53_resolver_firewall_rule.block.firewall_domain_list_id == "list-everything"
    error_message = "Everything else is blocked."
  }
  assert {
    condition = (
      aws_route53_resolver_firewall_rule.block.q_type == null && aws_route53_resolver_firewall_rule.allow.q_type == null &&
      aws_route53_resolver_firewall_rule.block.block_response == "NXDOMAIN" && aws_route53_resolver_firewall_rule.block.block_override_domain == null &&
      aws_route53_resolver_firewall_rule.allow.firewall_domain_redirection_action == "TRUST_REDIRECTION_DOMAIN" &&
      aws_route53_resolver_firewall_rule_group_association.this.mutation_protection == "ENABLED"
    )
    error_message = "The rules hold for every type of query, and nobody is sent elsewhere."
  }
  assert {
    condition     = alltrue([for r in [aws_route53_resolver_firewall_rule.allow, aws_route53_resolver_firewall_rule.block] : r.firewall_rule_group_id == "group-parser"])
    error_message = "Both rules belong to the group."
  }
  assert {
    condition     = aws_route53_resolver_firewall_rule_group_association.this.firewall_rule_group_id == "group-parser" && aws_route53_resolver_firewall_rule_group_association.this.vpc_id == "vpc-0123456789abcdef0" && aws_route53_resolver_firewall_config.this.resource_id == "vpc-0123456789abcdef0" && aws_route53_resolver_firewall_config.this.firewall_fail_open == "DISABLED"
    error_message = "The group applies to the parsers' VPC and fails closed."
  }
}

run "roles" {
  assert {
    condition     = toset(keys(aws_iam_role.this)) == toset(["psc-parser-launcher", "psc-parser-execution"])
    error_message = "Two roles."
  }
  assert {
    condition = jsondecode(aws_iam_role_policy.this["psc-parser-execution"].policy) == jsondecode(templatefile("${path.module}/../../policies/iam/parser-execution.json", {
      region = "eu-central-1", registry_account_id = "222222222222", parser_vpc_id = "vpc-0123456789abcdef0"
    }))
    error_message = "The execution role may pull from the parsers' VPC only."
  }
  assert {
    condition     = alltrue([for k, p in aws_iam_role_policy.this : p.role == k && !strcontains(p.policy, "@") && !strcontains(p.policy, "$${")])
    error_message = "Each role has its own policy, completely filled in."
  }
  assert {
    condition     = alltrue([for k in keys(aws_iam_role.this) : aws_iam_role_policies_exclusive.this[k].policy_names == toset([k]) && length(aws_iam_role_policy_attachments_exclusive.this[k].policy_arns) == 0])
    error_message = "No other policy may be attached."
  }
}

run "task" {
  assert {
    condition     = aws_ecs_task_definition.this.task_role_arn == null && aws_ecs_task_definition.this.execution_role_arn == "arn:aws:iam::111111111111:role/psc-parser-execution"
    error_message = "The program has no role; ECS pulls the image with the execution role."
  }
  assert {
    condition     = aws_ecs_task_definition.this.requires_compatibilities == toset(["FARGATE"]) && aws_ecs_task_definition.this.network_mode == "awsvpc" && aws_ecs_task_definition.this.cpu == "1024" && aws_ecs_task_definition.this.memory == "8192"
    error_message = "Fargate, with the measured size."
  }
  assert {
    condition     = jsondecode(aws_ecs_task_definition.this.container_definitions) == jsondecode(jsonencode([local.container])) && one(aws_ecs_task_definition.this.volume).name == local.container.mountPoints[0].sourceVolume
    error_message = "One container, as parser_render_check.py checks it, with its volume."
  }
  assert {
    condition     = one(aws_ecs_task_definition.this.volume).host_path == null && length(one(aws_ecs_task_definition.this.volume).efs_volume_configuration) == 0
    error_message = "The volume is the task's own storage."
  }
  assert {
    condition     = aws_ecs_task_definition.this.pid_mode == null && aws_ecs_task_definition.this.ipc_mode == null && length(aws_ecs_task_definition.this.proxy_configuration) == 0
    error_message = "Nothing is shared and no proxy is set."
  }
  assert {
    condition     = coalesce(aws_ecs_task_definition.this.enable_fault_injection, false) == false && one(aws_ecs_task_definition.this.runtime_platform).operating_system_family == "LINUX" && one(aws_ecs_task_definition.this.runtime_platform).cpu_architecture == "X86_64"
    error_message = "Linux on x86, without fault injection."
  }
}

# The patterns are those of pipeline/worker.py.
run "worker_settings" {
  assert {
    condition = (
      can(regex("^arn:aws:ecs:eu-central-1:111111111111:cluster/psc-cell-1-dev-parser$", output.worker_settings.PSC_PARSER_CLUSTER)) &&
      can(regex("^arn:aws:ecs:eu-central-1:111111111111:task-definition/psc-cell-1-dev-parser:[1-9][0-9]{0,8}$", output.worker_settings.PSC_PARSER_TASK_DEFINITION)) &&
      can(regex("^subnet-[0-9a-f]{17}(,subnet-[0-9a-f]{17}){2}$", output.worker_settings.PSC_PARSER_SUBNETS)) &&
      output.worker_settings.PSC_PARSER_SECURITY_GROUP == "sg-0aaaaaaaaaaaaaaaa"
    )
    error_message = "The worker would refuse these settings."
  }
  assert {
    condition     = aws_ecs_cluster.this.tags["GuardDutyManaged"] == "false" && aws_ecs_cluster.this.name == "psc-cell-1-dev-parser" && aws_ecs_task_definition.this.family == "psc-cell-1-dev-parser"
    error_message = "worker.py accepts these names only."
  }
  assert {
    condition     = output.s3_endpoint_id == "vpce-0123456789abcdef0"
    error_message = "The buckets must learn the gateway endpoint's id."
  }
}

run "tags" {
  assert {
    condition = alltrue([
      for tags in concat(
        [aws_vpc.parser.tags, aws_default_security_group.locked.tags, aws_default_route_table.locked.tags, aws_route_table.this.tags],
        [aws_vpc_endpoint.s3.tags, aws_security_group.task.tags, aws_security_group.registry.tags, aws_ecs_cluster.this.tags, aws_ecs_task_definition.this.tags],
        [aws_route53_resolver_firewall_domain_list.allowed.tags, aws_route53_resolver_firewall_domain_list.everything.tags],
        [aws_route53_resolver_firewall_rule_group.this.tags, aws_route53_resolver_firewall_rule_group_association.this.tags],
        [for r in values(aws_subnet.this) : r.tags], [for r in values(aws_vpc_endpoint.registry) : r.tags], [for r in values(aws_iam_role.this) : r.tags],
      ) : tags["psc:cell"] == "cell-1" && tags["psc:unit"] == "parser" && tags["psc:env"] == "dev"
    ])
    error_message = "Every resource that takes tags needs the psc tags."
  }
}
