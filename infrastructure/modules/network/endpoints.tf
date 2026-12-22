# Interface endpoints for the AWS APIs the workloads use. S3 is an interface endpoint too, because a
# NetworkPolicy cannot express the gateway endpoint's prefix list (infrastructure/k8s/README.md).
#
# Three security groups, all without egress:
#   shared  - every endpoint except S3 and Bedrock; HTTPS from the app subnets
#   s3      - HTTPS from the app subnets. The parser is not admitted: ADR-0010 wants its S3 access limited
#             to two buckets, which this shared endpoint's policy cannot express (open, README §5)
#   bedrock - no rule here: the eks module admits the AI pods' security group only (ADR-0021 §3)

locals {
  endpoint_group = {
    for service in keys(var.endpoint_policies) :
    service => service == "s3" ? "s3" : service == "bedrock-runtime" ? "bedrock" : "shared"
  }
}

resource "aws_security_group" "endpoint" {
  for_each = toset(["shared", "s3", "bedrock"])

  name        = "${var.cell}-endpoint-${each.key}"
  description = "Interface endpoints (${each.key}) of ${var.cell}"
  vpc_id      = aws_vpc.core.id
  tags        = merge(local.tags, { Name = "${var.cell}-endpoint-${each.key}" })
}

resource "aws_vpc_security_group_ingress_rule" "endpoint_from_app" {
  for_each = {
    for pair in setproduct(["shared", "s3"], ["a", "b", "c"]) : "${pair[0]}-${pair[1]}" => { group = pair[0], zone = pair[1] }
  }

  security_group_id = aws_security_group.endpoint[each.value.group].id
  description       = "HTTPS from app subnet ${each.value.zone}"
  cidr_ipv4         = var.subnet_cidrs.app[each.value.zone]
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  tags              = local.tags
}

resource "aws_vpc_endpoint" "interface" {
  for_each = var.endpoint_policies

  vpc_id              = aws_vpc.core.id
  service_name        = "com.amazonaws.${var.region}.${each.key}"
  vpc_endpoint_type   = "Interface"
  private_dns_enabled = true
  subnet_ids          = [for z in ["a", "b", "c"] : aws_subnet.this["endpoint-${z}"].id]
  security_group_ids  = [aws_security_group.endpoint[local.endpoint_group[each.key]].id]
  policy              = each.value
  tags                = merge(local.tags, { Name = "${var.cell}-${each.key}" })

  # Without this, AWS requires a gateway endpoint before it enables private DNS for S3.
  dynamic "dns_options" {
    for_each = each.key == "s3" ? [1] : []
    content {
      private_dns_only_for_inbound_resolver_endpoint = false
    }
  }
}
