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

variable "account_id" {
  description = "The cell's core account."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "account_id must have 12 digits."
  }
}

variable "eks_cluster_arn" {
  description = "The cell's EKS cluster. Only its pods may take the role."
  type        = string
  validation {
    condition     = can(regex("^arn:aws:eks:${var.region}:${var.account_id}:cluster/[A-Za-z0-9][A-Za-z0-9_-]{0,99}$", var.eks_cluster_arn))
    error_message = "eks_cluster_arn must be a cluster in this account and region."
  }
}

variable "master_secret_arn" {
  description = "Where AWS keeps the emergency password of the business database, from modules/data: master_secret_arns.business."
  type        = string
  validation {
    condition     = can(regex("^arn:aws:secretsmanager:${var.region}:${var.account_id}:secret:rds!db-[0-9a-f-]{36}-[A-Za-z0-9]{6}$", var.master_secret_arn))
    error_message = "master_secret_arn must be the secret that AWS keeps for a database in this account and region."
  }
}
