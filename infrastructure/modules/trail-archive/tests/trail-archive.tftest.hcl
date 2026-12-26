# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

override_data {
  target = data.aws_region.current
  values = { region = "eu-north-1" }
}
override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "444444444444" }
}

variables {
  geography              = "eu"
  region                 = "eu-north-1"
  cell_regions           = ["eu-central-1", "eu-west-1"]
  log_archive_account_id = "444444444444"
  name_suffix            = "a1b2c3d4"
  environment            = "prod"
  management_account_id  = "555555555555"
  organization_id        = "o-a1b2c3d4e5"
  trail_name             = "psc-organisation"
  trail_region           = "eu-central-1"
}

# Plans only: the resources carry prevent_destroy, which a test's clean-up would run into.

run "dev" {
  command = plan
  variables {
    environment = "dev"
  }
  assert {
    condition     = aws_s3_bucket.this.object_lock_enabled == true && !aws_s3_bucket.this.force_destroy && aws_s3_bucket_versioning.this.versioning_configuration[0].status == "Enabled"
    error_message = "The bucket is lockable and versioned from its creation."
  }
  assert {
    condition     = one(one(aws_s3_bucket_object_lock_configuration.this.rule).default_retention).mode == "GOVERNANCE" && one(one(aws_s3_bucket_object_lock_configuration.this.rule).default_retention).days == 1
    error_message = "Every object gets the lock of this environment."
  }
  assert {
    condition     = toset(keys(aws_s3_bucket_lifecycle_configuration.this)) == toset(["7"])
    error_message = "Only these objects expire."
  }
  assert {
    condition     = alltrue([for age, c in aws_s3_bucket_lifecycle_configuration.this : length(c.rule) == 2 && alltrue([for r in c.rule : r.status == "Enabled"]) && one(c.rule[0].expiration).days == tonumber(age) && one(c.rule[0].noncurrent_version_expiration).noncurrent_days == 1 && one(c.rule[1].expiration).expired_object_delete_marker == true && tonumber(age) > one(one(aws_s3_bucket_object_lock_configuration.this.rule).default_retention).days])
    error_message = "Objects expire at that age, and only after their lock."
  }
  assert {
    condition     = alltrue([for c in aws_s3_bucket_lifecycle_configuration.this : alltrue([for r in c.rule : one(r.filter).prefix == "" && length(coalesce(one(r.filter).tag, [])) == 0 && length(coalesce(one(r.filter).and, [])) == 0])])
    error_message = "Expiry goes by age, never by tag."
  }
  assert {
    condition     = aws_s3_bucket_public_access_block.this.block_public_acls && aws_s3_bucket_public_access_block.this.block_public_policy && aws_s3_bucket_public_access_block.this.ignore_public_acls && aws_s3_bucket_public_access_block.this.restrict_public_buckets && one(aws_s3_bucket_ownership_controls.this.rule).object_ownership == "BucketOwnerEnforced"
    error_message = "No public access and no ACLs."
  }
  assert {
    condition     = one(one(aws_s3_bucket_server_side_encryption_configuration.this.rule).apply_server_side_encryption_by_default).sse_algorithm == "AES256"
    error_message = "S3's own key, no key of ours."
  }
  assert {
    condition     = aws_s3_bucket_policy.this.policy == output.rendered_policy
    error_message = "The bucket has the rendered policy."
  }
  assert {
    condition     = aws_s3_bucket.this.bucket == "psc-dev-trail-eu-north-1-a1b2c3d4" && aws_s3_bucket.this.tags["psc:cell"] == "shared" && aws_s3_bucket.this.tags["psc:unit"] == "trail-archive" && aws_s3_bucket.this.tags["psc:env"] == "dev"
    error_message = "Name and tags."
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policy).Statement : s.Condition.StringNotEquals["aws:SourceArn"] if s.Sid == "WritesByOthers"]) == "arn:aws:cloudtrail:eu-central-1:555555555555:trail/psc-organisation"
    error_message = "Only our trail writes."
  }
}

run "prod" {
  command = plan
  variables {
    environment = "prod"
  }
  assert {
    condition     = aws_s3_bucket.this.object_lock_enabled == true && !aws_s3_bucket.this.force_destroy && aws_s3_bucket_versioning.this.versioning_configuration[0].status == "Enabled"
    error_message = "The bucket is lockable and versioned from its creation."
  }
  assert {
    condition     = one(one(aws_s3_bucket_object_lock_configuration.this.rule).default_retention).mode == "COMPLIANCE" && one(one(aws_s3_bucket_object_lock_configuration.this.rule).default_retention).days == 366
    error_message = "Every object gets the lock of this environment."
  }
  assert {
    condition     = toset(keys(aws_s3_bucket_lifecycle_configuration.this)) == toset(["400"])
    error_message = "Only these objects expire."
  }
  assert {
    condition     = alltrue([for age, c in aws_s3_bucket_lifecycle_configuration.this : length(c.rule) == 2 && alltrue([for r in c.rule : r.status == "Enabled"]) && one(c.rule[0].expiration).days == tonumber(age) && one(c.rule[0].noncurrent_version_expiration).noncurrent_days == 1 && one(c.rule[1].expiration).expired_object_delete_marker == true && tonumber(age) > one(one(aws_s3_bucket_object_lock_configuration.this.rule).default_retention).days])
    error_message = "Objects expire at that age, and only after their lock."
  }
  assert {
    condition     = alltrue([for c in aws_s3_bucket_lifecycle_configuration.this : alltrue([for r in c.rule : one(r.filter).prefix == "" && length(coalesce(one(r.filter).tag, [])) == 0 && length(coalesce(one(r.filter).and, [])) == 0])])
    error_message = "Expiry goes by age, never by tag."
  }
  assert {
    condition     = aws_s3_bucket_public_access_block.this.block_public_acls && aws_s3_bucket_public_access_block.this.block_public_policy && aws_s3_bucket_public_access_block.this.ignore_public_acls && aws_s3_bucket_public_access_block.this.restrict_public_buckets && one(aws_s3_bucket_ownership_controls.this.rule).object_ownership == "BucketOwnerEnforced"
    error_message = "No public access and no ACLs."
  }
  assert {
    condition     = one(one(aws_s3_bucket_server_side_encryption_configuration.this.rule).apply_server_side_encryption_by_default).sse_algorithm == "AES256"
    error_message = "S3's own key, no key of ours."
  }
  assert {
    condition     = aws_s3_bucket_policy.this.policy == output.rendered_policy
    error_message = "The bucket has the rendered policy."
  }
  assert {
    condition     = aws_s3_bucket.this.bucket == "psc-prod-trail-eu-north-1-a1b2c3d4" && aws_s3_bucket.this.tags["psc:cell"] == "shared" && aws_s3_bucket.this.tags["psc:unit"] == "trail-archive" && aws_s3_bucket.this.tags["psc:env"] == "prod"
    error_message = "Name and tags."
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policy).Statement : s.Condition.StringNotEquals["aws:SourceArn"] if s.Sid == "WritesByOthers"]) == "arn:aws:cloudtrail:eu-central-1:555555555555:trail/psc-organisation"
    error_message = "Only our trail writes."
  }
}
