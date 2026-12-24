# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

variables {
  cell        = "cell-1"
  environment = "dev"
  geography   = "eu"
  region      = "eu-central-1"
  account     = "core"
  account_ids = { core = "111111111111", testing = "222222222222", ci = "333333333333", pack_signing = "444444444444" }
}

# Plans only: the keys carry prevent_destroy, which a test's clean-up would run into.
run "core_keys" {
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
    condition     = toset(keys(aws_kms_key.this)) == toset(["cell-database", "export-signing/1", "job-signing/1", "obo-token-signing/1", "quarantine", "session-token-signing/1", "workforce-token-signing/1"])
    error_message = "The core account must hold exactly the manifest's core keys, and no tenant key."
  }
  assert {
    condition     = alltrue([for k in aws_kms_key.this : k.tags["psc:key-class"] == "service" ? (k.key_usage == "ENCRYPT_DECRYPT" && k.customer_master_key_spec == "SYMMETRIC_DEFAULT" && k.enable_key_rotation && k.rotation_period_in_days == 365) : (k.key_usage == "SIGN_VERIFY" && k.customer_master_key_spec == "ECC_NIST_P256" && !k.enable_key_rotation)])
    error_message = "Service keys are symmetric and rotate yearly; signing keys are P-256 and rotate by generation."
  }
  assert {
    condition     = alltrue([for k in aws_kms_key.this : k.deletion_window_in_days == 30 && !k.multi_region && !k.bypass_policy_lockout_safety_check])
    error_message = "Thirty days before deletion, one region, and AWS's lockout check stays on."
  }
  assert {
    condition     = alltrue([for k in aws_kms_key.this : k.tags["psc:cell"] == "cell-1" && k.tags["psc:unit"] == "kms" && k.tags["psc:env"] == "dev" && contains(["service", "signing"], k.tags["psc:key-class"])])
    error_message = "Every key needs the psc tags, and none may be tagged as a tenant key."
  }
  assert {
    condition     = alltrue([for id, k in aws_kms_key.this : jsondecode(k.policy) == jsondecode(output.rendered_policies[split("/", id)[0]])]) && !anytrue([for p in values(output.rendered_policies) : strcontains(p, "$${")])
    error_message = "Each key must carry its own rendered policy, with every placeholder filled."
  }
  assert {
    condition     = alltrue([for p in values(output.rendered_policies) : one([for s in jsondecode(p).Statement : s.Principal.AWS if s.Sid == "KeyAdmin"]) == "arn:aws:iam::${var.account_ids.core}:role/psc-key-admin"])
    error_message = "The key admin must be the core account's."
  }
  assert {
    condition     = { for k, x in aws_kms_alias.signing : k => x.name } == { for k in ["export-signing", "job-signing", "obo-token-signing", "session-token-signing", "workforce-token-signing"] : k => "alias/psc/cell-1/${k}" }
    error_message = "Signing keys have an alias; service keys have none."
  }
  assert {
    condition     = alltrue([for k in aws_kms_key.this : k.is_enabled])
    error_message = "Keys are enabled unless listed otherwise."
  }
}

run "testing_keys" {
  command = plan
  variables {
    account = "testing"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "222222222222" }
  }
  assert {
    condition     = toset(keys(aws_kms_key.this)) == toset(["results-quarantine"])
    error_message = "The testing account must hold only its own key."
  }
  assert {
    condition     = alltrue([for id, k in aws_kms_key.this : jsondecode(k.policy) == jsondecode(output.rendered_policies[split("/", id)[0]])])
    error_message = "Each key must carry its own rendered policy."
  }
}

run "ci_keys" {
  command = plan
  variables {
    account = "ci"
    cell    = "shared"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "333333333333" }
  }
  assert {
    condition     = toset(keys(aws_kms_key.this)) == toset(["image-signing/1"])
    error_message = "The ci account must hold only its own key."
  }
  assert {
    condition     = { for k, x in aws_kms_alias.signing : k => x.name } == { "image-signing" = "alias/psc/shared/image-signing" } && alltrue([for k in aws_kms_key.this : k.tags["psc:cell"] == "shared"])
    error_message = "The key serves every cell, so its alias and tag must name none."
  }
  assert {
    condition     = alltrue([for id, k in aws_kms_key.this : jsondecode(k.policy) == jsondecode(output.rendered_policies[split("/", id)[0]])])
    error_message = "Each key must carry its own rendered policy."
  }
}

run "pack_signing_keys" {
  command = plan
  variables {
    account = "pack_signing"
    cell    = "shared"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "444444444444" }
  }
  assert {
    condition     = toset(keys(aws_kms_key.this)) == toset(["pack-signing/1"])
    error_message = "The pack_signing account must hold only its own key."
  }
  assert {
    condition     = { for k, x in aws_kms_alias.signing : k => x.name } == { "pack-signing" = "alias/psc/shared/pack-signing" } && alltrue([for k in aws_kms_key.this : k.tags["psc:cell"] == "shared"])
    error_message = "The key serves every cell, so its alias and tag must name none."
  }
  assert {
    condition     = alltrue([for id, k in aws_kms_key.this : jsondecode(k.policy) == jsondecode(output.rendered_policies[split("/", id)[0]])])
    error_message = "Each key must carry its own rendered policy."
  }
}

# Key ids are unknown in a plan, so these runs check the key address the alias is given, not the id AWS gets.

# Step 1: the new generation exists, and signing stays on the old one.
run "rotation_overlap" {
  command = plan
  variables {
    signing_key_generations = { "job-signing" = { all = ["1", "2"], published = ["1"], active = "1" } }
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
    condition     = contains(keys(aws_kms_key.this), "job-signing/1") && contains(keys(aws_kms_key.this), "job-signing/2")
    error_message = "Both generations must exist."
  }
  assert {
    condition     = output.signing_alias_targets["job-signing"] == "job-signing/1" && output.signing_alias_targets["export-signing"] == "export-signing/1"
    error_message = "The alias target must stay on the active generation."
  }
}

# Step 2: the alias target moves, and the old key stays for verification.
run "rotation_switched" {
  command = plan
  variables {
    signing_key_generations = { "job-signing" = { all = ["1", "2"], published = ["1", "2"], active = "2" } }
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
    condition     = output.signing_alias_targets["job-signing"] == "job-signing/2" && aws_kms_key.this["job-signing/1"].is_enabled
    error_message = "The target must move and the old key must stay enabled."
  }
}

# A compromised generation and a service key are not enabled again by the next apply.
run "disabled_keys_stay_disabled" {
  command = plan
  variables {
    signing_key_generations = { "job-signing" = { all = ["1", "2"], published = ["1", "2"], active = "2", disabled = ["1"] } }
    disabled_service_keys   = ["quarantine"]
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
    condition     = { for id, k in aws_kms_key.this : id => k.is_enabled if !k.is_enabled } == { "job-signing/1" = false, "quarantine" = false }
    error_message = "Exactly the listed keys must be disabled."
  }
}
