# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "555555555555" }
}
override_data {
  target = data.aws_organizations_organization.current
  values = { master_account_id = "555555555555" }
}
override_data {
  target = data.aws_organizations_organizational_unit_descendant_accounts.platform
  values = { accounts = [{ id = "111111111111", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "222222222222", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "333333333333", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "444444444444", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "666666666666", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }] }
}

variables {
  environment            = "dev"
  management_account_id  = "555555555555"
  platform_unit_id       = "ou-abcd-12345678"
  ci_account_id          = "333333333333"
  log_archive_account_id = "444444444444"
  security_account_id    = "777777777777"
  core_accounts          = { "111111111111" = "eu-west-1", "222222222222" = "us-west-2" }
  other_accounts         = ["666666666666"]
  registry_regions       = ["eu-west-1", "eu-central-1"]
}

# Plans only: the resources carry prevent_destroy, which a test's clean-up would run into.

run "dev" {
  command = plan
  variables {
    environment = "dev"
  }
  assert {
    condition     = alltrue([for p in aws_organizations_policy.this : p.type == "SERVICE_CONTROL_POLICY" && !coalesce(p.skip_destroy, false)]) && { for name, p in aws_organizations_policy.this : name => p.content } == output.rendered_policies
    error_message = "The policies are the rendered SCPs."
  }
  assert {
    condition     = { for name, policy in output.rendered_policies : name => length(jsondecode(policy).Statement) } == { ci-account = 9, core-account = 9, log-archive = 5, platform = 15, tenant-keys-111111111111 = 6, tenant-keys-222222222222 = 6 }
    error_message = "Every SCP has its statements and there is no other."
  }
  assert {
    condition     = alltrue(flatten([for policy in output.rendered_policies : [for s in jsondecode(policy).Statement : s.Effect == "Deny"]]))
    error_message = "The SCPs only deny."
  }
  assert {
    condition     = { for name, a in aws_organizations_policy_attachment.this : name => a.target_id } == { platform = "ou-abcd-12345678", ci-account = "333333333333", log-archive = "444444444444", core-account-111111111111 = "111111111111", core-account-222222222222 = "222222222222", tenant-keys-111111111111 = "111111111111", tenant-keys-222222222222 = "222222222222" }
    error_message = "Every SCP is attached to its unit or account."
  }
  assert {
    condition     = { for name, a in local.attachments : name => a.policy } == { platform = "platform", ci-account = "ci-account", log-archive = "log-archive", core-account-111111111111 = "core-account", core-account-222222222222 = "core-account", tenant-keys-111111111111 = "tenant-keys-111111111111", tenant-keys-222222222222 = "tenant-keys-222222222222" }
    error_message = "Every attachment names its own SCP."
  }
  assert {
    condition     = strcontains(output.rendered_policies["tenant-keys-111111111111"], "eu-west-1") && !strcontains(output.rendered_policies["tenant-keys-111111111111"], "us-west-2") && strcontains(output.rendered_policies["tenant-keys-222222222222"], "us-west-2") && !strcontains(output.rendered_policies["tenant-keys-222222222222"], "eu-west-1")
    error_message = "Each key guard has the DR region of its own account."
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policies["ci-account"]).Statement : s.Condition.StringNotEquals["aws:RequestedRegion"] if s.Sid == "RegistryOnlyInItsRegions"]) == ["eu-central-1", "eu-west-1"]
    error_message = "ECR is open in the given regions only."
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policies["platform"]).Statement : s.Condition.StringNotEquals["aws:PrincipalAccount"] if s.Sid == "FindingsChangedOnlyInSecurity"]) == "777777777777"
    error_message = "Findings are changed in the security account only."
  }
  assert {
    condition     = alltrue([for p in aws_organizations_policy.this : p.tags["psc:cell"] == "shared" && p.tags["psc:unit"] == "org-guardrails" && p.tags["psc:env"] == "dev"])
    error_message = "The policies carry the psc tags."
  }
}

