# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "555555555555" }
}
override_data {
  target = data.aws_organizations_organization.current
  values = {
    master_account_id = "555555555555"
    accounts          = [{ id = "555555555555", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "333333333333", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }]
  }
}

variables {
  environment           = "dev"
  management_account_id = "555555555555"
  ci_account_id         = "333333333333"
  registry_regions      = ["eu-west-1", "eu-central-1"]
}

# Plans only: the resources carry prevent_destroy, which a test's clean-up would run into.
run "dev" {
  command = plan
  variables {
    environment = "dev"
  }
  assert {
    condition     = aws_organizations_policy.ci_account.type == "SERVICE_CONTROL_POLICY" && aws_organizations_policy.ci_account.content == output.rendered_policy && !coalesce(aws_organizations_policy.ci_account.skip_destroy, false)
    error_message = "The policy is the rendered SCP."
  }
  assert {
    condition     = aws_organizations_policy_attachment.ci_account.target_id == "333333333333"
    error_message = "The SCP is attached to the CI account."
  }
  assert {
    condition     = alltrue([for s in jsondecode(output.rendered_policy).Statement : s.Effect == "Deny"]) && length(jsondecode(output.rendered_policy).Statement) == 9
    error_message = "The SCP has its nine denials and nothing else."
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policy).Statement : s.Condition.StringNotEquals["aws:RequestedRegion"] if s.Sid == "RegistryOnlyInItsRegions"]) == ["eu-central-1", "eu-west-1"]
    error_message = "ECR is open in the given regions only."
  }
  assert {
    condition     = aws_organizations_policy.ci_account.tags["psc:cell"] == "shared" && aws_organizations_policy.ci_account.tags["psc:unit"] == "org-guardrails" && aws_organizations_policy.ci_account.tags["psc:env"] == "dev"
    error_message = "The policy carries the psc tags."
  }
}

run "staging" {
  command = plan
  variables {
    environment = "staging"
  }
  assert {
    condition     = aws_organizations_policy.ci_account.type == "SERVICE_CONTROL_POLICY" && aws_organizations_policy.ci_account.content == output.rendered_policy && !coalesce(aws_organizations_policy.ci_account.skip_destroy, false)
    error_message = "The policy is the rendered SCP."
  }
  assert {
    condition     = aws_organizations_policy_attachment.ci_account.target_id == "333333333333"
    error_message = "The SCP is attached to the CI account."
  }
  assert {
    condition     = alltrue([for s in jsondecode(output.rendered_policy).Statement : s.Effect == "Deny"]) && length(jsondecode(output.rendered_policy).Statement) == 9
    error_message = "The SCP has its nine denials and nothing else."
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policy).Statement : s.Condition.StringNotEquals["aws:RequestedRegion"] if s.Sid == "RegistryOnlyInItsRegions"]) == ["eu-central-1", "eu-west-1"]
    error_message = "ECR is open in the given regions only."
  }
  assert {
    condition     = aws_organizations_policy.ci_account.tags["psc:cell"] == "shared" && aws_organizations_policy.ci_account.tags["psc:unit"] == "org-guardrails" && aws_organizations_policy.ci_account.tags["psc:env"] == "staging"
    error_message = "The policy carries the psc tags."
  }
}

run "prod" {
  command = plan
  variables {
    environment = "prod"
  }
  assert {
    condition     = aws_organizations_policy.ci_account.type == "SERVICE_CONTROL_POLICY" && aws_organizations_policy.ci_account.content == output.rendered_policy && !coalesce(aws_organizations_policy.ci_account.skip_destroy, false)
    error_message = "The policy is the rendered SCP."
  }
  assert {
    condition     = aws_organizations_policy_attachment.ci_account.target_id == "333333333333"
    error_message = "The SCP is attached to the CI account."
  }
  assert {
    condition     = alltrue([for s in jsondecode(output.rendered_policy).Statement : s.Effect == "Deny"]) && length(jsondecode(output.rendered_policy).Statement) == 9
    error_message = "The SCP has its nine denials and nothing else."
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policy).Statement : s.Condition.StringNotEquals["aws:RequestedRegion"] if s.Sid == "RegistryOnlyInItsRegions"]) == ["eu-central-1", "eu-west-1"]
    error_message = "ECR is open in the given regions only."
  }
  assert {
    condition     = aws_organizations_policy.ci_account.tags["psc:cell"] == "shared" && aws_organizations_policy.ci_account.tags["psc:unit"] == "org-guardrails" && aws_organizations_policy.ci_account.tags["psc:env"] == "prod"
    error_message = "The policy carries the psc tags."
  }
}
