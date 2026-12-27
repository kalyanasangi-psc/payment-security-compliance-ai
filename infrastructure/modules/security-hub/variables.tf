variable "environment" {
  description = "Value of the psc:env tag: prod for the organisation itself, dev for a separate test organisation."
  type        = string
  validation {
    condition     = contains(["dev", "prod"], var.environment)
    error_message = "environment must be dev or prod."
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

variable "security_account_id" {
  description = "The security account, in which this module is applied: Security Hub's administrator, named by modules/org-detection."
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

variable "organization_root_id" {
  description = "The organisation's root, to which the checks are applied. An output of modules/org-detection."
  type        = string
  validation {
    condition     = can(regex("^r-[a-z0-9]{4,32}$", var.organization_root_id))
    error_message = "organization_root_id must look like r-a1b2."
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
}
