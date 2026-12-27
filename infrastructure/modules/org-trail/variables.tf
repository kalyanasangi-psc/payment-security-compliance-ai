variable "environment" {
  description = "Value of the psc:env tag: prod for the organisation itself, dev for a separate test organisation."
  type        = string
  validation {
    condition     = contains(["dev", "prod"], var.environment)
    error_message = "environment must be dev or prod."
  }
}

variable "region" {
  description = "Home region of the trail, the same as trail_region of modules/trail-archive. It must be one that every account has: an account without it would send nothing."
  type        = string
  validation {
    condition     = contains(jsondecode(file("${path.module}/../../policies/detection/manifest.json")).homeRegions, var.region)
    error_message = "region must be in homeRegions of policies/detection/manifest.json."
  }
  validation {
    condition     = contains(flatten(values(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies)), var.region)
    error_message = "region must be in policies/geographies.json."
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

variable "log_archive_account_id" {
  description = "The log-archive account, where every changed bucket raises an alarm of its own."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.log_archive_account_id)) && var.log_archive_account_id != var.management_account_id
    error_message = "log_archive_account_id must have 12 digits and be another account than the management account."
  }
}

variable "security_account_id" {
  description = "The security account (modules/guardduty), where a changed rule or topic of the findings raises an alarm."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.security_account_id)) && !contains([var.management_account_id, var.log_archive_account_id], var.security_account_id)
    error_message = "security_account_id must have 12 digits and be another account than the management and log-archive accounts."
  }
}

variable "organization_id" {
  description = "The organisation's ID, which begins the names of the log streams of its accounts."
  type        = string
  validation {
    condition     = can(regex("^o-[a-z0-9]{10,32}$", var.organization_id))
    error_message = "organization_id must look like o-a1b2c3d4e5."
  }
}

variable "trail_name" {
  description = "Name of the trail, the same as trail_name of modules/trail-archive: no other trail may write to the bucket."
  type        = string
  validation {
    condition     = can(regex("^psc-[a-z0-9-]{1,58}[a-z0-9]$", var.trail_name))
    error_message = "trail_name must begin with psc- and have lower-case letters, digits and hyphens."
  }
}

variable "bucket_name" {
  description = "Output bucket_name of modules/trail-archive for the same environment."
  type        = string
  validation {
    condition     = can(regex("^psc-${var.environment}-trail-[a-z0-9-]+-[a-z0-9]{8}$", var.bucket_name))
    error_message = "bucket_name must be the bucket of modules/trail-archive for this environment."
  }
}

variable "anchor_buckets" {
  description = "Names of all audit-anchor buckets (modules/audit-anchors), sorted. Every write to them is recorded."
  type        = list(string)
  validation {
    condition     = alltrue([for b in var.anchor_buckets : can(regex("^psc-[a-z0-9-]+-audit-anchors-[a-z0-9-]+-[a-z0-9]{8}$", b))])
    error_message = "Every name must be that of an audit-anchor bucket."
  }
  validation {
    condition     = length(distinct(var.anchor_buckets)) == length(var.anchor_buckets)
    error_message = "A bucket is named twice."
  }
}

variable "evidence_buckets" {
  description = "Names of all evidence buckets (modules/s3-evidence, not the quarantine or intermediate ones), sorted. Every deletion there is recorded."
  type        = list(string)
  validation {
    condition     = alltrue([for b in var.evidence_buckets : can(regex("^psc-[a-z0-9-]+-evidence-[a-z0-9-]+$", b))])
    error_message = "Every name must be that of an evidence bucket."
  }
  validation {
    condition     = length(distinct(var.evidence_buckets)) == length(var.evidence_buckets)
    error_message = "A bucket is named twice."
  }
}
