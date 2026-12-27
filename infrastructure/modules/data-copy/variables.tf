variable "cell" {
  description = "Cell name, for example cell-1 (ADR-0024)."
  type        = string
  validation {
    condition     = can(regex("^cell-[1-9][0-9]{0,2}$", var.cell))
    error_message = "cell must look like cell-1."
  }
}

variable "environment" {
  description = "Environment name. Part of the databases' names; it changes no setting."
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

variable "account_id" {
  description = "The core account of the cell."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "account_id must have 12 digits."
  }
}

variable "primary_region" {
  description = "Region of the databases. Must belong to the geography."
  type        = string
  validation {
    condition     = contains(try(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies[var.geography], []), var.primary_region)
    error_message = "primary_region is not in the cell's geography (policies/geographies.json)."
  }
}

variable "region" {
  description = "Region of the copies: the cell's second region, in the same geography."
  type        = string
  validation {
    condition     = contains(try(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies[var.geography], []), var.region)
    error_message = "region is not in the cell's geography (policies/geographies.json)."
  }
  validation {
    condition     = var.region != var.primary_region
    error_message = "The copies must lie in another region than the databases."
  }
}

variable "database_arns" {
  description = "Both databases, from modules/data."
  type        = object({ business = string, checkpoint = string })
  validation {
    condition     = alltrue([for db, arn in var.database_arns : can(regex("^arn:aws:rds:${var.primary_region}:${var.account_id}:db:psc-${var.cell}-${var.environment}-${db}-g[1-9][0-9]?$", arn))])
    error_message = "database_arns must name the two databases of this cell, account and first region."
  }
}

variable "database_key_arn" {
  description = "The cell database key of the second region, from modules/kms applied there (service_key_arns)."
  type        = string
  validation {
    condition     = can(regex("^arn:aws:kms:${var.region}:${var.account_id}:key/[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$", var.database_key_arn))
    error_message = "database_key_arn must be a single-Region key of this account and of the second region, given by key ARN."
  }
}
