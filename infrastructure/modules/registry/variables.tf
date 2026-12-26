variable "environment" {
  description = "Value of the psc:env tag. The registry itself serves every environment."
  type        = string
  validation {
    condition     = contains(["dev", "staging", "prod"], var.environment)
    error_message = "environment must be dev, staging or prod."
  }
}

variable "region" {
  description = "The region this root applies the module in: the home region or one of the copies."
  type        = string
  validation {
    condition     = var.region == var.home_region || contains(var.copy_regions, var.region)
    error_message = "region must be the home region or one of copy_regions."
  }
}

variable "home_region" {
  description = "The region CI pushes to. The same in every root of the registry."
  type        = string
  validation {
    condition     = contains(flatten(values(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies)), var.home_region)
    error_message = "home_region is not in policies/geographies.json."
  }
}

variable "copy_regions" {
  description = "Every other region that runs a cell, and every DR region. The same in every root of the registry."
  type        = set(string)
  validation {
    condition     = alltrue([for r in var.copy_regions : contains(flatten(values(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies)), r)])
    error_message = "Every copy region must be in policies/geographies.json."
  }
  validation {
    condition     = !contains(var.copy_regions, var.home_region)
    error_message = "The home region cannot be a copy of itself."
  }
}

variable "account_id" {
  description = "The CI account, which holds the registry."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "account_id must have 12 digits."
  }
}

variable "core_account_ids" {
  description = "The core accounts of all cells and environments. Their pulling roles are named in policies/ecr/manifest.json."
  type        = set(string)
  validation {
    condition     = length(var.core_account_ids) > 0 && alltrue([for id in var.core_account_ids : can(regex("^[0-9]{12}$", id))])
    error_message = "At least one core account is needed, and each must have 12 digits."
  }
  validation {
    condition     = !contains(var.core_account_ids, var.account_id)
    error_message = "The CI account cannot be a core account: whoever runs images must not hold the registry."
  }
}
