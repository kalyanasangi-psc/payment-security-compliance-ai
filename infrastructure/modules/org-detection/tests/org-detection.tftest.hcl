# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {
  mock_resource "aws_organizations_policy" {
    defaults = { id = "p-ab12cd34" }
  }
}

override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "555555555555" }
}
override_data {
  target = data.aws_organizations_organization.current
  values = {
    id                            = "o-a1b2c3d4e5"
    master_account_id             = "555555555555"
    aws_service_access_principals = ["cloudtrail.amazonaws.com", "guardduty.amazonaws.com", "securityhub.amazonaws.com"]
    enabled_policy_types          = ["SERVICE_CONTROL_POLICY", "AISERVICES_OPT_OUT_POLICY", "SECURITYHUB_POLICY"]
    roots                         = [{ id = "r-ab12", arn = "", name = "Root", policy_types = [] }]
    accounts                      = [{ id = "555555555555", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }]
  }
}

variables {
  environment           = "prod"
  management_account_id = "555555555555"
  security_account_id   = "777777777777"
  organization_id       = "o-a1b2c3d4e5"
  home_region           = "eu-central-1"
  security_hub_regions  = ["eu-central-1", "eu-north-1", "eu-west-1", "us-east-1"]
}

run "administrator" {
  command = plan
  assert {
    condition     = length(aws_guardduty_organization_admin_account.this) == 17 && alltrue([for region, a in aws_guardduty_organization_admin_account.this : a.region == region && a.admin_account_id == "777777777777"])
    error_message = "The security account is GuardDuty's administrator in every region."
  }
  assert {
    condition     = output.regions == tolist(jsondecode(file("../../policies/detection/guardduty.json")).regions)
    error_message = "The regions are the reviewed ones."
  }
  assert {
    condition     = aws_organizations_policy.ai_opt_out.type == "AISERVICES_OPT_OUT_POLICY" && jsondecode(aws_organizations_policy.ai_opt_out.content) == jsondecode(file("../../policies/detection/ai-opt-out.json"))
    error_message = "The refusal of AI training is the reviewed one."
  }
  assert {
    condition     = aws_organizations_policy_attachment.ai_opt_out.target_id == "r-ab12"
    error_message = "The refusal holds for the whole organisation."
  }
}

run "security_hub" {
  command = plan
  assert {
    condition     = aws_securityhub_organization_admin_account.this.region == "eu-central-1" && aws_securityhub_organization_admin_account.this.admin_account_id == "777777777777"
    error_message = "The security account manages Security Hub."
  }
  assert {
    condition     = aws_organizations_policy.security_hub.type == "SECURITYHUB_POLICY" && aws_organizations_policy.security_hub.content == output.rendered.security_hub_plan
    error_message = "The policy is the rendered one."
  }
  assert {
    condition     = jsondecode(aws_organizations_policy.security_hub.content).securityhub.hub_configurations.default.pricing_plan["@@assign"] == "securityhub" && keys(jsondecode(aws_organizations_policy.security_hub.content).securityhub.hub_configurations) == ["@@operators_allowed_for_child_policies", "default"]
    error_message = "Every region has the plan without charge."
  }
  assert {
    condition     = jsondecode(aws_organizations_policy.security_hub.content).securityhub.enable_in_regions["@@assign"] == ["eu-central-1", "eu-north-1", "eu-west-1", "us-east-1"] && length(jsondecode(aws_organizations_policy.security_hub.content).securityhub.disable_in_regions["@@assign"]) == 0
    error_message = "Security Hub is on in the regions we use."
  }
  assert {
    condition     = aws_organizations_policy_attachment.security_hub.target_id == "r-ab12" && output.organization_root_id == "r-ab12"
    error_message = "The policy holds for the whole organisation."
  }
}

run "opt_in_region_in_use" {
  command = plan
  variables {
    optin_regions        = ["eu-south-1"]
    security_hub_regions = ["us-east-1", "eu-south-1", "eu-central-1"]
  }
  assert {
    condition     = output.security_hub_regions == tolist(["eu-central-1", "eu-south-1", "us-east-1"])
    error_message = "A region that was switched on can be used, in any order."
  }
}

run "one_more_region" {
  command = plan
  variables {
    optin_regions = ["me-central-1"]
  }
  assert {
    condition     = length(output.regions) == 18 && contains(output.regions, "me-central-1")
    error_message = "A region that was switched on is watched as well."
  }
}