run "staging" {
  command = plan
  variables {
    environment = "staging"
  }
  assert {
    condition     = alltrue([for p in aws_organizations_policy.this : p.type == "SERVICE_CONTROL_POLICY" && !coalesce(p.skip_destroy, false)]) && { for name, p in aws_organizations_policy.this : name => p.content } == output.rendered_policies
    error_message = "The policies are the rendered SCPs."
  }
  assert {
    condition     = { for name, policy in output.rendered_policies : name => length(jsondecode(policy).Statement) } == { ci-account = 9, core-account = 9, log-archive = 5, platform = 15, tenant-keys-111111111111 = 6, tenant-keys-222222222222 = 6 }
    error_message = "Every SCP has its statements and there is no other."
  }
  assert {
    condition     = alltrue(flatten([for policy in output.rendered_policies : [for s in jsondecode(policy).Statement : s.Effect == "Deny"]]))
    error_message = "The SCPs only deny."
  }
  assert {
    condition     = { for name, a in aws_organizations_policy_attachment.this : name => a.target_id } == { platform = "ou-abcd-12345678", ci-account = "333333333333", log-archive = "444444444444", core-account-111111111111 = "111111111111", core-account-222222222222 = "222222222222", tenant-keys-111111111111 = "111111111111", tenant-keys-222222222222 = "222222222222" }
    error_message = "Every SCP is attached to its unit or account."
  }
  assert {
    condition     = { for name, a in local.attachments : name => a.policy } == { platform = "platform", ci-account = "ci-account", log-archive = "log-archive", core-account-111111111111 = "core-account", core-account-222222222222 = "core-account", tenant-keys-111111111111 = "tenant-keys-111111111111", tenant-keys-222222222222 = "tenant-keys-222222222222" }
    error_message = "Every attachment names its own SCP."
  }
  assert {
    condition     = strcontains(output.rendered_policies["tenant-keys-111111111111"], "eu-west-1") && !strcontains(output.rendered_policies["tenant-keys-111111111111"], "us-west-2") && strcontains(output.rendered_policies["tenant-keys-222222222222"], "us-west-2") && !strcontains(output.rendered_policies["tenant-keys-222222222222"], "eu-west-1")
    error_message = "Each key guard has the DR region of its own account."
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policies["ci-account"]).Statement : s.Condition.StringNotEquals["aws:RequestedRegion"] if s.Sid == "RegistryOnlyInItsRegions"]) == ["eu-central-1", "eu-west-1"]
    error_message = "ECR is open in the given regions only."
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policies["platform"]).Statement : s.Condition.StringNotEquals["aws:PrincipalAccount"] if s.Sid == "FindingsChangedOnlyInSecurity"]) == "777777777777"
    error_message = "Findings are changed in the security account only."
  }
  assert {
    condition     = alltrue([for p in aws_organizations_policy.this : p.tags["psc:cell"] == "shared" && p.tags["psc:unit"] == "org-guardrails" && p.tags["psc:env"] == "staging"])
    error_message = "The policies carry the psc tags."
  }
}

run "prod" {
  command = plan
  variables {
    environment = "prod"
  }
  assert {
    condition     = alltrue([for p in aws_organizations_policy.this : p.type == "SERVICE_CONTROL_POLICY" && !coalesce(p.skip_destroy, false)]) && { for name, p in aws_organizations_policy.this : name => p.content } == output.rendered_policies
    error_message = "The policies are the rendered SCPs."
  }
  assert {
    condition     = { for name, policy in output.rendered_policies : name => length(jsondecode(policy).Statement) } == { ci-account = 9, core-account = 9, log-archive = 5, platform = 15, tenant-keys-111111111111 = 6, tenant-keys-222222222222 = 6 }
    error_message = "Every SCP has its statements and there is no other."
  }
  assert {
    condition     = alltrue(flatten([for policy in output.rendered_policies : [for s in jsondecode(policy).Statement : s.Effect == "Deny"]]))
    error_message = "The SCPs only deny."
  }
  assert {
    condition     = { for name, a in aws_organizations_policy_attachment.this : name => a.target_id } == { platform = "ou-abcd-12345678", ci-account = "333333333333", log-archive = "444444444444", core-account-111111111111 = "111111111111", core-account-222222222222 = "222222222222", tenant-keys-111111111111 = "111111111111", tenant-keys-222222222222 = "222222222222" }
    error_message = "Every SCP is attached to its unit or account."
  }
  assert {
    condition     = { for name, a in local.attachments : name => a.policy } == { platform = "platform", ci-account = "ci-account", log-archive = "log-archive", core-account-111111111111 = "core-account", core-account-222222222222 = "core-account", tenant-keys-111111111111 = "tenant-keys-111111111111", tenant-keys-222222222222 = "tenant-keys-222222222222" }
    error_message = "Every attachment names its own SCP."
  }
  assert {
    condition     = strcontains(output.rendered_policies["tenant-keys-111111111111"], "eu-west-1") && !strcontains(output.rendered_policies["tenant-keys-111111111111"], "us-west-2") && strcontains(output.rendered_policies["tenant-keys-222222222222"], "us-west-2") && !strcontains(output.rendered_policies["tenant-keys-222222222222"], "eu-west-1")
    error_message = "Each key guard has the DR region of its own account."
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policies["ci-account"]).Statement : s.Condition.StringNotEquals["aws:RequestedRegion"] if s.Sid == "RegistryOnlyInItsRegions"]) == ["eu-central-1", "eu-west-1"]
    error_message = "ECR is open in the given regions only."
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policies["platform"]).Statement : s.Condition.StringNotEquals["aws:PrincipalAccount"] if s.Sid == "FindingsChangedOnlyInSecurity"]) == "777777777777"
    error_message = "Findings are changed in the security account only."
  }
  assert {
    condition     = alltrue([for p in aws_organizations_policy.this : p.tags["psc:cell"] == "shared" && p.tags["psc:unit"] == "org-guardrails" && p.tags["psc:env"] == "prod"])
    error_message = "The policies carry the psc tags."
  }
}

run "before_the_first_core_account" {
  command = plan
  variables {
    core_accounts  = {}
    other_accounts = ["111111111111", "222222222222", "666666666666"]
  }
  assert {
    condition     = toset(keys(aws_organizations_policy_attachment.this)) == toset(["platform", "ci-account", "log-archive"])
    error_message = "The other rules do not wait for a core account."
  }
}
