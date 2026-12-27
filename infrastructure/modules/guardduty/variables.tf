variable "environment" {
  description = "Value of the psc:env tag: prod for the organisation itself, dev for a separate test organisation."
  type        = string
  validation {
    condition     = contains(["dev", "prod"], var.environment)
    error_message = "environment must be dev or prod."
  }
}

variable "home_region" {
  description = "Region of the alarm and its topic, where the findings of all regions arrive. One that AWS enables by default."
  type        = string
  validation {
    condition     = contains(jsondecode(file("${path.module}/../../policies/detection/manifest.json")).homeRegions, var.home_region)
    error_message = "home_region must be in homeRegions of policies/detection/manifest.json."
  }
}

variable "security_account_id" {
  description = "The security account, in which this module is applied: GuardDuty's administrator, named by modules/org-detection."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.security_account_id))
    error_message = "security_account_id must have 12 digits."
  }
}

variable "organization_id" {
  description = "The organisation's ID."
  type        = string
  validation {
    condition     = can(regex("^o-[a-z0-9]{10,32}$", var.organization_id))
    error_message = "organization_id must look like o-a1b2c3d4e5."
  }
}

variable "optin_regions" {
  description = "Regions that the organisation has switched on, sorted. The same list in modules/org-detection and modules/guardduty: AWS leaves these off, so nobody can act there before that."
  type        = list(string)
  default     = []
  validation {
    condition     = alltrue([for r in var.optin_regions : can(regex("^[a-z]{2}-[a-z]+-[1-9]$", r))])
    error_message = "Every entry must be the name of a region."
  }
  validation {
    condition     = length(distinct(var.optin_regions)) == length(var.optin_regions)
    error_message = "A region is named twice."
  }
  validation {
    condition     = length(setintersection(var.optin_regions, jsondecode(file("${path.module}/../../policies/detection/guardduty.json")).regions)) == 0
    error_message = "Only regions that are not in policies/detection/guardduty.json already."
  }
}
