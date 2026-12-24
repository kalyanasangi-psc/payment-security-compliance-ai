# Inputs that must be refused. A run expects aws_kms_key.this to fail, but cannot say which of its
# preconditions did, so each run changes one input only. Three checks have no test, because the
# manifest is a fixed file: the unknown algorithm, a key without an owner, and a placeholder left over.
# kms_render_check.py covers the last two in its own code.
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

# The variable says Frankfurt, the provider Ireland.
run "provider_in_another_region" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [aws_kms_key.this]
}

# Core's keys with the CI account's credentials.
run "credentials_of_another_account" {
  command = plan
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "333333333333" }
  }
  expect_failures = [aws_kms_key.this]
}

# Not one of the four accounts.
run "unknown_account" {
  command = plan
  variables {
    account = "management"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.account]
}

# Eleven digits.
run "short_account_id" {
  command = plan
  variables {
    account_ids = { core = "11111111111", testing = "222222222222", ci = "333333333333", pack_signing = "444444444444" }
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.account_ids]
}

# Testing and core in one account.
run "shared_account" {
  command = plan
  variables {
    account_ids = { core = "111111111111", testing = "111111111111", ci = "333333333333", pack_signing = "444444444444" }
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.account_ids]
}

# The alias would point nowhere.
run "active_generation_missing" {
  command = plan
  variables {
    signing_key_generations = { "job-signing" = { all = ["1"], published = ["1"], active = "2" } }
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.signing_key_generations]
}

# Service keys rotate by themselves.
run "generation_of_a_service_key" {
  command = plan
  variables {
    signing_key_generations = { "quarantine" = { all = ["1"], published = ["1"], active = "1" } }
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [aws_kms_key.this]
}

# Tenant keys are not managed here.
run "generation_of_a_tenant_key" {
  command = plan
  variables {
    signing_key_generations = { "tenant" = { all = ["1"], published = ["1"], active = "1" } }
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [aws_kms_key.this]
}

# Generations are plain numbers.
run "bad_generation_name" {
  command = plan
  variables {
    signing_key_generations = { "job-signing" = { all = ["../x"], published = ["../x"], active = "../x" } }
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.signing_key_generations]
}

# London is not in the EU.
run "region_outside_geography" {
  command = plan
  variables {
    region = "eu-west-2"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.region]
}

# New key and new alias in one step: verifiers would not know the key yet.
run "switch_before_publication" {
  command = plan
  variables {
    signing_key_generations = { "job-signing" = { all = ["1", "2"], published = ["1"], active = "2" } }
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.signing_key_generations]
}

# The alias on a compromised key.
run "back_to_a_disabled_generation" {
  command = plan
  variables {
    signing_key_generations = { "job-signing" = { all = ["1", "2"], published = ["1", "2"], active = "1", disabled = ["1"] } }
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.signing_key_generations]
}

# A typing error would leave the real key enabled.
run "disabled_generation_missing" {
  command = plan
  variables {
    signing_key_generations = { "job-signing" = { all = ["1", "2"], published = ["1", "2"], active = "2", disabled = ["3"] } }
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.signing_key_generations]
}

# The same for a service key.
run "disabled_service_key_unknown" {
  command = plan
  variables {
    disabled_service_keys = ["quarantin"]
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [aws_kms_key.this]
}

# Signing keys are disabled by generation.
run "disabled_service_key_is_a_signing_key" {
  command = plan
  variables {
    disabled_service_keys = ["job-signing"]
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [aws_kms_key.this]
}

# A second image-signing key for one cell, which every cluster would have to trust.
run "image_signing_key_per_cell" {
  command = plan
  variables {
    account = "ci"
    cell    = "cell-1"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "333333333333" }
  }
  expect_failures = [var.cell]
}

# The same for packs.
run "pack_signing_key_per_cell" {
  command = plan
  variables {
    account = "pack_signing"
    cell    = "cell-1"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "444444444444" }
  }
  expect_failures = [var.cell]
}

# Core's keys belong to one cell.
run "core_keys_shared" {
  command = plan
  variables {
    account = "core"
    cell    = "shared"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111111111" }
  }
  expect_failures = [var.cell]
}

# So does the testing account's key.
run "testing_keys_shared" {
  command = plan
  variables {
    account = "testing"
    cell    = "shared"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-central-1" }
  }
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "222222222222" }
  }
  expect_failures = [var.cell]
}
