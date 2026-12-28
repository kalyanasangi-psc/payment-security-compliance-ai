variable "cell" {
  description = "Cell name, for example cell-1 (ADR-0024)."
  type        = string
  validation {
    condition     = can(regex("^cell-[1-9][0-9]{0,2}$", var.cell))
    error_message = "cell must look like cell-1."
  }
}

variable "environment" {
  description = "Environment name. Part of the names and the psc:env tag; it changes no setting."
  type        = string
  validation {
    condition     = contains(["dev", "staging", "prod"], var.environment)
    error_message = "environment must be dev, staging or prod."
  }
}

variable "geography" {
  description = "Residency geography of the cell. Must be listed in policies/geographies.json."
  type        = string
  validation {
    condition     = contains(keys(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies), var.geography)
    error_message = "geography is not approved in policies/geographies.json."
  }
}

variable "account_id" {
  description = "The core account of the cell."
  type        = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "account_id must have 12 digits."
  }
}

variable "region" {
  description = "AWS region of the cell. Must belong to the geography."
  type        = string
  validation {
    condition     = contains(try(jsondecode(file("${path.module}/../../policies/geographies.json")).geographies[var.geography], []), var.region)
    error_message = "region is not in the cell's geography (policies/geographies.json)."
  }
}

variable "vpc_id" {
  description = "The core VPC, from modules/network."
  type        = string
  validation {
    condition     = can(regex("^vpc-([0-9a-f]{8}|[0-9a-f]{17})$", var.vpc_id))
    error_message = "vpc_id must be a VPC id."
  }
}

variable "subnet_ids" {
  description = "Subnets of each database by zone, from modules/network: subnet_ids.business_db and subnet_ids.checkpoint_db."
  type = object({
    business   = object({ a = string, b = string, c = string })
    checkpoint = object({ a = string, b = string, c = string })
  })
  validation {
    condition     = alltrue(flatten([for zones in values(var.subnet_ids) : [for id in values(zones) : can(regex("^subnet-([0-9a-f]{8}|[0-9a-f]{17})$", id))]]))
    error_message = "Every subnet must be given by its id."
  }
  validation {
    condition     = length(distinct(flatten([for zones in values(var.subnet_ids) : values(zones)]))) == 6
    error_message = "Each database needs three subnets of its own."
  }
}

variable "database_key_arn" {
  description = "The cell database key, from modules/kms (service_key_arns)."
  type        = string
  validation {
    condition     = can(regex("^arn:aws:kms:${var.region}:${var.account_id}:key/[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$", var.database_key_arn))
    error_message = "database_key_arn must be a single-Region key of this account and region, given by key ARN."
  }
}

variable "generations" {
  description = "Part of each database's name. Starts at 1 in every new cell and goes up by one at every restore and only then (the audit batcher takes a higher number for a restored database), as part of the restore procedure (infrastructure/README.md). A change without it is refused by the log groups, or renames the running database."
  type        = object({ business = number, checkpoint = number })
  validation {
    condition     = alltrue([for g in values(var.generations) : g >= 1 && g <= 99 && floor(g) == g])
    error_message = "A generation is a whole number from 1 to 99."
  }
}

variable "sizes" {
  description = "Size of each database. The one thing that may differ between environments. Storage grows by itself up to max_storage_gb and never shrinks."
  type = object({
    business   = object({ instance_class = string, storage_gb = number, max_storage_gb = number })
    checkpoint = object({ instance_class = string, storage_gb = number, max_storage_gb = number })
  })
  validation {
    condition = alltrue([for size in values(var.sizes) : contains([
      "db.t4g.medium", "db.t4g.large", "db.m7g.large", "db.m7g.xlarge", "db.m7g.2xlarge", "db.r7g.large", "db.r7g.xlarge", "db.r7g.2xlarge",
    ], size.instance_class)])
    error_message = "instance_class is not on the reviewed list."
  }
  # RDS asks for at least a tenth between the two. More than 2,000 GB is a decision about cost.
  validation {
    condition     = alltrue([for size in values(var.sizes) : size.storage_gb >= 20 && size.max_storage_gb >= size.storage_gb * 1.1 && size.max_storage_gb <= 2000 && floor(size.storage_gb) == size.storage_gb && floor(size.max_storage_gb) == size.max_storage_gb])
    error_message = "Storage must be whole gigabytes, at least 20, with a maximum at least a tenth higher and at most 2000."
  }
}
