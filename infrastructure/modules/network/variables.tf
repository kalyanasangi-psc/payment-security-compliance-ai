variable "cell" {
  description = "Cell name, for example cell-1 (ADR-0024)."
  type        = string
  validation {
    condition     = can(regex("^cell-[1-9][0-9]{0,2}$", var.cell))
    error_message = "cell must look like cell-1."
  }
}

variable "environment" {
  description = "Environment name for the psc:env tag."
  type        = string
  validation {
    condition     = contains(["dev", "staging", "prod"], var.environment)
    error_message = "environment must be dev, staging or prod."
  }
}

variable "geography" {
  description = "Residency geography of the cell. Must be listed in policies/geographies.json."
  type        = string
  validation {
    condition     = contains(keys(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies), var.geography)
    error_message = "geography is not approved in policies/geographies.json."
  }
}

variable "region" {
  description = "AWS region of the cell. Must belong to the geography."
  type        = string
  validation {
    condition     = contains(try(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies[var.geography], []), var.region)
    error_message = "region is not in the cell's geography (policies/geographies.json)."
  }
}

variable "availability_zone_ids" {
  description = "Zone ids (not names, which differ between accounts) for zones a, b and c."
  type        = object({ a = string, b = string, c = string })
  validation {
    condition     = alltrue([for z in values(var.availability_zone_ids) : can(regex("^[a-z]{2,5}[0-9]-az[0-9]$", z))]) && length(distinct(values(var.availability_zone_ids))) == 3
    error_message = "Three different zone ids are needed, such as abc1-az1."
  }
}

variable "vpc_cidr" {
  description = "Private IPv4 range of the VPC."
  type        = string
  validation {
    condition     = can(regex("^[0-9.]+/[0-9]+$", var.vpc_cidr)) && try(cidrsubnet(var.vpc_cidr, 0, 0) == var.vpc_cidr, false)
    error_message = "vpc_cidr must be an IPv4 CIDR without host bits."
  }
  validation {
    condition     = try(tonumber(split("/", var.vpc_cidr)[1]) >= 16 && tonumber(split("/", var.vpc_cidr)[1]) <= 24, false)
    error_message = "vpc_cidr must be between /16 and /24."
  }
  # The Kubernetes internet-egress rule excludes exactly these ranges (infrastructure/k8s), so a VPC
  # outside them would make its own addresses reachable as "internet".
  validation {
    condition     = can(regex("^(10\\.|172\\.(1[6-9]|2[0-9]|3[01])\\.|192\\.168\\.|100\\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\\.)", var.vpc_cidr))
    error_message = "vpc_cidr must be private (RFC 1918) or shared (100.64.0.0/10) address space."
  }
}

variable "service_cidr" {
  description = "Kubernetes service range of the EKS cluster. Must not overlap the VPC."
  type        = string
  validation {
    condition     = can(regex("^[0-9.]+/(1[2-9]|2[0-4])$", var.service_cidr)) && try(cidrsubnet(var.service_cidr, 0, 0) == var.service_cidr, false)
    error_message = "service_cidr must be an IPv4 CIDR without host bits, from /12 to /24."
  }
  validation {
    condition     = can(regex("^(10\\.|172\\.(1[6-9]|2[0-9]|3[01])\\.|192\\.168\\.)", var.service_cidr))
    error_message = "service_cidr must be RFC 1918 address space."
  }
}

variable "subnet_cidrs" {
  description = "One subnet per group and zone. Nodes and pods share the app subnets (VPC CNI)."
  type = object({
    alb           = object({ a = string, b = string, c = string })
    app           = object({ a = string, b = string, c = string })
    parser        = object({ a = string, b = string, c = string })
    endpoint      = object({ a = string, b = string, c = string })
    business_db   = object({ a = string, b = string, c = string })
    checkpoint_db = object({ a = string, b = string, c = string })
  })
  validation {
    condition     = alltrue(flatten([for g in values(var.subnet_cidrs) : [for c in values(g) : can(regex("^[0-9.]+/[0-9]+$", c)) && try(cidrsubnet(c, 0, 0) == c, false)]]))
    error_message = "Every subnet must be an IPv4 CIDR without host bits."
  }
  validation {
    condition     = alltrue(flatten([for g in values(var.subnet_cidrs) : [for c in values(g) : try(tonumber(split("/", c)[1]) <= 28, false)]]))
    error_message = "AWS subnets cannot be smaller than /28."
  }
}

variable "endpoint_policies" {
  description = "Policy JSON for every interface endpoint, from the reviewed templates in policies/. Without one, AWS allows every action. The checks here catch a missing policy and crude allow-all statements only; review and a policy linter judge the content."
  type        = map(string)
  validation {
    condition = toset(keys(var.endpoint_policies)) == toset([
      "bedrock-runtime", "ec2", "ecr.api", "ecr.dkr", "eks-auth", "elasticloadbalancing", "kms", "logs", "s3", "secretsmanager", "sqs", "sts",
    ])
    error_message = "endpoint_policies needs exactly one policy for every endpoint."
  }
  validation {
    condition = alltrue([
      for p in values(var.endpoint_policies) :
      length(flatten([try(jsondecode(p).Statement, [])])) > 0 && alltrue([
        for s in flatten([try(jsondecode(p).Statement, [])]) :
        contains(["Allow", "Deny"], try(s.Effect, "")) && (can(s.Action) || can(s.NotAction))
      ])
    ])
    error_message = "Every endpoint policy must be JSON whose statements have an Effect and actions."
  }
  validation {
    condition = alltrue(flatten([
      for p in values(var.endpoint_policies) : [
        for s in flatten([try(jsondecode(p).Statement, [])]) :
        try(s.Effect, "") != "Allow" || (
          !can(s.NotAction) && !can(s.NotResource) && !can(s.NotPrincipal) && (
            length(try(s.Condition, {})) > 0 ||
            !anytrue([for a in flatten([try(s.Action, "*")]) : endswith(a, "*") && !can(regex(":[A-Za-z]", a))]) ||
            !anytrue([for r in flatten([try(s.Resource, "*")]) : can(regex("^(\\*|arn:[^:]*:[^:]*:[^:]*:[^:]*:\\*)$", r))])
          )
        )
      ]
    ]))
    error_message = "An endpoint policy allows everything (every action on every resource without a condition), or allows by exclusion."
  }
}
