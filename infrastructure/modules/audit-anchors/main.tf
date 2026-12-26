# The bucket for the audit anchors of one cell and environment, in the log-archive account (ADR-0017 amendment
# 4). Every object is locked, and can be created but never overwritten or deleted.
#
# The bucket policy and the names of anchors come from the reviewed files in policies/log-archive; this module
# holds no policy text. Not here: the roles, the approver registry, and the S3 access log of alarms C-04 and D-09.

data "aws_region" "current" {}
data "aws_caller_identity" "current" {}

locals {
  tags = {
    "psc:cell" = var.cell
    "psc:unit" = "audit-anchors"
    "psc:env"  = var.environment
  }

  policy_dir = "${path.module}/../../policies/log-archive"
  manifest   = jsondecode(file("${local.policy_dir}/manifest.json"))
  name       = "psc-${var.cell}-${var.environment}-audit-anchors-${var.region}-${var.name_suffix}"

  # The names that a batcher may write now. "none" blocks every new anchor (ADR-0017 amendment 2, point 8).
  anchor_keys = try(
    { none = [], "0" = local.manifest.anchorKeys.first }[var.current_epoch],
    [for key in local.manifest.anchorKeys.later : replace(key, "$${epoch}", format("e%04d", tonumber(var.current_epoch)))],
  )

  policy = templatefile("${local.policy_dir}/anchors-bucket.json", {
    bucket                 = local.name
    core_account_id        = var.core_account_id
    log_archive_account_id = var.log_archive_account_id
    # The placeholder stands inside a JSON list. The records of a restore can always be written.
    writable_objects = join("\", \"", [for key in concat(local.anchor_keys, ["restores/*"]) : "arn:aws:s3:::${local.name}/${key}"])
  })

  # Written out here and not a variable: in compliance mode nobody, not even AWS's root user, can shorten the
  # lock of an object or delete it before. expiry_days is empty where objects are kept until decided otherwise.
  # 2557 days are seven years with two leap days.
  retention = {
    dev     = { mode = "GOVERNANCE", lock_days = 30, expiry_days = toset(["365"]) }
    staging = { mode = "GOVERNANCE", lock_days = 30, expiry_days = toset(["365"]) }
    prod    = { mode = "COMPLIANCE", lock_days = 2557, expiry_days = toset([]) }
  }[var.environment]
}

resource "aws_s3_bucket" "this" {
  bucket              = local.name
  force_destroy       = false
  object_lock_enabled = true
  tags                = merge(local.tags, { Name = local.name })

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = data.aws_region.current.region == var.region
      error_message = "The provider is configured for another region."
    }
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.log_archive_account_id
      error_message = "The provider's credentials belong to another account than the log archive."
    }
  }
}

resource "aws_s3_bucket_public_access_block" "this" {
  bucket                  = aws_s3_bucket.this.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "this" {
  bucket = aws_s3_bucket.this.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_versioning" "this" {
  bucket = aws_s3_bucket.this.id
  versioning_configuration {
    status = "Enabled"
  }

  lifecycle {
    prevent_destroy = true
  }
}

# Every new object gets this lock. It does not change objects that exist.
resource "aws_s3_bucket_object_lock_configuration" "this" {
  bucket = aws_s3_bucket_versioning.this.id
  rule {
    default_retention {
      mode = local.retention.mode
      days = local.retention.lock_days
    }
  }

  lifecycle {
    prevent_destroy = true
  }
}

# S3's own key on purpose: whoever lost or destroyed a key of ours would make locked objects unreadable.
resource "aws_s3_bucket_server_side_encryption_configuration" "this" {
  bucket = aws_s3_bucket.this.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

# After the lock, so that a batcher can never write an object without one.
resource "aws_s3_bucket_policy" "this" {
  bucket     = aws_s3_bucket.this.id
  policy     = local.policy
  depends_on = [aws_s3_bucket_public_access_block.this, aws_s3_bucket_ownership_controls.this, aws_s3_bucket_object_lock_configuration.this]
}

# By age only, never by tag: administrators can set tags. The age must exceed the lock: S3 hides a locked object
# behind a delete marker at that age, whatever its lock says, and only the version underneath stays.
resource "aws_s3_bucket_lifecycle_configuration" "this" {
  for_each   = local.retention.expiry_days
  bucket     = aws_s3_bucket_versioning.this.id
  depends_on = [aws_s3_bucket_object_lock_configuration.this]

  rule {
    id     = "expire"
    status = "Enabled"
    filter {
      prefix = "" # every object
    }
    expiration {
      days = each.value
    }
    noncurrent_version_expiration {
      noncurrent_days = 1
    }
  }
  # S3 does not accept this in the same rule as an age.
  rule {
    id     = "delete-markers"
    status = "Enabled"
    filter {
      prefix = "" # every object
    }
    expiration {
      expired_object_delete_marker = true
    }
  }
}
