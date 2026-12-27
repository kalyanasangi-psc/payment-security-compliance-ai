# Where the isolated parser tasks run (ADR-0010 stage 3, amendments 12 and 13): one Fargate task per
# uploaded file, in a network of their own (network.tf). The launcher in the evidence service starts them.
#
# The policies come from the reviewed files in policies/iam and policies/endpoints; this module holds no
# policy text. Not here: the image and its repository (registry), the launcher's pods, flow logs and
# resolver query logs (detection).

data "aws_region" "current" {}
data "aws_caller_identity" "current" {}

locals {
  # pipeline/worker.py accepts a cluster and task definition of this name only.
  name  = "psc-${var.cell}-${var.environment}-parser"
  zones = { a = 0, b = 1, c = 2 }
  tags = {
    "psc:cell" = var.cell
    "psc:unit" = "parser"
    "psc:env"  = var.environment
  }

  registry_account_id = split(".", var.image)[0]

  allowed_names = sort([
    "${var.quarantine_bucket}.s3.${var.region}.amazonaws.com",
    "${var.intermediate_bucket}.s3.${var.region}.amazonaws.com",
    "prod-${var.region}-starport-layer-bucket.s3.${var.region}.amazonaws.com",
    "api.ecr.${var.region}.amazonaws.com",
    "${local.registry_account_id}.dkr.ecr.${var.region}.amazonaws.com",
  ])

  endpoint_dir      = "${path.module}/../../policies/endpoints"
  endpoint_manifest = jsondecode(file("${local.endpoint_dir}/manifest.json"))
  endpoint_policies = {
    for spec in local.endpoint_manifest.endpoints : spec.service => templatefile("${local.endpoint_dir}/${spec.file}", {
      core_account_id     = var.account_id
      intermediate_bucket = var.intermediate_bucket
      quarantine_bucket   = var.quarantine_bucket
      region              = var.region
      registry_account_id = local.registry_account_id
    }) if spec.network == "parser"
  }

  role_dir      = "${path.module}/../../policies/iam"
  role_manifest = jsondecode(file("${local.role_dir}/manifest.json"))
  roles         = { for spec in local.role_manifest.roles : spec.name => spec if startswith(spec.name, "psc-parser-") }
  role_values = {
    core_account_id     = var.account_id
    eks_cluster_arn     = var.eks_cluster_arn
    name                = local.name
    region              = var.region
    registry_account_id = local.registry_account_id
    # Exists after the apply only. Filled in last, so that parser_render_check.py can see all the rest.
    parser_vpc_id = "@parser_vpc_id@"
  }
  trust_policies = { for name, spec in local.roles : name => templatefile("${local.role_dir}/${spec.trust}", local.role_values) }
  permissions    = { for name, spec in local.roles : name => templatefile("${local.role_dir}/${spec.permissions}", local.role_values) }

  # One container. No log configuration on purpose: a task that a hostile file has taken over could write
  # the file's content there, past the DLP stage.
  container = {
    name      = "parser"
    image     = var.image
    essential = true
    cpu       = 1024
    memory    = 8192
    # The program is the container's first process: another one would hold the links in its environment,
    # where the parser child could read them.
    entryPoint             = ["python", "-I", "-m", "psc_evidence.pipeline.parser_task"]
    command                = []
    user                   = "10001:10001"
    privileged             = false
    readonlyRootFilesystem = true
    linuxParameters        = { capabilities = { drop = ["ALL"] }, initProcessEnabled = false }
    ulimits                = [{ name = "nofile", softLimit = 1024, hardLimit = 1024 }]
    mountPoints            = [{ sourceVolume = "work", containerPath = "/work", readOnly = false }]
    environment = [
      { name = "PSC_AWS_REGION", value = var.region },
      { name = "PSC_INTERMEDIATE_BUCKET", value = var.intermediate_bucket },
      { name = "PSC_QUARANTINE_BUCKET", value = var.quarantine_bucket },
      { name = "TMPDIR", value = "/work" },
    ]
  }
}

resource "aws_iam_role" "this" {
  for_each = local.roles

  name                 = each.key
  assume_role_policy   = local.trust_policies[each.key]
  max_session_duration = 3600
  tags                 = merge(local.tags, { Name = each.key })
}

resource "aws_iam_role_policy" "this" {
  for_each = local.roles

  name   = each.key
  role   = aws_iam_role.this[each.key].name
  policy = replace(local.permissions[each.key], "@parser_vpc_id@", aws_vpc.parser.id)
}

# Nothing else may give these roles rights: a policy added by hand is removed with the next apply.
resource "aws_iam_role_policies_exclusive" "this" {
  for_each = local.roles

  role_name    = aws_iam_role.this[each.key].name
  policy_names = [aws_iam_role_policy.this[each.key].name]
}

resource "aws_iam_role_policy_attachments_exclusive" "this" {
  for_each = local.roles

  role_name   = aws_iam_role.this[each.key].name
  policy_arns = []
}

resource "aws_ecs_cluster" "this" {
  name = local.name
  # GuardDuty must not add a container of its own to the parser tasks, should its runtime monitoring be switched on.
  tags = merge(local.tags, { Name = local.name, GuardDutyManaged = "false" })

  setting {
    name  = "containerInsights"
    value = "disabled"
  }
}

resource "aws_ecs_task_definition" "this" {
  family                   = local.name
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 1024
  memory                   = 8192 # the parser child may use 4 GB, this program about 1 GB of output again
  execution_role_arn       = aws_iam_role.this["psc-parser-execution"].arn
  # No task_role_arn: the program has no AWS identity.
  container_definitions = jsonencode([local.container])
  skip_destroy          = true # old revisions stay, so a worker can go back to one
  tags                  = merge(local.tags, { Name = local.name })

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }

  # On the task's own storage, which AWS encrypts and which ends with the task.
  volume {
    name = "work"
  }
}
