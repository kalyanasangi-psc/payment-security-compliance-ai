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

variable "platform_unit_id" {
  description = "The organisational unit that holds every platform account, and not the management account."
  type        = string
  validation {
    # Not the organisation's root (r-...).
    condition     = can(regex("^ou-[0-9a-z]{4,32}-[0-9a-z]{8,32}$", var.platform_unit_id))
    error_message = "platform_unit_id must be the ID of an organisational unit."
  }
}

variable "log_archive_account_id" {
  description = "The log-archive account."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.log_archive_account_id))
    error_message = "log_archive_account_id must have 12 digits."
  }
  validation {
    condition     = !contains([var.management_account_id, var.ci_account_id], var.log_archive_account_id)
    error_message = "The log-archive account must be an account of its own."
  }
}

variable "security_account_id" {
  description = "The security account, which manages GuardDuty and Security Hub. Only there can findings of Security Hub be changed. The same as in modules/org-detection, modules/guardduty, modules/security-hub and modules/org-trail."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.security_account_id))
    error_message = "security_account_id must have 12 digits."
  }
  validation {
    condition     = !contains([var.management_account_id, var.ci_account_id, var.log_archive_account_id], var.security_account_id)
    error_message = "The security account must be an account of its own."
  }
}

variable "core_accounts" {
  description = "The DR region of each core account, by account ID. Only accounts named here get the core rule and the tenant-key guard. Empty until the first core account exists."
  type        = map(string)
  validation {
    condition     = alltrue([for account in keys(var.core_accounts) : can(regex("^[0-9]{12}$", account))])
    error_message = "Every core account must have 12 digits."
  }
  validation {
    condition     = length(setintersection(keys(var.core_accounts), [var.management_account_id, var.ci_account_id, var.log_archive_account_id, var.security_account_id])) == 0
    error_message = "A core account must be an account of its own."
  }
  validation {
    condition     = alltrue([for r in values(var.core_accounts) : contains(flatten(values(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies)), r)])
    error_message = "Every DR region must be in policies/geographies.json."
  }
}

variable "other_accounts" {
  description = "Every other account in the platform unit, for example testing and pack signing. They get only the rule for all platform accounts."
  type        = set(string)
  validation {
    condition     = alltrue([for account in var.other_accounts : can(regex("^[0-9]{12}$", account))])
    error_message = "Every account must have 12 digits."
  }
  validation {
    condition     = length(setintersection(var.other_accounts, concat([var.management_account_id, var.ci_account_id, var.log_archive_account_id, var.security_account_id], keys(var.core_accounts)))) == 0
    error_message = "other_accounts names an account that already has a role here."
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
