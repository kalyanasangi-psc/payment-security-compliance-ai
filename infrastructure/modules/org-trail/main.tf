# The organisation's CloudTrail trail and the alarms on it, applied once in the management account
# (ADR-0013 amendment 2). The trail records every account and region; its bucket is modules/trail-archive.
#
# Filters and policies come from the reviewed files in policies/detection; this module holds no policy text.
# Not here: who receives the alarms. Subscriptions are made by hand, so that no address is in the repository.

data "aws_region" "current" {}
data "aws_caller_identity" "current" {}
data "aws_organizations_organization" "current" {}

locals {
  tags = {
    "psc:cell" = "shared"
    "psc:unit" = "org-trail"
    "psc:env"  = var.environment
  }

  policies_dir = "${path.module}/../../policies/detection"
  log_group    = "psc-organisation-trail"
  trail_arn    = "arn:aws:cloudtrail:${var.region}:${var.management_account_id}:trail/${var.trail_name}"
  topic_name   = "psc-alarms-p1-security"

  role_trust = templatefile("${local.policies_dir}/trail-role-trust.json", {
    management_account_id = var.management_account_id
    trail_arn             = local.trail_arn
  })
  role_permissions = templatefile("${local.policies_dir}/trail-role-permissions.json", {
    log_group             = local.log_group
    management_account_id = var.management_account_id
    organization_id       = var.organization_id
    trail_region          = var.region
  })
  topic_policy = templatefile("${local.policies_dir}/topic.json", {
    management_account_id = var.management_account_id
    topic_arn             = "arn:aws:sns:${var.region}:${var.management_account_id}:${local.topic_name}"
    trail_region          = var.region
  })

  alarms = jsondecode(templatefile("${local.policies_dir}/alarms.json", {
    log_archive_account_id = var.log_archive_account_id
    management_account_id  = var.management_account_id
    security_account_id    = var.security_account_id
  })).alarms

  issuer = "userIdentity.sessionContext.sessionIssuer"

  # One filter per rule. Each rule becomes a list of groups, and each group a list of alternatives. A value
  # between percent signs is a regular expression and stands without quotes. Only two or more alternatives get
  # parentheses around them.
  rules = merge([
    for id, alarm in local.alarms : {
      for i, rule in alarm.rules : format("%s-%02d", id, i + 1) => {
        alarm = id
        groups = concat(
          [for s in [try(rule.source, "")] : ["($.eventSource = \"${s}\")"] if s != ""],
          [for names in [try(rule.names, [])] : [for n in names : "($.eventName = \"${n}\")"] if length(names) > 0],
          [for c in [try(rule.changes, false)] : ["($.readOnly NOT EXISTS)", "($.readOnly IS FALSE)"] if c],
          [for names in [try(rule.others_than, [])] : [
            "($.${local.issuer}.type NOT EXISTS)",
            "($.${local.issuer}.type != \"Role\")",
            format(["%s", "(%s)"][min(length(names), 2) - 1], join(" && ", [for n in names : "($.${local.issuer}.userName != \"${n}\")"])),
          ] if length(names) > 0],
          [for f in sort(keys(try(rule.is, {}))) : [for v in rule.is[f] : "($.${f} = ${replace("\"${v}\"", "/^\"(%.*%)\"$/", "$1")})"]],
          [for f in sort(keys(try(rule.not, {}))) : ["($.${f} NOT EXISTS)", format(["%s", "(%s)"][min(length(rule.not[f]), 2) - 1], join(" && ", [for v in rule.not[f] : "($.${f} != \"${v}\")"]))]],
          [for f in sort(try(rule.absent, [])) : ["($.${f} NOT EXISTS)"]],
        )
      }
    }
  ]...)
  filters = {
    for name, rule in local.rules : name => {
      alarm   = rule.alarm
      pattern = "{ ${join(" && ", [for g in rule.groups : format(["%s", "(%s)"][min(length(g), 2) - 1], join(" || ", g))])} }"
    }
  }
}

resource "aws_cloudwatch_log_group" "this" {
  name              = local.log_group
  retention_in_days = 90 # the locked bucket keeps the record itself for a year
  skip_destroy      = true
  tags              = merge(local.tags, { Name = local.log_group })

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = data.aws_region.current.region == var.region
      error_message = "The provider is configured for another region."
    }
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.management_account_id
      error_message = "The provider's credentials belong to another account than the management account."
    }
    precondition {
      condition     = data.aws_organizations_organization.current.master_account_id == var.management_account_id && data.aws_organizations_organization.current.id == var.organization_id
      error_message = "management_account_id or organization_id is not that of this organisation."
    }
    precondition {
      condition     = contains(data.aws_organizations_organization.current.aws_service_access_principals, "cloudtrail.amazonaws.com")
      error_message = "The organisation has not given CloudTrail trusted access."
    }
  }
}

# CloudTrail writes to the log group as this role, and only for our trail.
resource "aws_iam_role" "this" {
  name                 = "psc-trail-delivery"
  assume_role_policy   = local.role_trust
  max_session_duration = 3600
  tags                 = merge(local.tags, { Name = "psc-trail-delivery" })
}

resource "aws_iam_role_policy" "this" {
  name   = "delivery"
  role   = aws_iam_role.this.name
  policy = local.role_permissions
}

resource "aws_iam_role_policies_exclusive" "this" {
  role_name    = aws_iam_role.this.name
  policy_names = [aws_iam_role_policy.this.name]
}

