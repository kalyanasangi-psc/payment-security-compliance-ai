# The three buckets of the evidence pipeline (ADR-0010): quarantine (uploads as received), intermediate
# (parser output) and evidence (cleaned content under tenant keys).
#
# The bucket policies come from the reviewed files in policies/s3; this module holds no policy text. Not
# here: replication to the DR region (ADR-0024 rev 4), events to SQS (sqs), and exports and reports, which
# browsers download and which therefore need a bucket of their own.

data "aws_region" "current" {}
data "aws_caller_identity" "current" {}

locals {
  tags = {
    "psc:cell" = var.cell
    "psc:unit" = "s3-evidence"
    "psc:env"  = var.environment
  }

  policy_dir = "${path.module}/../../policies/s3"
  manifest   = jsondecode(file("${local.policy_dir}/manifest.json"))
  names      = { for spec in local.manifest.buckets : spec.name => "psc-${var.cell}-${var.environment}-${spec.name}-${var.region}-${var.name_suffix}" }

  # Quarantine and intermediate stay unversioned, so that a delete removes the bytes.
  transient = toset(["quarantine", "intermediate"])
  versioned = toset(["evidence"])

  policies = {
    for spec in local.manifest.buckets : spec.name => templatefile("${local.policy_dir}/${spec.file}", {
      bucket             = local.names[spec.name]
      core_account_id    = var.account_id
      region             = var.region
      quarantine_key_arn = var.quarantine_key_arn
      # The placeholder stands inside a JSON list: ["${s3_endpoint_ids}"].
      # The parser tasks have no business with evidence, so their endpoint is not accepted there.
      s3_endpoint_ids = join("\", \"", sort(spec.name == "evidence" ? var.s3_endpoint_ids : setunion(var.s3_endpoint_ids, [var.parser_s3_endpoint_id])))
    })
  }
}

resource "aws_s3_bucket" "this" {
  for_each = local.names

  bucket        = each.value
  force_destroy = false
  tags          = merge(local.tags, { Name = each.value })

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = data.aws_region.current.region == var.region
      error_message = "The provider is configured for another region than the cell's."
    }
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.account_id
      error_message = "The provider's credentials belong to another account than the cell's."
    }
  }
}

resource "aws_s3_bucket_public_access_block" "this" {
  for_each = local.names

  bucket                  = aws_s3_bucket.this[each.key].id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "this" {
  for_each = local.names

  bucket = aws_s3_bucket.this[each.key].id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_policy" "this" {
  for_each = local.names

  bucket     = aws_s3_bucket.this[each.key].id
  policy     = local.policies[each.key]
  depends_on = [aws_s3_bucket_public_access_block.this, aws_s3_bucket_ownership_controls.this]
}

# Evidence has no default key on purpose: the right one depends on the tenant, so every write must name it
# and the bucket policy refuses a write that does not. Bucket keys stay off: they replace the encryption
# context, on which the tenant keys' policies rely.
resource "aws_s3_bucket_server_side_encryption_configuration" "transient" {
  for_each = local.transient

  bucket = aws_s3_bucket.this[each.key].id
  rule {
    bucket_key_enabled = false
    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = var.quarantine_key_arn
    }
  }
}

resource "aws_s3_bucket_versioning" "this" {
  for_each = local.versioned

  bucket = aws_s3_bucket.this[each.key].id
  versioning_configuration {
    status = "Enabled"
  }
}

# A safety net only. S3 counts whole days and rounds up to midnight UTC, so a one-day rule can take about
# 48 hours. The pipeline deletes objects itself; the sweep catches the rest (ADR-0010 amendment 10).
resource "aws_s3_bucket_lifecycle_configuration" "transient" {
  for_each = local.transient

  bucket = aws_s3_bucket.this[each.key].id
  rule {
    id     = "expire"
    status = "Enabled"
    filter {
      prefix = "" # every object
    }
    expiration {
      days = 1
    }
    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }
}

# Current evidence never expires here: retention is a business process. Thirty days for deleted versions keep
# within the 35 days that bound every deletion statement (ADR-0024).
resource "aws_s3_bucket_lifecycle_configuration" "evidence" {
  for_each   = local.versioned
  depends_on = [aws_s3_bucket_versioning.this]

  bucket = aws_s3_bucket.this[each.key].id
  rule {
    id     = "deleted-versions"
    status = "Enabled"
    filter {
      prefix = "" # every object
    }
    noncurrent_version_expiration {
      noncurrent_days = 30
    }
    expiration {
      expired_object_delete_marker = true
    }
    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }
}

# The portal posts files straight from the browser (ADR-0010 stage 1).
resource "aws_s3_bucket_cors_configuration" "quarantine" {
  bucket = aws_s3_bucket.this["quarantine"].id
  cors_rule {
    allowed_methods = ["POST"]
    allowed_origins = sort(var.portal_origins)
    max_age_seconds = 300
  }
}
