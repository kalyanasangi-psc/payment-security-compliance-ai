# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

override_data {
  target = data.aws_region.current
  values = { region = "eu-central-1" }
}
override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "111111111111" }
}

variables {
  cell              = "cell-1"
  environment       = "dev"
  geography         = "eu"
  region            = "eu-central-1"
  account_id        = "111111111111"
  quarantine_bucket = "psc-cell-1-dev-quarantine-eu-central-1-a1b2c3d4"
  sqs_endpoint_ids  = ["vpce-0123456789abcdef0"]
}

# Plans only: the queues carry prevent_destroy, which a test's clean-up would run into.
run "queues" {
  command = plan
  assert {
    condition     = { for k, q in aws_sqs_queue.this : k => q.name } == { for k in ["scan", "parse", "dlp", "scan-dead", "parse-dead", "dlp-dead"] : k => "psc-cell-1-dev-ingest-${k}" }
    error_message = "Three stage queues, each with a dead-letter queue."
  }
  assert {
    condition     = alltrue([for q in aws_sqs_queue.this : q.sqs_managed_sse_enabled && !coalesce(q.fifo_queue, false) && q.tags["psc:cell"] == "cell-1" && q.tags["psc:unit"] == "sqs" && q.tags["psc:env"] == "dev"])
    error_message = "Every queue is an encrypted standard queue with the psc tags."
  }
  assert {
    condition     = { for k, q in aws_sqs_queue.this : k => q.message_retention_seconds } == { scan = 345600, parse = 345600, dlp = 345600, scan-dead = 1209600, parse-dead = 1209600, dlp-dead = 1209600 }
    error_message = "Messages stay four days, dead letters fourteen."
  }
  assert {
    condition     = { for k in ["scan", "parse", "dlp"] : k => aws_sqs_queue.this[k].visibility_timeout_seconds } == { scan = 300, parse = 900, dlp = 300 }
    error_message = "A received message is hidden for 5 minutes, or 15 at the parse stage."
  }
  assert {
    condition     = alltrue([for k, p in aws_sqs_queue.this : jsondecode(p.policy) == jsondecode(output.rendered_policies[k]) && alltrue([for s in jsondecode(p.policy).Statement : s.Resource == "arn:aws:sqs:eu-central-1:111111111111:psc-cell-1-dev-ingest-${k}"])])
    error_message = "Each queue must carry its own rendered policy."
  }
  assert {
    condition     = { for k, r in aws_sqs_queue_redrive_policy.this : k => jsondecode(r.redrive_policy) } == { for k in ["scan", "parse", "dlp"] : k => { deadLetterTargetArn = "arn:aws:sqs:eu-central-1:111111111111:psc-cell-1-dev-ingest-${k}-dead", maxReceiveCount = 3 } }
    error_message = "Three failed deliveries move a message to the dead-letter queue of its own stage."
  }
  assert {
    condition     = { for k, r in aws_sqs_queue_redrive_allow_policy.dead : k => jsondecode(r.redrive_allow_policy) } == { for k in ["scan", "parse", "dlp"] : k => { redrivePermission = "byQueue", sourceQueueArns = ["arn:aws:sqs:eu-central-1:111111111111:psc-cell-1-dev-ingest-${k}"] } }
    error_message = "A dead-letter queue accepts only its own stage's queue."
  }
  assert {
    condition     = toset(keys(aws_sqs_queue_redrive_allow_policy.stage)) == toset(["scan", "parse", "dlp"]) && alltrue([for r in aws_sqs_queue_redrive_allow_policy.stage : jsondecode(r.redrive_allow_policy).redrivePermission == "denyAll"])
    error_message = "A stage queue may not serve as a dead-letter queue."
  }
  assert {
    condition     = aws_s3_bucket_notification.quarantine.bucket == var.quarantine_bucket && length(aws_s3_bucket_notification.quarantine.queue) == 1 && aws_s3_bucket_notification.quarantine.queue[0].queue_arn == "arn:aws:sqs:eu-central-1:111111111111:psc-cell-1-dev-ingest-scan" && toset(aws_s3_bucket_notification.quarantine.queue[0].events) == toset(["s3:ObjectCreated:*"])
    error_message = "New quarantine objects, and nothing else, are announced to the scan queue."
  }
}

# Each setting must reach its own queue.
run "wiring" {
  command = plan
  assert {
    condition     = alltrue([for k in ["scan", "parse", "dlp"] : aws_sqs_queue_redrive_policy.this[k].queue_url == "https://sqs.eu-central-1.amazonaws.com/111111111111/psc-cell-1-dev-ingest-${k}" && aws_sqs_queue_redrive_allow_policy.dead[k].queue_url == "https://sqs.eu-central-1.amazonaws.com/111111111111/psc-cell-1-dev-ingest-${k}-dead" && aws_sqs_queue_redrive_allow_policy.stage[k].queue_url == "https://sqs.eu-central-1.amazonaws.com/111111111111/psc-cell-1-dev-ingest-${k}"])
    error_message = "Each redrive setting belongs on its own queue."
  }
}

run "two_endpoints" {
  command = plan
  variables {
    sqs_endpoint_ids = ["vpce-0123456789abcdef0", "vpce-0aaaaaaaaaaaaaaaa"]
  }
  assert {
    condition     = alltrue([for p in output.rendered_policies : toset(one([for s in jsondecode(p).Statement : s.Condition.StringNotEquals["aws:SourceVpce"] if s.Sid == "OutsideTheCellsEndpoints"])) == toset(["vpce-0123456789abcdef0", "vpce-0aaaaaaaaaaaaaaaa"])])
    error_message = "Every listed endpoint is admitted, and no other."
  }
}
