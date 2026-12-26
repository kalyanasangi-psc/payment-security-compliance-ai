variable "cell" {
  description = "Cell name, for example cell-1 (ADR-0024)."
  type        = string
  validation {
    condition     = can(regex("^cell-[1-9][0-9]{0,2}$", var.cell))
    error_message = "cell must look like cell-1."
  }
}

variable "environment" {
  description = "Environment of the cell. It decides how long and how firmly anchors are locked: prod in compliance mode, which cannot be undone."
  type        = string
  validation {
    condition     = contains(["dev", "staging", "prod"], var.environment)
    error_message = "environment must be dev, staging or prod."
  }
}

variable "geography" {
  description = "Residency geography of the bucket. Must be listed in policies/geographies.json."
  type        = string
  validation {
    condition     = contains(keys(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies), var.geography)
    error_message = "geography is not approved in policies/geographies.json."
  }
}

variable "region" {
  description = "AWS region of the bucket: the third region of the geography (D-19)."
  type        = string
  validation {
    condition     = contains(try(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies[var.geography], []), var.region)
    error_message = "region is not in the geography (policies/geographies.json)."
  }
  validation {
    condition     = !contains(var.cell_regions, var.region)
    error_message = "The bucket must lie outside the primary and DR regions."
  }
}

variable "cell_regions" {
  description = "Primary and DR region of the cell."
  type        = set(string)
  validation {
    condition     = length(var.cell_regions) >= 2 && alltrue([for r in var.cell_regions : contains(flatten(values(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies)), r)])
    error_message = "At least a primary and a DR region are needed, all from policies/geographies.json."
  }
}

variable "log_archive_account_id" {
  description = "The log-archive account, which owns the bucket."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.log_archive_account_id))
    error_message = "log_archive_account_id must have 12 digits."
  }
}

variable "name_suffix" {
  description = "Random part of the bucket name, which is unique across all of AWS. Fixed once the bucket exists."
  type        = string
  validation {
    condition     = can(regex("^[a-z0-9]{8}$", var.name_suffix)) && !can(regex("^[0-9]+$", var.name_suffix))
    error_message = "name_suffix must have 8 lower-case letters and digits, not digits only."
  }
}

variable "core_account_id" {
  description = "The cell's core account, in which the batcher and the restore tool run."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.core_account_id))
    error_message = "core_account_id must have 12 digits."
  }
  validation {
    condition     = var.core_account_id != var.log_archive_account_id
    error_message = "The log archive must be an account of its own."
  }
}

variable "current_epoch" {
  description = "The audit epoch whose anchors may be written: 0 at first, one more after each restore, and none while a restore runs (ADR-0017 amendment 2, point 8)."
  type        = string
  validation {
    condition     = can(regex("^(none|0|[1-9][0-9]{0,3})$", var.current_epoch))
    error_message = "current_epoch must be none or a number from 0 to 9999."
  }
}