resource "aws_iam_role_policy_attachments_exclusive" "this" {
  role_name   = aws_iam_role.this.name
  policy_arns = []
}

resource "aws_cloudtrail" "this" {
  name                          = var.trail_name
  s3_bucket_name                = var.bucket_name
  is_organization_trail         = true
  is_multi_region_trail         = true
  include_global_service_events = true
  enable_logging                = true
  enable_log_file_validation    = true
  cloud_watch_logs_group_arn    = "${aws_cloudwatch_log_group.this.arn}:*"
  cloud_watch_logs_role_arn     = aws_iam_role.this.arn
  tags                          = merge(local.tags, { Name = var.trail_name })
  depends_on                    = [aws_iam_role_policy.this]

  # Nothing is left out here, KMS included: several alarms depend on it.
  advanced_event_selector {
    name = "Every management event"
    field_selector {
      field  = "eventCategory"
      equals = ["Management"]
    }
  }
  # Object events cost extra, so only what the alarms need. Of the trail's own bucket everything but plain
  # writes: recording CloudTrail's own would make it record itself.
  advanced_event_selector {
    name = "Changes to the trail's bucket"
    field_selector {
      field  = "eventCategory"
      equals = ["Data"]
    }
    field_selector {
      field  = "resources.type"
      equals = ["AWS::S3::Object"]
    }
    field_selector {
      field  = "readOnly"
      equals = ["false"]
    }
    field_selector {
      field      = "eventName"
      not_equals = ["PutObject"]
    }
    field_selector {
      field       = "resources.ARN"
      starts_with = ["arn:aws:s3:::${var.bucket_name}/"]
    }
  }
  dynamic "advanced_event_selector" {
    for_each = var.anchor_buckets[*]
    content {
      name = "Writes to audit anchors"
      field_selector {
        field  = "eventCategory"
        equals = ["Data"]
      }
      field_selector {
        field  = "resources.type"
        equals = ["AWS::S3::Object"]
      }
      field_selector {
        field  = "readOnly"
        equals = ["false"]
      }
      field_selector {
        field       = "resources.ARN"
        starts_with = ["arn:aws:s3:::${advanced_event_selector.value}/"]
      }
    }
  }
  dynamic "advanced_event_selector" {
    for_each = var.evidence_buckets[*]
    content {
      name = "Deletions of evidence"
      field_selector {
        field  = "eventCategory"
        equals = ["Data"]
      }
      field_selector {
        field  = "resources.type"
        equals = ["AWS::S3::Object"]
      }
      field_selector {
        field       = "eventName"
        starts_with = ["DeleteObject"]
      }
      field_selector {
        field       = "resources.ARN"
        starts_with = ["arn:aws:s3:::${advanced_event_selector.value}/"]
      }
    }
  }

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_cloudwatch_log_metric_filter" "this" {
  for_each       = local.filters
  name           = "psc-trail-${each.key}"
  log_group_name = aws_cloudwatch_log_group.this.name
  pattern        = each.value.pattern
  metric_transformation {
    namespace = "PSC/Trail"
    name      = each.value.alarm
    value     = "1"
  }
}

resource "aws_sns_topic" "this" {
  name = local.topic_name
  tags = merge(local.tags, { Name = local.topic_name })
}

resource "aws_sns_topic_policy" "this" {
  arn    = aws_sns_topic.this.arn
  policy = local.topic_policy
}

# On at the first event. It looks back half an hour, because CloudTrail delivers late: an event may be counted
# in a period that is already over. While it is on, further events send no message.
resource "aws_cloudwatch_metric_alarm" "event" {
  for_each            = local.alarms
  alarm_name          = "psc-trail-${each.key}"
  alarm_description   = "${each.key}: ${each.value.title}. See ${substr(each.key, 0, 4)} in documentation/operations/ALARMS.md; who did it stands in the log group ${local.log_group}."
  namespace           = "PSC/Trail"
  metric_name         = each.key
  statistic           = "Sum"
  comparison_operator = "GreaterThanOrEqualToThreshold"
  threshold           = 1
  period              = 300
  evaluation_periods  = 6
  datapoints_to_alarm = 1
  treat_missing_data  = "notBreaching"
  actions_enabled     = true
  alarm_actions       = [aws_sns_topic.this.arn]
  tags                = merge(local.tags, { Name = "psc-trail-${each.key}" })
  depends_on          = [aws_cloudwatch_log_metric_filter.this, aws_sns_topic_policy.this]
}

# Without events every alarm above is blind.
resource "aws_cloudwatch_metric_alarm" "heartbeat" {
  alarm_name          = "psc-trail-T-01"
  alarm_description   = "T-01: no CloudTrail events arrive, so every alarm on them is blind. See documentation/operations/ALARMS.md."
  namespace           = "AWS/Logs"
  metric_name         = "IncomingLogEvents"
  dimensions          = { LogGroupName = aws_cloudwatch_log_group.this.name }
  statistic           = "Sum"
  comparison_operator = "LessThanThreshold"
  threshold           = 1
  period              = 300
  evaluation_periods  = 3
  datapoints_to_alarm = 3
  treat_missing_data  = "breaching"
  actions_enabled     = true
  alarm_actions       = [aws_sns_topic.this.arn]
  tags                = merge(local.tags, { Name = "psc-trail-T-01" })
  depends_on          = [aws_sns_topic_policy.this]
}
