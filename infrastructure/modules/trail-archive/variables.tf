variable "environment" {
  description = "prod for the organisation itself: its record is locked in compliance mode, which cannot be undone. dev only for a separate test organisation."
  type        = string
  validation {
    condition     = contains(["dev", "prod"], var.environment)
    error_message = "environment must be dev or prod."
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
  description = "Primary and DR regions of all cells."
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

variable "management_account_id" {
  description = "The organisation's management account, which owns the trail."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.management_account_id)) && var.management_account_id != var.log_archive_account_id
    error_message = "management_account_id must have 12 digits and be another account than the log archive."
  }
}

variable "organization_id" {
  description = "The organisation's ID, under which CloudTrail stores the record of its accounts."
  type        = string
  validation {
    condition     = can(regex("^o-[a-z0-9]{10,32}$", var.organization_id))
    error_message = "organization_id must look like o-a1b2c3d4e5."
  }
}

variable "trail_name" {
  description = "Name of the organisation trail. Only this trail may write."
  type        = string
  validation {
    condition     = can(regex("^[A-Za-z0-9][A-Za-z0-9._-]{1,126}[A-Za-z0-9]$", var.trail_name))
    error_message = "trail_name must have 3 to 128 letters, digits, dots, underscores or hyphens."
  }
}

variable "trail_region" {
  description = "Home region of the trail, which is part of its ARN."
  type        = string
  validation {
    condition     = contains(flatten(values(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies)), var.trail_region)
    error_message = "trail_region must be in policies/geographies.json."
  }
}
