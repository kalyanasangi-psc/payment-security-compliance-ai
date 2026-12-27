# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {
  mock_resource "aws_cloudwatch_log_group" {
    defaults = { arn = "arn:aws:logs:eu-central-1:555555555555:log-group:psc-organisation-trail" }
  }
  mock_resource "aws_iam_role" {
    defaults = { arn = "arn:aws:iam::555555555555:role/psc-trail-delivery" }
  }
  mock_resource "aws_sns_topic" {
    defaults = { arn = "arn:aws:sns:eu-central-1:555555555555:psc-alarms-p1-security" }
  }
}

override_data {
  target = data.aws_region.current
  values = { region = "eu-central-1" }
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
    aws_service_access_principals = ["cloudtrail.amazonaws.com"]
  }
}

variables {
  environment            = "prod"
  region                 = "eu-central-1"
  management_account_id  = "555555555555"
  log_archive_account_id = "444444444444"
  security_account_id    = "777777777777"
  organization_id        = "o-a1b2c3d4e5"
  trail_name             = "psc-organisation"
  bucket_name            = "psc-prod-trail-eu-north-1-a1b2c3d4"
  anchor_buckets         = ["psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4", "psc-cell-1-staging-audit-anchors-eu-north-1-a1b2c3d4"]
  evidence_buckets       = ["psc-cell-1-prod-evidence-eu-central-1-a1b2c3d4"]
}

# Plans only: the resources carry prevent_destroy, which a test's clean-up would run into.

run "trail" {
  command = plan
  assert {
    condition     = aws_cloudtrail.this.is_organization_trail && aws_cloudtrail.this.is_multi_region_trail && aws_cloudtrail.this.include_global_service_events && aws_cloudtrail.this.enable_logging && aws_cloudtrail.this.enable_log_file_validation
    error_message = "The trail records every account and region, with global services and digests."
  }
  assert {
    condition     = aws_cloudtrail.this.name == "psc-organisation" && aws_cloudtrail.this.s3_bucket_name == "psc-prod-trail-eu-north-1-a1b2c3d4" && aws_cloudtrail.this.kms_key_id == null && aws_cloudtrail.this.sns_topic_name == null
    error_message = "The trail writes to the locked bucket, without a key of ours."
  }
  assert {
    condition     = length(aws_cloudtrail.this.event_selector) == 0 && length(aws_cloudtrail.this.advanced_event_selector) == 5
    error_message = "One selector for management events, one for the trail's bucket, one per other bucket."
  }
  assert {
    condition     = one([for s in aws_cloudtrail.this.advanced_event_selector : [for f in s.field_selector : [f.field, tolist(f.equals)]] if s.name == "Every management event"]) == [["eventCategory", tolist(["Management"])]]
    error_message = "No management event is left out, those of KMS included."
  }
  assert {
    condition = toset(flatten([for s in aws_cloudtrail.this.advanced_event_selector : [for f in s.field_selector : f.starts_with if f.field == "resources.ARN"] if s.name == "Writes to audit anchors"])) == toset([
      "arn:aws:s3:::psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4/", "arn:aws:s3:::psc-cell-1-staging-audit-anchors-eu-north-1-a1b2c3d4/",
    ]) && alltrue([for s in aws_cloudtrail.this.advanced_event_selector : contains([for f in s.field_selector : "${f.field}=${join(",", coalesce(f.equals, []))}"], "readOnly=false") if s.name == "Writes to audit anchors"])
    error_message = "Every write to an anchor bucket is recorded, and no read."
  }
  assert {
    condition     = one([for s in aws_cloudtrail.this.advanced_event_selector : sort(flatten([for f in s.field_selector : coalesce(f.starts_with, [])])) if s.name == "Deletions of evidence"]) == tolist(["DeleteObject", "arn:aws:s3:::psc-cell-1-prod-evidence-eu-central-1-a1b2c3d4/"])
    error_message = "Only deletions are recorded in an evidence bucket."
  }
  assert {
    condition = one([for s in aws_cloudtrail.this.advanced_event_selector : { for f in s.field_selector : f.field => sort(concat(coalesce(f.equals, []), coalesce(f.not_equals, []), coalesce(f.starts_with, []))) } if s.name == "Changes to the trail's bucket"]) == {
      "eventCategory" = tolist(["Data"]), "resources.type" = tolist(["AWS::S3::Object"]), "readOnly" = tolist(["false"])
      "eventName"     = tolist(["PutObject"]), "resources.ARN" = tolist(["arn:aws:s3:::psc-prod-trail-eu-north-1-a1b2c3d4/"])
    } && alltrue([for s in aws_cloudtrail.this.advanced_event_selector : alltrue([for f in s.field_selector : length(coalesce(f.not_equals, [])) == 1 if f.field == "eventName"]) if s.name == "Changes to the trail's bucket"])
    error_message = "Of the trail's bucket every change but a plain write is recorded."
  }
  assert {
    condition     = aws_cloudtrail.this.cloud_watch_logs_group_arn == "arn:aws:logs:eu-central-1:555555555555:log-group:psc-organisation-trail:*" && aws_cloudtrail.this.cloud_watch_logs_role_arn == "arn:aws:iam::555555555555:role/psc-trail-delivery"
    error_message = "The events reach the log group, or every alarm is blind."
  }
  assert {
    condition     = output.watched_buckets == ["psc-prod-trail-eu-north-1-a1b2c3d4", "psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4", "psc-cell-1-staging-audit-anchors-eu-north-1-a1b2c3d4", "psc-cell-1-prod-evidence-eu-central-1-a1b2c3d4"]
    error_message = "The output names every bucket whose objects are watched."
  }
  assert {
    condition     = aws_cloudwatch_log_group.this.retention_in_days == 90 && aws_cloudwatch_log_group.this.name == "psc-organisation-trail"
    error_message = "The log group keeps 90 days."
  }
  assert {
    condition     = aws_iam_role.this.name == "psc-trail-delivery" && aws_iam_role.this.assume_role_policy == output.rendered.role_trust && aws_iam_role_policy.this.policy == output.rendered.role_permissions && length(aws_iam_role_policy_attachments_exclusive.this.policy_arns) == 0
    error_message = "The role has the reviewed policies and no other."
  }
}

