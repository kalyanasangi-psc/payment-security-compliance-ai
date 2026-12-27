# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {
  mock_resource "aws_iam_role" {
    defaults = { arn = "arn:aws:iam::777777777777:role/psc-findings-forwarder" }
  }
  mock_resource "aws_sns_topic" {
    defaults = { arn = "arn:aws:sns:eu-central-1:777777777777:psc-alarms-p1-findings" }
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
  target = data.aws_organizations_organization.current
  values = {
    id                            = "o-a1b2c3d4e5"
    master_account_id             = "555555555555"
    aws_service_access_principals = ["cloudtrail.amazonaws.com", "guardduty.amazonaws.com"]
    enabled_policy_types          = ["SERVICE_CONTROL_POLICY", "AISERVICES_OPT_OUT_POLICY"]
    roots                         = [{ id = "r-ab12", arn = "", name = "Root", policy_types = [] }]
    accounts                      = [{ id = "555555555555", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }, { id = "777777777777", arn = "", email = "", joined_method = "", joined_timestamp = "", name = "", state = "ACTIVE", status = "ACTIVE" }]
  }
}

variables {
  environment         = "prod"
  home_region         = "eu-central-1"
  security_account_id = "777777777777"
  organization_id     = "o-a1b2c3d4e5"
}

run "every_region_and_account" {
  command = plan
  assert {
    condition     = length(aws_guardduty_detector.this) == 17 && alltrue([for region, d in aws_guardduty_detector.this : d.region == region && d.enable && d.finding_publishing_frequency == "ONE_HOUR"])
    error_message = "GuardDuty is on in every region."
  }
  assert {
    condition     = length(aws_guardduty_organization_configuration.this) == 17 && alltrue([for region, o in aws_guardduty_organization_configuration.this : o.region == region && o.auto_enable_organization_members == "ALL"])
    error_message = "Every account is covered, present and future."
  }
}

run "protections" {
  command = plan
  assert {
    condition     = length(aws_guardduty_detector_feature.this) == 17 * 8 && length(aws_guardduty_organization_configuration_feature.this) == 17 * 7
    error_message = "Every protection is named, for the security account and for the others."
  }
  assert {
    condition     = alltrue([for f in aws_guardduty_detector_feature.this : (f.status == "ENABLED") == contains(["S3_DATA_EVENTS", "EKS_AUDIT_LOGS", "RDS_LOGIN_EVENTS", "LAMBDA_NETWORK_LOGS"], f.name) && contains(["ENABLED", "DISABLED"], f.status)])
    error_message = "Four protections are on in the security account, and no other."
  }
  assert {
    condition     = alltrue([for f in aws_guardduty_organization_configuration_feature.this : f.auto_enable == { true = "ALL", false = "NONE" }[contains(["S3_DATA_EVENTS", "EKS_AUDIT_LOGS", "RDS_LOGIN_EVENTS", "LAMBDA_NETWORK_LOGS"], f.name)]])
    error_message = "The same four are on in every other account."
  }
  assert {
    condition     = alltrue([for f in aws_guardduty_detector_feature.this : alltrue([for a in f.additional_configuration : a.status == "DISABLED"])]) && alltrue([for f in aws_guardduty_organization_configuration_feature.this : alltrue([for a in f.additional_configuration : a.auto_enable == "NONE"])])
    error_message = "No part of a protection is on."
  }
  assert {
    condition     = alltrue([for key, f in aws_guardduty_detector_feature.this : key == "${f.region}/${f.name}"]) && alltrue([for key, f in aws_guardduty_organization_configuration_feature.this : key == "${f.region}/${f.name}"])
    error_message = "Every setting is made in its own region."
  }
  assert {
    condition = alltrue([
      for f in concat(values(aws_guardduty_detector_feature.this)[*], values(aws_guardduty_organization_configuration_feature.this)[*]) :
      join(",", sort(f.additional_configuration[*].name)) == join(",", sort(keys(try(jsondecode(file("../../policies/detection/guardduty.json")).protections[f.name].parts, {}))))
    ])
    error_message = "Every part of a protection is named, in every region, for the security account and for the others."
  }
}

run "alarm" {
  command = plan
  assert {
    condition     = length(aws_cloudwatch_event_rule.forward) == 16 && !contains(keys(aws_cloudwatch_event_rule.forward), "eu-central-1") && alltrue([for region, r in aws_cloudwatch_event_rule.forward : r.region == region && r.name == "psc-findings-forward" && r.state == "ENABLED" && r.event_pattern == output.rendered.pattern])
    error_message = "Every other region passes its findings on."
  }
  assert {
    condition     = length(aws_cloudwatch_event_target.forward) == 16 && alltrue([for region, t in aws_cloudwatch_event_target.forward : t.region == region && t.rule == "psc-findings-forward" && t.arn == "arn:aws:events:eu-central-1:777777777777:event-bus/default" && t.role_arn == "arn:aws:iam::777777777777:role/psc-findings-forwarder" && length(t.input_transformer) == 0])
    error_message = "They go to the home region, unchanged, as the forwarder."
  }
  assert {
    condition     = aws_cloudwatch_event_rule.alarm.region == "eu-central-1" && aws_cloudwatch_event_rule.alarm.state == "ENABLED" && aws_cloudwatch_event_rule.alarm.event_pattern == output.rendered.pattern && jsondecode(output.rendered.pattern) == { source = ["aws.guardduty"], "detail-type" = ["GuardDuty Finding"], detail = { severity = [{ numeric = [">=", 7] }] } }
    error_message = "One rule reports findings of severity 7 and more."
  }
  assert {
    condition     = aws_cloudwatch_event_target.alarm.region == "eu-central-1" && aws_cloudwatch_event_target.alarm.rule == "psc-findings-alarm" && aws_cloudwatch_event_target.alarm.arn == "arn:aws:sns:eu-central-1:777777777777:psc-alarms-p1-findings" && aws_cloudwatch_event_target.alarm.role_arn == null
    error_message = "It sends to the topic."
  }
  assert {
    condition     = one(aws_cloudwatch_event_target.alarm.input_transformer).input_template == output.rendered.message && one(aws_cloudwatch_event_target.alarm.input_transformer).input_paths == tomap(jsondecode(file("../../policies/detection/guardduty.json")).message.paths)
    error_message = "The message is the reviewed one, with six fields."
  }
  assert {
    condition     = aws_sns_topic.this.name == "psc-alarms-p1-findings" && aws_sns_topic.this.region == "eu-central-1" && aws_sns_topic_policy.this.region == "eu-central-1" && aws_sns_topic_policy.this.policy == output.rendered.topic_policy
    error_message = "The topic has the reviewed policy."
  }
  assert {
    condition     = aws_iam_role.forwarder.name == "psc-findings-forwarder" && aws_iam_role.forwarder.assume_role_policy == output.rendered.forwarder_trust && aws_iam_role_policy.forwarder.policy == output.rendered.forwarder_permissions && length(aws_iam_role_policy_attachments_exclusive.forwarder.policy_arns) == 0
    error_message = "The forwarder has the reviewed policies and no other."
  }
}

run "one_more_region" {
  command = plan
  variables {
    optin_regions = ["me-central-1"]
  }
  assert {
    condition     = length(output.regions) == 18 && aws_guardduty_detector.this["me-central-1"].enable && aws_cloudwatch_event_rule.forward["me-central-1"].state == "ENABLED"
    error_message = "A region that was switched on is watched as well."
  }
}
