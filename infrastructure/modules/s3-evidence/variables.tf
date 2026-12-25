variable "cell" {
  description = "Cell name, for example cell-1 (ADR-0024)."
  type        = string
  validation {
    condition     = can(regex("^cell-[1-9][0-9]{0,2}$", var.cell))
    error_message = "cell must look like cell-1."
  }
}

variable "environment" {
  description = "Environment name for the psc:env tag and the bucket names."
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
  description = "AWS region of the buckets. Must belong to the cell's geography."
  type        = string
  validation {
    condition     = contains(try(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies[var.geography], []), var.region)
    error_message = "region is not in the cell's geography (policies/geographies.json)."
  }
}

variable "account_id" {
  description = "The cell's core account. Principals in the bucket policies are built from it."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "account_id must have 12 digits."
  }
}

variable "name_suffix" {
  description = "Random part of the bucket names, which are unique across all of AWS. Fixed once the buckets exist. Not an account id: browsers see the quarantine bucket's name."
  type        = string
  validation {
    condition     = can(regex("^[a-z0-9]{8}$", var.name_suffix)) && !can(regex("^[0-9]+$", var.name_suffix))
    error_message = "name_suffix must have 8 lower-case letters and digits, not digits only."
  }
}

variable "quarantine_key_arn" {
  description = "The quarantine key, from modules/kms (service_key_arns)."
  type        = string
  validation {
    condition     = can(regex("^arn:aws:kms:${var.region}:${var.account_id}:key/[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$", var.quarantine_key_arn))
    error_message = "quarantine_key_arn must be a single-Region key of this account and region, given by key ARN. Tenant keys are multi-Region keys."
  }
}

variable "s3_endpoint_ids" {
  description = "S3 endpoints of the cell's core network. Object requests are accepted through these only, except uploads to quarantine."
  type        = set(string)
  validation {
    condition     = length(var.s3_endpoint_ids) > 0 && alltrue([for id in var.s3_endpoint_ids : can(regex("^vpce-[0-9a-f]{8,17}$", id))])
    error_message = "At least one endpoint id is needed, and each must look like vpce-0123456789abcdef0."
  }
}

variable "parser_s3_endpoint_id" {
  description = "The parser tasks' own S3 endpoint, from modules/parser. The quarantine and intermediate buckets accept requests through it, the evidence bucket does not."
  type        = string
  validation {
    condition     = can(regex("^vpce-[0-9a-f]{8,17}$", var.parser_s3_endpoint_id)) && !contains(var.s3_endpoint_ids, var.parser_s3_endpoint_id)
    error_message = "parser_s3_endpoint_id must look like vpce-0123456789abcdef0 and be another endpoint than the core network's."
  }
}

variable "portal_origins" {
  description = "Exact origins of the customer portal, whose pages upload files to quarantine."
  type        = set(string)
  validation {
    condition     = length(var.portal_origins) > 0 && alltrue([for o in var.portal_origins : can(regex("^https://([a-z0-9]([a-z0-9-]*[a-z0-9])?[.])+[a-z]{2,}$", o))])
    error_message = "Each origin must be https:// and a host name, without wildcard, port or path."
  }
}
