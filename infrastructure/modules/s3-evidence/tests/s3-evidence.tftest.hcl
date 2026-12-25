# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

variables {
  cell                  = "cell-1"
  environment           = "dev"
  geography             = "eu"
  region                = "eu-central-1"
  account_id            = "111111111111"
  name_suffix           = "a1b2c3d4"
  quarantine_key_arn    = "arn:aws:kms:eu-central-1:111111111111:key/00000000-0000-4000-8000-00000000000a"
  s3_endpoint_ids       = ["vpce-0123456789abcdef0"]
  parser_s3_endpoint_id = "vpce-0cccccccccccccccc"
  portal_origins        = ["https://portal.example.com"]
}

# Plans only: the buckets carry prevent_destroy, which a test's clean-up would run into.
run "buckets" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  assert {
    condition     = { for k, b in aws_s3_bucket.this : k => b.bucket } == { for k in ["quarantine", "intermediate", "evidence"] : k => "psc-cell-1-dev-${k}-eu-central-1-a1b2c3d4" }
    error_message = "Exactly three buckets, named after cell, environment and region."
  }
  assert {
    condition     = alltrue([for b in aws_s3_bucket.this : !b.force_destroy && b.tags["psc:cell"] == "cell-1" && b.tags["psc:unit"] == "s3-evidence" && b.tags["psc:env"] == "dev"])
    error_message = "Every bucket needs the psc tags and may not be emptied by a destroy."
  }
  assert {
    condition     = toset(keys(aws_s3_bucket_public_access_block.this)) == toset(["quarantine", "intermediate", "evidence"]) && alltrue([for b in aws_s3_bucket_public_access_block.this : b.block_public_acls && b.block_public_policy && b.ignore_public_acls && b.restrict_public_buckets])
    error_message = "Every bucket blocks public access in all four ways."
  }
  assert {
    condition     = toset(keys(aws_s3_bucket_ownership_controls.this)) == toset(["quarantine", "intermediate", "evidence"]) && alltrue([for b in aws_s3_bucket_ownership_controls.this : b.rule[0].object_ownership == "BucketOwnerEnforced"])
    error_message = "Every bucket has ACLs switched off."
  }
  assert {
    condition     = toset(keys(aws_s3_bucket_policy.this)) == toset(["quarantine", "intermediate", "evidence"]) && alltrue([for k, b in aws_s3_bucket_policy.this : jsondecode(b.policy) == jsondecode(output.rendered_policies[k]) && strcontains(b.policy, "arn:aws:s3:::psc-cell-1-dev-${k}-eu-central-1-a1b2c3d4/*")])
    error_message = "Each bucket must carry its own rendered policy."
  }
  assert {
    condition     = toset(keys(aws_s3_bucket_versioning.this)) == toset(["evidence"]) && aws_s3_bucket_versioning.this["evidence"].versioning_configuration[0].status == "Enabled"
    error_message = "Only evidence is versioned."
  }
  assert {
    condition     = toset(keys(aws_s3_bucket_server_side_encryption_configuration.transient)) == toset(["quarantine", "intermediate"]) && alltrue(flatten([for b in aws_s3_bucket_server_side_encryption_configuration.transient : [for r in b.rule : !r.bucket_key_enabled && r.apply_server_side_encryption_by_default[0].sse_algorithm == "aws:kms" && r.apply_server_side_encryption_by_default[0].kms_master_key_id == var.quarantine_key_arn]]))
    error_message = "Quarantine and intermediate use the quarantine key, without bucket keys; evidence has no default key."
  }
  assert {
    condition     = toset(keys(aws_s3_bucket_lifecycle_configuration.transient)) == toset(["quarantine", "intermediate"]) && alltrue([for b in aws_s3_bucket_lifecycle_configuration.transient : length(b.rule) == 1 && b.rule[0].status == "Enabled" && b.rule[0].filter[0].prefix == "" && length(b.rule[0].filter[0].tag) == 0 && length(b.rule[0].filter[0].and) == 0 && b.rule[0].expiration[0].days == 1 && b.rule[0].abort_incomplete_multipart_upload[0].days_after_initiation == 1])
    error_message = "Quarantine and intermediate objects expire after one day."
  }
  assert {
    condition     = toset(keys(aws_s3_bucket_lifecycle_configuration.evidence)) == toset(["evidence"]) && alltrue([for b in aws_s3_bucket_lifecycle_configuration.evidence : length(b.rule) == 1 && b.rule[0].status == "Enabled" && b.rule[0].filter[0].prefix == "" && length(b.rule[0].filter[0].tag) == 0 && length(b.rule[0].filter[0].and) == 0 && b.rule[0].noncurrent_version_expiration[0].noncurrent_days == 30 && b.rule[0].expiration[0].expired_object_delete_marker && coalesce(b.rule[0].expiration[0].days, 0) == 0])
    error_message = "Deleted evidence versions go after 30 days; current evidence never expires."
  }
  assert {
    condition     = length(aws_s3_bucket_cors_configuration.quarantine.cors_rule) == 1 && alltrue([for r in aws_s3_bucket_cors_configuration.quarantine.cors_rule : toset(r.allowed_methods) == toset(["POST"]) && toset(r.allowed_origins) == toset(["https://portal.example.com"])])
    error_message = "Only the portal may post files from a browser."
  }
}

run "two_endpoints" {
  command = plan
  variables {
    s3_endpoint_ids = ["vpce-0123456789abcdef0", "vpce-0aaaaaaaaaaaaaaaa"]
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  assert {
    condition = { for k in ["quarantine", "intermediate", "evidence"] : k => toset(one([for s in jsondecode(output.rendered_policies[k]).Statement : s.Condition.StringNotEquals["aws:SourceVpce"] if startswith(s.Sid, "OutsideTheCellsEndpoints")])) } == {
      quarantine   = toset(["vpce-0123456789abcdef0", "vpce-0aaaaaaaaaaaaaaaa", "vpce-0cccccccccccccccc"])
      intermediate = toset(["vpce-0123456789abcdef0", "vpce-0aaaaaaaaaaaaaaaa", "vpce-0cccccccccccccccc"])
      evidence     = toset(["vpce-0123456789abcdef0", "vpce-0aaaaaaaaaaaaaaaa"])
    }
    error_message = "Every listed endpoint is admitted, the parsers' one not to the evidence, and no other."
  }
}