run "alarms" {
  command = plan
  assert {
    condition     = toset(keys(aws_cloudwatch_metric_alarm.event)) == toset(keys(jsondecode(file("../../policies/detection/alarms.json")).alarms)) && length(aws_cloudwatch_metric_alarm.event) == 18
    error_message = "Every alarm of the reviewed file exists."
  }
  assert {
    condition     = alltrue([for id, a in aws_cloudwatch_metric_alarm.event : a.namespace == "PSC/Trail" && a.metric_name == id && a.statistic == "Sum" && a.threshold == 1 && a.comparison_operator == "GreaterThanOrEqualToThreshold" && a.period == 300 && a.evaluation_periods == 6 && a.datapoints_to_alarm == 1 && a.treat_missing_data == "notBreaching" && a.actions_enabled])
    error_message = "One event within half an hour raises the alarm."
  }
  assert {
    condition     = alltrue([for name, f in aws_cloudwatch_log_metric_filter.this : f.pattern == output.rendered.filters[name] && one(f.metric_transformation).namespace == "PSC/Trail" && one(f.metric_transformation).value == "1" && one(f.metric_transformation).default_value == null && startswith(name, "${one(f.metric_transformation).name}-")])
    error_message = "Every filter counts for its own alarm."
  }
  assert {
    condition     = alltrue([for a in concat(values(aws_cloudwatch_metric_alarm.event), [aws_cloudwatch_metric_alarm.heartbeat]) : a.alarm_actions == toset(["arn:aws:sns:eu-central-1:555555555555:psc-alarms-p1-security"]) && a.actions_enabled && startswith(a.alarm_name, "psc-trail-")])
    error_message = "Every alarm sends to the topic, under a name its policy allows."
  }
  assert {
    condition     = alltrue([for f in aws_cloudwatch_log_metric_filter.this : f.log_group_name == "psc-organisation-trail"])
    error_message = "Every filter reads the trail's log group."
  }
  assert {
    condition     = toset([for f in aws_cloudwatch_log_metric_filter.this : one(f.metric_transformation).name]) == toset(keys(aws_cloudwatch_metric_alarm.event))
    error_message = "No alarm is without a filter."
  }
  assert {
    condition     = strcontains(output.rendered.filters["C-04-01"], "444444444444") && strcontains(output.rendered.filters["C-01b-06"], "555555555555") && strcontains(output.rendered.filters["C-01b-09"], "($.recipientAccountId != \"777777777777\")")
    error_message = "The account rules name the right accounts."
  }
  assert {
    condition     = aws_cloudwatch_metric_alarm.heartbeat.metric_name == "IncomingLogEvents" && aws_cloudwatch_metric_alarm.heartbeat.namespace == "AWS/Logs" && aws_cloudwatch_metric_alarm.heartbeat.dimensions == tomap({ LogGroupName = "psc-organisation-trail" }) && aws_cloudwatch_metric_alarm.heartbeat.treat_missing_data == "breaching" && aws_cloudwatch_metric_alarm.heartbeat.comparison_operator == "LessThanThreshold" && aws_cloudwatch_metric_alarm.heartbeat.threshold == 1 && aws_cloudwatch_metric_alarm.heartbeat.evaluation_periods == 3 && aws_cloudwatch_metric_alarm.heartbeat.datapoints_to_alarm == 3 && aws_cloudwatch_metric_alarm.heartbeat.statistic == "Sum" && aws_cloudwatch_metric_alarm.heartbeat.period == 300
    error_message = "A quarter of an hour without events raises an alarm."
  }
  assert {
    condition     = aws_sns_topic.this.name == "psc-alarms-p1-security" && aws_sns_topic_policy.this.policy == output.rendered.topic_policy
    error_message = "The topic has the reviewed policy."
  }
}

# Before the first cell exists.
run "no_buckets_yet" {
  command = plan
  variables {
    anchor_buckets   = []
    evidence_buckets = []
  }
  assert {
    condition     = [for s in aws_cloudtrail.this.advanced_event_selector : s.name] == ["Every management event", "Changes to the trail's bucket"]
    error_message = "The management events stay."
  }
}

run "test_organisation" {
  command = plan
  variables {
    environment = "dev"
    bucket_name = "psc-dev-trail-eu-north-1-a1b2c3d4"
  }
  assert {
    condition     = aws_cloudtrail.this.tags["psc:env"] == "dev" && length(aws_cloudwatch_metric_alarm.event) == 18
    error_message = "A test organisation gets the same alarms."
  }
}
