# Core VPC of one regional cell (ADR-0021, HLD §7, D05): three zones and one subnet group per trust
# level. No NAT and no internet route outside the ALB subnets: filtered egress comes with the egress
# module's Network Firewall (ADR-0021 §3). VPC flow logs belong to the detection module.
#
# The subnets use AWS's default network ACL, which allows everything, and the VPC's local route joins
# them. Groups are therefore separated by security groups and NetworkPolicy, not by this module alone.
# iac_lint.py lists every route, gateway and security group rule this module may contain.

# The region the provider really uses, so the residency check cannot be satisfied by a string.
data "aws_region" "current" {}

locals {
  tags = {
    "psc:cell" = var.cell
    "psc:unit" = "network"
    "psc:env"  = var.environment
  }

  subnets = merge([
    for group, zones in var.subnet_cidrs : {
      for zone, cidr in zones : "${group}-${zone}" => { group = group, zone = zone, cidr = cidr }
    }
  ]...)

  # First and last address of every range as integers, for the containment and overlap checks
  # (cidrcontains exists in OpenTofu only).
  ranges = {
    for name, cidr in merge({ vpc = var.vpc_cidr, service = var.service_cidr }, { for k, s in local.subnets : k => s.cidr }) :
    name => {
      first = sum([for i, octet in split(".", split("/", cidr)[0]) : tonumber(octet) * pow(256, 3 - i)])
      last  = sum([for i, octet in split(".", split("/", cidr)[0]) : tonumber(octet) * pow(256, 3 - i)]) + pow(2, 32 - tonumber(split("/", cidr)[1])) - 1
    }
  }
  outside_vpc = [
    for k in keys(local.subnets) : k
    if local.ranges[k].first < local.ranges.vpc.first || local.ranges[k].last > local.ranges.vpc.last
  ]
  subnet_names = sort(keys(local.subnets))
  overlapping = flatten([
    for i, x in local.subnet_names : [
      for y in slice(local.subnet_names, i + 1, length(local.subnet_names)) : "${x} and ${y}"
      if local.ranges[x].first <= local.ranges[y].last && local.ranges[y].first <= local.ranges[x].last
    ]
  ])
  service_overlaps_vpc = local.ranges.service.first <= local.ranges.vpc.last && local.ranges.vpc.first <= local.ranges.service.last
}

resource "aws_vpc" "core" {
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true
  tags                 = merge(local.tags, { Name = "${var.cell}-core" })

  lifecycle {
    precondition {
      condition     = data.aws_region.current.region == var.region
      error_message = "The provider is configured for another region than the cell's."
    }
    precondition {
      condition     = length(local.outside_vpc) == 0
      error_message = "Subnets outside the VPC: ${join(", ", local.outside_vpc)}."
    }
    precondition {
      condition     = length(local.overlapping) == 0
      error_message = "Overlapping subnets: ${join(", ", local.overlapping)}."
    }
    precondition {
      condition     = !local.service_overlaps_vpc
      error_message = "service_cidr overlaps the VPC."
    }
  }
}

# The default security group and route table are emptied, so nothing works by accident through them.
# The empty lists are explicit, so a rule added by hand shows as drift.
resource "aws_default_security_group" "locked" {
  vpc_id  = aws_vpc.core.id
  ingress = []
  egress  = []
  tags    = merge(local.tags, { Name = "${var.cell}-default-unused" })
}

resource "aws_default_route_table" "locked" {
  default_route_table_id = aws_vpc.core.default_route_table_id
  route                  = []
  tags                   = merge(local.tags, { Name = "${var.cell}-default-unused" })
}

resource "aws_subnet" "this" {
  for_each = local.subnets

  vpc_id                  = aws_vpc.core.id
  cidr_block              = each.value.cidr
  availability_zone_id    = var.availability_zone_ids[each.value.zone]
  map_public_ip_on_launch = false
  tags                    = merge(local.tags, { Name = "${var.cell}-${each.key}", "psc:subnet-group" = each.value.group })
}

resource "aws_internet_gateway" "core" {
  vpc_id = aws_vpc.core.id
  tags   = merge(local.tags, { Name = "${var.cell}-core" })
}

# One route table per subnet, so the egress module can later add per-zone firewall routes to the app
# subnets alone. Only the ALB tables get a route here.
resource "aws_route_table" "this" {
  for_each = local.subnets

  vpc_id = aws_vpc.core.id
  tags   = merge(local.tags, { Name = "${var.cell}-${each.key}" })
}

resource "aws_route_table_association" "this" {
  for_each = local.subnets

  subnet_id      = aws_subnet.this[each.key].id
  route_table_id = aws_route_table.this[each.key].id
}

resource "aws_route" "alb_internet" {
  for_each = { for k, s in local.subnets : k => s if s.group == "alb" }

  route_table_id         = aws_route_table.this[each.key].id
  destination_cidr_block = "0.0.0.0/0"
  gateway_id             = aws_internet_gateway.core.id
}
