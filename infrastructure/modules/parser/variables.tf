variable "cell" {
  description = "Cell name, for example cell-1 (ADR-0024)."
  type        = string
  validation {
    condition     = can(regex("^cell-[1-9][0-9]{0,2}$", var.cell))
    error_message = "cell must look like cell-1."
  }
}

variable "environment" {
  description = "Environment name for the psc:env tag and the names."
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

variable "account_id" {
  description = "The cell's core account."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "account_id must have 12 digits."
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
  description = "Private IPv4 range of the parsers' own VPC; each zone gets a quarter. Every running task takes one address. It is connected to no other network, but should not overlap one all the same."
  type        = string
  validation {
    condition     = can(regex("^[0-9.]+/(2[0-4])$", var.vpc_cidr)) && try(cidrsubnet(var.vpc_cidr, 0, 0) == var.vpc_cidr, false)
    error_message = "vpc_cidr must be an IPv4 CIDR without host bits, from /20 to /24."
  }
  validation {
    condition     = can(regex("^(10\\.|172\\.(1[6-9]|2[0-9]|3[01])\\.|192\\.168\\.)", var.vpc_cidr))
    error_message = "vpc_cidr must be private (RFC 1918) address space."
  }
}

variable "quarantine_bucket" {
  description = "The cell's quarantine bucket, from modules/s3-evidence (bucket_names)."
  type        = string
  validation {
    condition     = can(regex("^psc-${var.cell}-${var.environment}-quarantine-${var.region}-[a-z0-9]{8}$", var.quarantine_bucket))
    error_message = "quarantine_bucket must be the quarantine bucket of this cell, environment and region."
  }
}

variable "intermediate_bucket" {
  description = "The cell's intermediate bucket, from modules/s3-evidence (bucket_names)."
  type        = string
  validation {
    condition     = can(regex("^psc-${var.cell}-${var.environment}-intermediate-${var.region}-[a-z0-9]{8}$", var.intermediate_bucket))
    error_message = "intermediate_bucket must be the intermediate bucket of this cell, environment and region."
  }
}

variable "image" {
  description = "The parser image: repository psc-parser in this region's ECR, fixed by digest. ECS does not check its signature, so the pipeline that sets this value must do so first."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}\\.dkr\\.ecr\\.${var.region}\\.amazonaws\\.com/psc-parser@sha256:[0-9a-f]{64}$", var.image))
    error_message = "image must be psc-parser in this region's ECR, with a sha256 digest and no tag."
  }
}

variable "eks_cluster_arn" {
  description = "The cell's EKS cluster. Only its pods may take the launcher's role."
  type        = string
  validation {
    condition     = can(regex("^arn:aws:eks:${var.region}:${var.account_id}:cluster/[A-Za-z0-9][A-Za-z0-9_-]{0,99}$", var.eks_cluster_arn))
    error_message = "eks_cluster_arn must be a cluster in this account and region."
  }
}
