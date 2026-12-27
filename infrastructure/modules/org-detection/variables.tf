variable "environment" {
  description = "Value of the psc:env tag: prod for the organisation itself, dev for a separate test organisation."
  type        = string
  validation {
    condition     = contains(["dev", "prod"], var.environment)
    error_message = "environment must be dev or prod."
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

variable "security_account_id" {
  description = "The security account, which manages GuardDuty and Security Hub and holds no customer data. AWS advises against the management account."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.security_account_id)) && var.security_account_id != var.management_account_id
    error_message = "security_account_id must have 12 digits and be another account than the management account."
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

variable "home_region" {
  description = "Region where the findings of all regions arrive. One that AWS enables by default. The same in modules/org-detection, modules/guardduty and modules/security-hub."
  type        = string
  validation {
    condition     = contains(jsondecode(file("${path.module}/../../policies/detection/manifest.json")).homeRegions, var.home_region)
    error_message = "home_region must be in homeRegions of policies/detection/manifest.json."
  }
}

variable "security_hub_regions" {
  description = "Regions whose settings Security Hub checks: home_region, the primary, DR and third regions of all cells, and N. Virginia, where AWS keeps global services. The same list in modules/org-detection and modules/security-hub."
  type        = list(string)
  validation {
    condition     = alltrue([for r in var.security_hub_regions : contains(flatten(values(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies)), r)])
    error_message = "Every region must be in policies/geographies.json."
  }
  validation {
    condition     = length(distinct(var.security_hub_regions)) == length(var.security_hub_regions)
    error_message = "A region is named twice."
  }
  validation {
    condition     = contains(var.security_hub_regions, var.home_region)
    error_message = "The home region is missing."
  }
  validation {
    condition     = contains(var.security_hub_regions, jsondecode(file("${path.module}/../../policies/detection/security-hub.json")).globalRegion)
    error_message = "The region of AWS's global services is missing."
  }
  validation {
    condition     = length(setsubtract(var.security_hub_regions, concat(jsondecode(file("${path.module}/../../policies/detection/guardduty.json")).regions, var.optin_regions))) == 0
    error_message = "A region that AWS does not enable by default must be in optin_regions too."
  }
}
