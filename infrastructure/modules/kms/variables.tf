variable "cell" {
  description = "Cell name, for example cell-1 (ADR-0024), or shared for the ci and pack_signing accounts, whose keys serve every cell (D-23)."
  type        = string
  validation {
    condition     = can(regex("^(cell-[1-9][0-9]{0,2}|shared)$", var.cell))
    error_message = "cell must look like cell-1, or be shared."
  }
  validation {
    condition     = contains(["ci", "pack_signing"], var.account) == (var.cell == "shared")
    error_message = "The keys of the ci and pack_signing accounts are shared by all cells; those of core and testing belong to one cell."
  }
}

variable "environment" {
  description = "Environment name for the psc:env tag."
  type        = string
  validation {
    condition     = contains(["dev", "staging", "prod"], var.environment)
    error_message = "environment must be dev, staging or prod."
  }
}

variable "geography" {
  description = "Residency geography of the cell, or of the shared account's home region. Must be listed in policies/geographies.json."
  type        = string
  validation {
    condition     = contains(keys(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies), var.geography)
    error_message = "geography is not approved in policies/geographies.json."
  }
}

variable "region" {
  description = "AWS region of the cell, or the shared account's home region. Must belong to the geography."
  type        = string
  validation {
    condition     = contains(try(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies[var.geography], []), var.region)
    error_message = "region is not in the cell's geography (policies/geographies.json)."
  }
}

variable "account" {
  description = "The account this root manages. The module creates only the keys the manifest places there."
  type        = string
  validation {
    condition     = contains(["core", "testing", "ci", "pack_signing"], var.account)
    error_message = "account must be core, testing, ci or pack_signing."
  }
}

variable "account_ids" {
  description = "Account ids per HLD §7. Principals in the key policies are built from them."
  type        = object({ core = string, testing = string, ci = string, pack_signing = string })
  validation {
    condition     = alltrue([for id in values(var.account_ids) : can(regex("^[0-9]{12}$", id))])
    error_message = "Every account id must have 12 digits."
  }
  validation {
    condition     = length(distinct(values(var.account_ids))) == 4
    error_message = "The four accounts must be different: the separation of keys depends on it."
  }
}

variable "signing_key_generations" {
  description = "Signing keys by manifest name. all: every generation that must exist. published: those whose public key verifiers already have, stated by the operator (nothing here can check it). active: the one the alias points to. disabled: retired or compromised ones, which stay disabled on every apply. A key not listed has generation 1 only. To rotate (ADR-0030 §3): add a generation to all and apply; publish its public key; then add it to published, change active and apply again."
  type = map(object({
    all       = set(string)
    published = set(string)
    active    = string
    disabled  = optional(set(string), [])
  }))
  default = {}
  validation {
    condition     = alltrue(flatten([for g in values(var.signing_key_generations) : [for x in g.all : can(regex("^[1-9][0-9]{0,2}$", x))]]))
    error_message = "Generations are numbers from 1 to 999."
  }
  validation {
    condition     = alltrue([for g in values(var.signing_key_generations) : length(setsubtract(setunion(g.published, g.disabled), g.all)) == 0])
    error_message = "Published and disabled generations must exist in all."
  }
  validation {
    condition     = alltrue([for g in values(var.signing_key_generations) : contains(g.published, g.active)])
    error_message = "The active generation must be published first, or verifiers reject what it signs."
  }
  validation {
    condition     = alltrue([for g in values(var.signing_key_generations) : !contains(g.disabled, g.active)])
    error_message = "A disabled generation cannot be the active one."
  }
}

variable "disabled_service_keys" {
  description = "Service keys to keep disabled, for example during an incident. Without this, the next apply would enable a key again that an admin disabled by hand. Whatever the key encrypts is unreadable meanwhile."
  type        = set(string)
  default     = []
}
