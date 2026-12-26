variable "environment" {
  description = "Value of the psc:env tag. The CI account itself serves every environment."
  type        = string
  validation {
    condition     = contains(["dev", "staging", "prod"], var.environment)
    error_message = "environment must be dev, staging or prod."
  }
}

variable "management_account_id" {
  description = "The organisation's management account, in which this module is applied."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.management_account_id))
    error_message = "management_account_id must have 12 digits."
  }
}

variable "ci_account_id" {
  description = "The CI account, which holds the registry. SCPs have no effect in the management account."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.ci_account_id))
    error_message = "ci_account_id must have 12 digits."
  }
  validation {
    condition     = var.ci_account_id != var.management_account_id
    error_message = "The CI account cannot be the management account, where an SCP has no effect."
  }
}

variable "registry_regions" {
  description = "The registry's home region and all its copy regions, the same as in the roots of modules/registry. ECR is closed in every other region, also for pulling AWS's own images, so a cluster of the CI account must run in one of these."
  type        = set(string)
  validation {
    condition     = length(var.registry_regions) > 0
    error_message = "At least the registry's home region is needed."
  }
  validation {
    condition     = alltrue([for r in var.registry_regions : contains(flatten(values(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies)), r)])
    error_message = "Every registry region must be in policies/geographies.json."
  }
}
