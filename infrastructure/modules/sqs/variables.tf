variable "cell" {
  description = "Cell name, for example cell-1 (ADR-0024)."
  type        = string
  validation {
    condition     = can(regex("^cell-[1-9][0-9]{0,2}$", var.cell))
    error_message = "cell must look like cell-1."
  }
}

variable "environment" {
  description = "Environment name for the psc:env tag and the queue names."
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
  description = "AWS region of the queues. Must belong to the cell's geography."
  type        = string
  validation {
    condition     = contains(try(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies[var.geography], []), var.region)
    error_message = "region is not in the cell's geography (policies/geographies.json)."
  }
}

variable "account_id" {
  description = "The cell's core account. Queue ARNs and principals in the queue policies are built from it."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "account_id must have 12 digits."
  }
}

variable "quarantine_bucket" {
  description = "The cell's quarantine bucket, from modules/s3-evidence (bucket_names). Its events feed the scan queue."
  type        = string
  validation {
    condition     = can(regex("^psc-${var.cell}-${var.environment}-quarantine-${var.region}-[a-z0-9]{8}$", var.quarantine_bucket))
    error_message = "quarantine_bucket must be the quarantine bucket of this cell, environment and region."
  }
}

variable "sqs_endpoint_ids" {
  description = "SQS interface endpoints of the cell. The stages reach the queues through these only."
  type        = set(string)
  validation {
    condition     = length(var.sqs_endpoint_ids) > 0 && alltrue([for id in var.sqs_endpoint_ids : can(regex("^vpce-[0-9a-f]{8,17}$", id))])
    error_message = "At least one endpoint id is needed, and each must look like vpce-0123456789abcdef0."
  }
}
