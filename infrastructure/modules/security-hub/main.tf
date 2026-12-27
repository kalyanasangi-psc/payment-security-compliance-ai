# Security Hub's checks for every account in the regions we use, and the alarm on failed ones, applied once in the
# security account after modules/org-detection and modules/guardduty (ADR-0013 amendment 4).
#
# Checks, severity and message come from policies/detection/security-hub.json. Not here: a recorder of AWS Config,
# which Security Hub makes itself, and the topic, which belongs to modules/guardduty.

data "aws_region" "current" {}
data "aws_caller_identity" "current" {}
data "aws_organizations_organization" "current" {}

# Must exist: a rule without a topic would report to nobody.
data "aws_sns_topic" "findings" {
  region = var.home_region
  name   = "psc-alarms-p1-findings"
}

locals {
  tags = {
    "psc:cell" = "shared"
    "psc:unit" = "security-hub"
    "psc:env"  = var.environment
  }

  config    = jsondecode(file("${path.module}/../../policies/detection/security-hub.json"))
  linked    = sort(setsubtract(var.security_hub_regions, [var.home_region]))
  standards = [for s in local.config.standards : "arn:aws:securityhub:${var.home_region}::standards/${s}"]
  off       = sort(keys(local.config.switchedOff))

  # Only checks of Security Hub itself: findings that GuardDuty passes to it are reported by C-10.
  pattern = jsonencode({
    source        = ["aws.securityhub"]
    "detail-type" = ["Security Hub Findings - Imported"]
    detail = {
      findings = {
        ProductArn  = [{ wildcard = "arn:aws:securityhub:*::product/aws/securityhub" }]
        Compliance  = { Status = ["FAILED"] }
        RecordState = ["ACTIVE"]
        Severity    = { Label = [local.config.severity] }
        Workflow    = { Status = ["NEW"] }
      }
    }
  })
  # EventBridge wants a JSON string, and jsonencode would write < and > as codes.
  message = "\"${local.config.message.text}\""
}

# The findings of all regions arrive in the home region, and EventBridge there sees them.
resource "aws_securityhub_finding_aggregator" "this" {
  region            = var.home_region
  linking_mode      = "SPECIFIED_REGIONS"
  specified_regions = local.linked

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = data.aws_region.current.region == var.home_region
      error_message = "The provider is configured for another region than home_region."
    }
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.security_account_id
      error_message = "The provider's credentials belong to another account than the security account."
    }
    precondition {
      condition     = data.aws_organizations_organization.current.id == var.organization_id
      error_message = "organization_id is not that of this organisation."
    }
    precondition {
      condition     = data.aws_organizations_organization.current.master_account_id != var.security_account_id
      error_message = "The management account must not manage Security Hub."
    }
  }
}

# Settings come from here only, for accounts present and future. AWS calls this way legacy; the provider does not
# know the newer one yet (ADR-0013 amendment 4).
resource "aws_securityhub_organization_configuration" "this" {
  region                = var.home_region
  auto_enable           = false
  auto_enable_standards = "NONE"

  organization_configuration {
    configuration_type = "CENTRAL"
  }

  depends_on = [aws_securityhub_finding_aggregator.this]

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_securityhub_configuration_policy" "this" {
  region      = var.home_region
  name        = "psc-checks"
  description = "The checks for every account (ADR-0013 amendment 4)."

  configuration_policy {
    service_enabled       = true
    enabled_standard_arns = local.standards

    security_controls_configuration {
      disabled_control_identifiers = local.off
    }
  }

  depends_on = [aws_securityhub_organization_configuration.this]

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_securityhub_configuration_policy_association" "this" {
  region    = var.home_region
  target_id = var.organization_root_id
  policy_id = aws_securityhub_configuration_policy.this.id

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_cloudwatch_event_rule" "alarm" {
  region        = var.home_region
  name          = "psc-checks-alarm"
  description   = "C-10b: a critical check of Security Hub fails in any account and region we use."
  event_pattern = local.pattern
  state         = "ENABLED"
  tags          = merge(local.tags, { Name = "psc-checks-alarm" })
}

resource "aws_cloudwatch_event_target" "alarm" {
  region    = var.home_region
  rule      = aws_cloudwatch_event_rule.alarm.name
  target_id = "topic"
  arn       = data.aws_sns_topic.findings.arn

  input_transformer {
    input_paths    = local.config.message.paths
    input_template = local.message
  }
}
