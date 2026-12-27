# GuardDuty for every account and region, and the alarm on its findings, applied once in the security account after
# modules/org-detection (ADR-0013 amendment 3).
#
# What is on, the severity and the message come from policies/detection/guardduty.json; this module holds no
# policy text. Not here: who receives the alarms. Subscriptions are made by hand.

data "aws_region" "current" {}
data "aws_caller_identity" "current" {}
data "aws_organizations_organization" "current" {}

locals {
  tags = {
    "psc:cell" = "shared"
    "psc:unit" = "guardduty"
    "psc:env"  = var.environment
  }

  policies_dir = "${path.module}/../../policies/detection"
  config       = jsondecode(file("${local.policies_dir}/guardduty.json"))
  regions      = toset(concat(local.config.regions, var.optin_regions))
  others       = setsubtract(local.regions, [var.home_region])
  topic_name   = "psc-alarms-p1-findings"
  home_bus     = "arn:aws:events:${var.home_region}:${var.security_account_id}:event-bus/default"

  # Every protection in every region. Nothing may stay unnamed: AWS switches on what nobody mentions.
  protections = merge([
    for region in local.regions : {
      for name, p in local.config.protections : "${region}/${name}" => {
        region  = region
        name    = name
        on      = p.on
        parts   = try(p.parts, {})
        members = !try(p.detectorOnly, false)
      }
    }
  ]...)

  pattern = jsonencode({
    source        = ["aws.guardduty"]
    "detail-type" = ["GuardDuty Finding"]
    detail        = { severity = [{ numeric = [">=", local.config.minimumSeverity] }] }
  })
  # EventBridge wants a JSON string, and jsonencode would write < and > as codes.
  message = "\"${local.config.message.text}\""

  topic_policy = templatefile("${local.policies_dir}/findings-topic.json", {
    security_account_id = var.security_account_id
    topic_arn           = "arn:aws:sns:${var.home_region}:${var.security_account_id}:${local.topic_name}"
  })
  forwarder_trust = templatefile("${local.policies_dir}/forwarder-role-trust.json", {
    security_account_id = var.security_account_id
  })
  forwarder_permissions = templatefile("${local.policies_dir}/forwarder-role-permissions.json", {
    home_region         = var.home_region
    security_account_id = var.security_account_id
  })
}

resource "aws_guardduty_detector" "this" {
  for_each                     = local.regions
  region                       = each.key
  enable                       = true
  finding_publishing_frequency = "ONE_HOUR" # a finding that repeats is reported again after that
  tags                         = merge(local.tags, { Name = "psc-guardduty" })

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = data.aws_region.current.region == var.home_region
      error_message = "The provider is configured for another region than the home region."
    }
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.security_account_id
      error_message = "The provider's credentials belong to another account than the security account."
    }
    precondition {
      condition     = data.aws_organizations_organization.current.id == var.organization_id && data.aws_organizations_organization.current.master_account_id != var.security_account_id
      error_message = "This is another organisation, or the security account is its management account."
    }
  }
}

# The security account's own detector.
resource "aws_guardduty_detector_feature" "this" {
  for_each    = local.protections
  region      = each.value.region
  detector_id = aws_guardduty_detector.this[each.value.region].id
  name        = each.value.name
  status      = { true = "ENABLED", false = "DISABLED" }[each.value.on]

  dynamic "additional_configuration" {
    for_each = each.value.parts
    content {
      name   = additional_configuration.key
      status = { true = "ENABLED", false = "DISABLED" }[additional_configuration.value]
    }
  }
}

# Every other account, present and future. The settings of the protections are below.
resource "aws_guardduty_organization_configuration" "this" {
  for_each                         = local.regions
  region                           = each.key
  detector_id                      = aws_guardduty_detector.this[each.key].id
  auto_enable_organization_members = "ALL"
  # First what is on and off, then the accounts, so that none starts with a protection we do not want.
  depends_on = [aws_guardduty_organization_configuration_feature.this]
}

resource "aws_guardduty_organization_configuration_feature" "this" {
  for_each    = { for key, p in local.protections : key => p if p.members }
  region      = each.value.region
  detector_id = aws_guardduty_detector.this[each.value.region].id
  name        = each.value.name
  auto_enable = { true = "ALL", false = "NONE" }[each.value.on]

  dynamic "additional_configuration" {
    for_each = each.value.parts
    content {
      name        = additional_configuration.key
      auto_enable = { true = "ALL", false = "NONE" }[additional_configuration.value]
    }
  }
}

# Findings arrive in the region where they were made. All go to the home region, and one rule there reports them.
resource "aws_iam_role" "forwarder" {
  name                 = "psc-findings-forwarder"
  assume_role_policy   = local.forwarder_trust
  max_session_duration = 3600
  tags                 = merge(local.tags, { Name = "psc-findings-forwarder" })
}

resource "aws_iam_role_policy" "forwarder" {
  name   = "forward"
  role   = aws_iam_role.forwarder.name
  policy = local.forwarder_permissions
}

resource "aws_iam_role_policies_exclusive" "forwarder" {
  role_name    = aws_iam_role.forwarder.name
  policy_names = [aws_iam_role_policy.forwarder.name]
}

resource "aws_iam_role_policy_attachments_exclusive" "forwarder" {
  role_name   = aws_iam_role.forwarder.name
  policy_arns = []
}

resource "aws_cloudwatch_event_rule" "forward" {
  for_each      = local.others
  region        = each.key
  name          = "psc-findings-forward"
  description   = "Passes GuardDuty findings of high severity on to the home region (C-10)."
  event_pattern = local.pattern
  state         = "ENABLED"
  tags          = merge(local.tags, { Name = "psc-findings-forward" })
}

resource "aws_cloudwatch_event_target" "forward" {
  for_each   = local.others
  region     = each.key
  rule       = aws_cloudwatch_event_rule.forward[each.key].name
  target_id  = "home-region"
  arn        = local.home_bus
  role_arn   = aws_iam_role.forwarder.arn
  depends_on = [aws_iam_role_policy.forwarder]
}

resource "aws_cloudwatch_event_rule" "alarm" {
  region        = var.home_region
  name          = "psc-findings-alarm"
  description   = "C-10: a GuardDuty finding of high severity in any account and region."
  event_pattern = local.pattern
  state         = "ENABLED"
  tags          = merge(local.tags, { Name = "psc-findings-alarm" })
}

resource "aws_cloudwatch_event_target" "alarm" {
  region     = var.home_region
  rule       = aws_cloudwatch_event_rule.alarm.name
  target_id  = "topic"
  arn        = aws_sns_topic.this.arn
  depends_on = [aws_sns_topic_policy.this]

  input_transformer {
    input_paths    = local.config.message.paths
    input_template = local.message
  }
}

resource "aws_sns_topic" "this" {
  region = var.home_region
  name   = local.topic_name
  tags   = merge(local.tags, { Name = local.topic_name })
}

resource "aws_sns_topic_policy" "this" {
  region = var.home_region
  arn    = aws_sns_topic.this.arn
  policy = local.topic_policy
}
