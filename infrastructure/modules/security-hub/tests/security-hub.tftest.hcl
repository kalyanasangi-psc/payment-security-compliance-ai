# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {
  mock_resource "aws_securityhub_configuration_policy" {
    defaults = { id = "11111111-2222-3333-4444-555555555555" }
  }
}

override_data {
  target = data.aws_region.current
  values = { region = "eu-central-1" }
}
override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "777777777777" }
}
override_data {
  target = data.aws_sns_topic.findings
  values = { arn = "arn:aws:sns:eu-central-1:777777777777:psc-alarms-p1-findings" }
}
override_data {
  target = data.aws_organizations_organization.current
  values = { id = "o-a1b2c3d4e5", master_account_id = "555555555555" }
}

variables {
  environment          = "prod"
  home_region          = "eu-central-1"
  security_account_id  = "777777777777"
  organization_id      = "o-a1b2c3d4e5"
  organization_root_id = "r-ab12"
  security_hub_regions = ["eu-central-1", "eu-north-1", "eu-west-1", "us-east-1"]
}

run "every_account_and_region_we_use" {
  command = plan
  assert {
    condition     = aws_securityhub_finding_aggregator.this.region == "eu-central-1" && aws_securityhub_finding_aggregator.this.linking_mode == "SPECIFIED_REGIONS" && toset(aws_securityhub_finding_aggregator.this.specified_regions) == toset(["eu-north-1", "eu-west-1", "us-east-1"])
    error_message = "The findings of the other regions arrive in the home region."
  }
  assert {
    condition     = output.security_hub_regions == tolist(["eu-central-1", "eu-north-1", "eu-west-1", "us-east-1"])
    error_message = "The output names every region."
  }
  assert {
    condition     = aws_securityhub_organization_configuration.this.region == "eu-central-1" && aws_securityhub_organization_configuration.this.organization_configuration[0].configuration_type == "CENTRAL" && !aws_securityhub_organization_configuration.this.auto_enable && aws_securityhub_organization_configuration.this.auto_enable_standards == "NONE"
    error_message = "The settings come from the home region only."
  }
  assert {
    condition     = aws_securityhub_configuration_policy_association.this.target_id == "r-ab12" && aws_securityhub_configuration_policy_association.this.policy_id == "11111111-2222-3333-4444-555555555555" && aws_securityhub_configuration_policy_association.this.region == "eu-central-1"
    error_message = "The checks hold for the whole organisation."
  }
}

run "checks" {
  command = plan
  assert {
    condition     = aws_securityhub_configuration_policy.this.region == "eu-central-1" && aws_securityhub_configuration_policy.this.configuration_policy[0].service_enabled && toset(aws_securityhub_configuration_policy.this.configuration_policy[0].enabled_standard_arns) == toset(["arn:aws:securityhub:eu-central-1::standards/aws-foundational-security-best-practices/v/1.0.0", "arn:aws:securityhub:eu-central-1::standards/pci-dss/v/4.0.1"])
    error_message = "Both sets of checks are on, and no other."
  }
  assert {
    condition     = toset(aws_securityhub_configuration_policy.this.configuration_policy[0].security_controls_configuration[0].disabled_control_identifiers) == toset(["CloudTrail.2", "GuardDuty.7", "GuardDuty.8", "GuardDuty.11", "GuardDuty.12", "GuardDuty.13", "KMS.5"])
    error_message = "Seven checks are off, and no other."
  }
  assert {
    condition     = length(coalesce(aws_securityhub_configuration_policy.this.configuration_policy[0].security_controls_configuration[0].enabled_control_identifiers, [])) == 0 && length(aws_securityhub_configuration_policy.this.configuration_policy[0].security_controls_configuration[0].security_control_custom_parameter) == 0
    error_message = "No list of checks that would switch off all others, and no changed parameter."
  }
}

run "alarm" {
  command = plan
  assert {
    condition     = aws_cloudwatch_event_rule.alarm.region == "eu-central-1" && aws_cloudwatch_event_rule.alarm.name == "psc-checks-alarm" && aws_cloudwatch_event_rule.alarm.state == "ENABLED" && aws_cloudwatch_event_rule.alarm.event_pattern == output.rendered.pattern
    error_message = "One rule in the home region reports failed checks."
  }
  assert {
    condition     = aws_cloudwatch_event_target.alarm.region == "eu-central-1" && aws_cloudwatch_event_target.alarm.rule == "psc-checks-alarm" && aws_cloudwatch_event_target.alarm.arn == "arn:aws:sns:eu-central-1:777777777777:psc-alarms-p1-findings" && aws_cloudwatch_event_target.alarm.role_arn == null
    error_message = "It sends to the topic of modules/guardduty."
  }
  assert {
    condition     = one(aws_cloudwatch_event_target.alarm.input_transformer).input_template == output.rendered.message && one(aws_cloudwatch_event_target.alarm.input_transformer).input_paths == tomap(jsondecode(file("../../policies/detection/security-hub.json")).message.paths)
    error_message = "The message is the reviewed one, with five fields."
  }
  assert {
    condition     = data.aws_sns_topic.findings.name == "psc-alarms-p1-findings" && data.aws_sns_topic.findings.region == "eu-central-1"
    error_message = "The topic is looked up, so that a missing one stops the plan."
  }
}
