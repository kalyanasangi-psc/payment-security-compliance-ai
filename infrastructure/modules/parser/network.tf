# The parsers' own VPC. It has no internet gateway and is connected to no other network. What a task can
# reach: two buckets and AWS's image layers through the S3 endpoint, one image repository through the ECR
# endpoints, and a resolver that answers for exactly those names. iac_lint.py lists every path.
#
# A task needs the ECR endpoints because Fargate pulls the image through the task's own network interface.

resource "aws_vpc" "parser" {
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true
  tags                 = merge(local.tags, { Name = local.name })

  lifecycle {
    precondition {
      condition     = data.aws_region.current.region == var.region
      error_message = "The provider is configured for another region than the cell's."
    }
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.account_id
      error_message = "The provider's credentials belong to another account than the cell's."
    }
  }
}

# Emptied, so nothing works by accident through them; a rule added by hand shows as drift.
resource "aws_default_security_group" "locked" {
  vpc_id  = aws_vpc.parser.id
  ingress = []
  egress  = []
  tags    = merge(local.tags, { Name = "${local.name}-default-unused" })
}

resource "aws_default_route_table" "locked" {
  default_route_table_id = aws_vpc.parser.default_route_table_id
  route                  = []
  tags                   = merge(local.tags, { Name = "${local.name}-default-unused" })
}

resource "aws_subnet" "this" {
  for_each = local.zones

  vpc_id                  = aws_vpc.parser.id
  cidr_block              = cidrsubnet(var.vpc_cidr, 2, each.value)
  availability_zone_id    = var.availability_zone_ids[each.key]
  map_public_ip_on_launch = false
  tags                    = merge(local.tags, { Name = "${local.name}-${each.key}" })
}

# Its only route besides the VPC's own is the S3 endpoint's.
resource "aws_route_table" "this" {
  vpc_id = aws_vpc.parser.id
  tags   = merge(local.tags, { Name = local.name })
}

resource "aws_route_table_association" "this" {
  for_each = local.zones

  subnet_id      = aws_subnet.this[each.key].id
  route_table_id = aws_route_table.this.id
}

# ---------- Endpoints ----------

# A gateway endpoint keeps S3's normal host names, which the signed links use, and serves image layers.
resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.parser.id
  service_name      = "com.amazonaws.${var.region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.this.id]
  policy            = local.endpoint_policies["s3"]
  tags              = merge(local.tags, { Name = "${local.name}-s3" })
}

resource "aws_vpc_endpoint" "registry" {
  for_each = toset(["ecr.api", "ecr.dkr"])

  vpc_id              = aws_vpc.parser.id
  service_name        = "com.amazonaws.${var.region}.${each.key}"
  vpc_endpoint_type   = "Interface"
  private_dns_enabled = true
  subnet_ids          = [for z in keys(local.zones) : aws_subnet.this[z].id]
  security_group_ids  = [aws_security_group.registry.id]
  policy              = local.endpoint_policies[each.key]
  tags                = merge(local.tags, { Name = "${local.name}-${each.key}" })
}

# ---------- Security groups ----------

# Nothing comes in, so tasks cannot talk to each other.
resource "aws_security_group" "task" {
  name        = "${local.name}-task"
  description = "Parser tasks of ${local.name}"
  vpc_id      = aws_vpc.parser.id
  tags        = merge(local.tags, { Name = "${local.name}-task" })
}

resource "aws_security_group" "registry" {
  name        = "${local.name}-registry"
  description = "ECR endpoints of ${local.name}"
  vpc_id      = aws_vpc.parser.id
  tags        = merge(local.tags, { Name = "${local.name}-registry" })
}

resource "aws_vpc_security_group_egress_rule" "task_to_s3" {
  security_group_id = aws_security_group.task.id
  description       = "HTTPS to S3 through the gateway endpoint"
  prefix_list_id    = aws_vpc_endpoint.s3.prefix_list_id
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  tags              = local.tags
}

resource "aws_vpc_security_group_egress_rule" "task_to_registry" {
  security_group_id            = aws_security_group.task.id
  description                  = "HTTPS to the ECR endpoints"
  referenced_security_group_id = aws_security_group.registry.id
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  tags                         = local.tags
}

resource "aws_vpc_security_group_ingress_rule" "registry_from_task" {
  security_group_id            = aws_security_group.registry.id
  description                  = "HTTPS from the parser tasks"
  referenced_security_group_id = aws_security_group.task.id
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  tags                         = local.tags
}

# ---------- DNS ----------

# The VPC's resolver answers for public names and no security group can stop that, so a query could carry
# data out (THREAT_MODEL TM-60). The firewall lets exactly these names through and nothing below them.
resource "aws_route53_resolver_firewall_domain_list" "allowed" {
  name    = "${local.name}-allowed"
  domains = local.allowed_names
  tags    = local.tags
}

resource "aws_route53_resolver_firewall_domain_list" "everything" {
  name    = "${local.name}-everything"
  domains = ["*"]
  tags    = local.tags
}

resource "aws_route53_resolver_firewall_rule_group" "this" {
  name = local.name
  tags = local.tags
}

# The allowed names are AWS's own, so where they point to within the same query is trusted.
resource "aws_route53_resolver_firewall_rule" "allow" {
  name                               = "allowed-names"
  action                             = "ALLOW"
  priority                           = 100
  firewall_domain_list_id            = aws_route53_resolver_firewall_domain_list.allowed.id
  firewall_domain_redirection_action = "TRUST_REDIRECTION_DOMAIN"
  firewall_rule_group_id             = aws_route53_resolver_firewall_rule_group.this.id
}

resource "aws_route53_resolver_firewall_rule" "block" {
  name                    = "every-other-name"
  action                  = "BLOCK"
  block_response          = "NXDOMAIN"
  priority                = 200
  firewall_domain_list_id = aws_route53_resolver_firewall_domain_list.everything.id
  firewall_rule_group_id  = aws_route53_resolver_firewall_rule_group.this.id
}

# After its rules, so that the group is never in force without the block.
resource "aws_route53_resolver_firewall_rule_group_association" "this" {
  name                   = local.name
  firewall_rule_group_id = aws_route53_resolver_firewall_rule_group.this.id
  vpc_id                 = aws_vpc.parser.id
  priority               = 101
  mutation_protection    = "ENABLED"
  tags                   = local.tags
  depends_on             = [aws_route53_resolver_firewall_rule.allow, aws_route53_resolver_firewall_rule.block]
}

# If the firewall itself fails, no name is resolved.
resource "aws_route53_resolver_firewall_config" "this" {
  resource_id        = aws_vpc.parser.id
  firewall_fail_open = "DISABLED"
}
