# The queues between the stages of the evidence pipeline (ADR-0010 amendment 8): scan, parse and dlp, each
# with a dead-letter queue. Standard queues, because S3 cannot send its events to a FIFO queue and one
# file of a tenant must not hold back the next.
#
# The queue policies come from the reviewed files in policies/sqs; this module holds no policy text. Not
# here: domain events (ADR-0002), which have no consumer yet, and the testing account's job queue.

data "aws_region" "current" {}
data "aws_caller_identity" "current" {}

locals {
  tags = {
    "psc:cell" = var.cell
    "psc:unit" = "sqs"
    "psc:env"  = var.environment
  }

  # Seconds a received message stays hidden. The stage extends it while it works, so a short time only
  # means that a crashed stage's message comes back sooner.
  stages = {
    scan  = { visibility = 300 }
    parse = { visibility = 900 }
    dlp   = { visibility = 300 }
  }

  policy_dir = "${path.module}/../../policies/sqs"
  manifest   = jsondecode(file("${local.policy_dir}/manifest.json"))
  names      = { for spec in local.manifest.queues : spec.name => "psc-${var.cell}-${var.environment}-ingest-${spec.name}" }
  arns       = { for name, queue in local.names : name => "arn:aws:sqs:${var.region}:${var.account_id}:${queue}" }

  # Known before the queues exist, so the tests can check which queue each setting reaches.
  urls = { for name, queue in local.names : name => "https://sqs.${var.region}.amazonaws.com/${var.account_id}/${queue}" }

  policies = {
    # Encoded again without line breaks: AWS limits a queue policy to 8,192 bytes.
    for spec in local.manifest.queues : spec.name => jsonencode(jsondecode(templatefile("${local.policy_dir}/${spec.file}", {
      queue             = local.names[spec.name]
      core_account_id   = var.account_id
      region            = var.region
      quarantine_bucket = var.quarantine_bucket
      # The placeholder stands inside a JSON list: ["${sqs_endpoint_ids}"].
      sqs_endpoint_ids = join("\", \"", sort(var.sqs_endpoint_ids))
    })))
  }
}

resource "aws_sqs_queue" "this" {
  for_each = local.names

  name = each.value
  # Dead letters stay as long as SQS allows. SQS counts from the first time a message was sent.
  message_retention_seconds  = endswith(each.key, "-dead") ? 1209600 : 345600
  visibility_timeout_seconds = local.stages[trimsuffix(each.key, "-dead")].visibility
  receive_wait_time_seconds  = 20
  # Messages hold no file content, so SQS's own keys are enough. S3's events do hold the uploader's address.
  sqs_managed_sse_enabled = true
  # Set here and not by a resource of its own, so that the queue never exists without its policy.
  policy = local.policies[each.key]
  tags   = merge(local.tags, { Name = each.value })

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = data.aws_region.current.region == var.region
      error_message = "The provider is configured for another region than the cell's."
    }
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.account_id
      error_message = "The provider's credentials belong to another account than the cell's."
    }
  }
}

# After three deliveries without success a message goes to the stage's dead-letter queue.
resource "aws_sqs_queue_redrive_policy" "this" {
  for_each   = local.stages
  depends_on = [aws_sqs_queue.this, aws_sqs_queue_redrive_allow_policy.dead]

  queue_url = local.urls[each.key]
  redrive_policy = jsonencode({
    deadLetterTargetArn = local.arns["${each.key}-dead"]
    maxReceiveCount     = 3
  })
}

resource "aws_sqs_queue_redrive_allow_policy" "dead" {
  for_each   = local.stages
  depends_on = [aws_sqs_queue.this]

  queue_url = local.urls["${each.key}-dead"]
  redrive_allow_policy = jsonencode({
    redrivePermission = "byQueue"
    sourceQueueArns   = [local.arns[each.key]]
  })
}

# The stage queues are nobody's dead-letter queue.
resource "aws_sqs_queue_redrive_allow_policy" "stage" {
  for_each   = local.stages
  depends_on = [aws_sqs_queue.this]

  queue_url            = local.urls[each.key]
  redrive_allow_policy = jsonencode({ redrivePermission = "denyAll" })
}

# A bucket has one notification configuration, and this resource owns all of it. It comes last, when a
# message that keeps failing already has somewhere to go.
resource "aws_s3_bucket_notification" "quarantine" {
  bucket     = var.quarantine_bucket
  depends_on = [aws_sqs_queue.this, aws_sqs_queue_redrive_policy.this]

  queue {
    id        = "uploads"
    queue_arn = local.arns["scan"]
    events    = ["s3:ObjectCreated:*"]
  }
}
