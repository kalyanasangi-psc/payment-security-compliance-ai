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
  cell                   = "cell-1"
  environment            = "prod"
  core_account_id        = "111111111111"
  current_epoch          = "0"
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
    condition     = one(one(aws_s3_bucket_object_lock_configuration.this.rule).default_retention).mode == "GOVERNANCE" && one(one(aws_s3_bucket_object_lock_configuration.this.rule).default_retention).days == 30
    error_message = "Every object gets the lock of this environment."
  }
  assert {
    condition     = toset(keys(aws_s3_bucket_lifecycle_configuration.this)) == toset(["365"])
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
    condition     = aws_s3_bucket.this.bucket == "psc-cell-1-dev-audit-anchors-eu-north-1-a1b2c3d4" && aws_s3_bucket.this.tags["psc:cell"] == "cell-1" && aws_s3_bucket.this.tags["psc:unit"] == "audit-anchors" && aws_s3_bucket.this.tags["psc:env"] == "dev"
    error_message = "Name and tags."
  }
}

run "staging" {
  command = plan
  variables {
    environment = "staging"
  }
  assert {
    condition     = aws_s3_bucket.this.object_lock_enabled == true && !aws_s3_bucket.this.force_destroy && aws_s3_bucket_versioning.this.versioning_configuration[0].status == "Enabled"
    error_message = "The bucket is lockable and versioned from its creation."
  }
  assert {
    condition     = one(one(aws_s3_bucket_object_lock_configuration.this.rule).default_retention).mode == "GOVERNANCE" && one(one(aws_s3_bucket_object_lock_configuration.this.rule).default_retention).days == 30
    error_message = "Every object gets the lock of this environment."
  }
  assert {
    condition     = toset(keys(aws_s3_bucket_lifecycle_configuration.this)) == toset(["365"])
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
    condition     = aws_s3_bucket.this.bucket == "psc-cell-1-staging-audit-anchors-eu-north-1-a1b2c3d4" && aws_s3_bucket.this.tags["psc:cell"] == "cell-1" && aws_s3_bucket.this.tags["psc:unit"] == "audit-anchors" && aws_s3_bucket.this.tags["psc:env"] == "staging"
    error_message = "Name and tags."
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
    condition     = one(one(aws_s3_bucket_object_lock_configuration.this.rule).default_retention).mode == "COMPLIANCE" && one(one(aws_s3_bucket_object_lock_configuration.this.rule).default_retention).days == 2557
    error_message = "Every object gets the lock of this environment."
  }
  assert {
    condition     = toset(keys(aws_s3_bucket_lifecycle_configuration.this)) == toset([])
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
    condition     = aws_s3_bucket.this.bucket == "psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4" && aws_s3_bucket.this.tags["psc:cell"] == "cell-1" && aws_s3_bucket.this.tags["psc:unit"] == "audit-anchors" && aws_s3_bucket.this.tags["psc:env"] == "prod"
    error_message = "Name and tags."
  }
}

run "first_epoch" {
  command = plan
  variables {
    current_epoch = "0"
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policy).Statement : [for r in s.NotResource : trimprefix(r, "arn:aws:s3:::psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4/")] if s.Sid == "OutsideTheCurrentEpoch"]) == ["chains/platform/????????????.json", "chains/tenant:????????-????-????-????-????????????/????????????.json", "restores/*"]
    error_message = "Only these objects can be written."
  }
}

run "later_epoch" {
  command = plan
  variables {
    current_epoch = "1"
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policy).Statement : [for r in s.NotResource : trimprefix(r, "arn:aws:s3:::psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4/")] if s.Sid == "OutsideTheCurrentEpoch"]) == ["chains/platform/e0001/????????????.json", "chains/tenant:????????-????-????-????-????????????/e0001/????????????.json", "restores/*"]
    error_message = "Only these objects can be written."
  }
}

run "last_epoch" {
  command = plan
  variables {
    current_epoch = "9999"
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policy).Statement : [for r in s.NotResource : trimprefix(r, "arn:aws:s3:::psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4/")] if s.Sid == "OutsideTheCurrentEpoch"]) == ["chains/platform/e9999/????????????.json", "chains/tenant:????????-????-????-????-????????????/e9999/????????????.json", "restores/*"]
    error_message = "Only these objects can be written."
  }
}

run "no_anchors_during_a_restore" {
  command = plan
  variables {
    current_epoch = "none"
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policy).Statement : [for r in s.NotResource : trimprefix(r, "arn:aws:s3:::psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4/")] if s.Sid == "OutsideTheCurrentEpoch"]) == ["restores/*"]
    error_message = "Only these objects can be written."
  }
}
