# The container registry (ADR-0015 amendment 3): private ECR repositories in the CI account, for all cells and
# environments. Applied once per region: in the home region, which takes the pushes, and in every region that
# runs a cell or is a cell's DR region, which gets copies from AWS's replication only.
#
# The repository policies come from the reviewed files in policies/ecr; this module holds no policy text. Not
# here: the CI roles that push and sign, the signing key (modules/kms), and the check of signatures, which
# neither ECR nor Fargate makes.

data "aws_region" "current" {}
data "aws_caller_identity" "current" {}

locals {
  tags = {
    "psc:cell" = "shared"
    "psc:unit" = "registry"
    "psc:env"  = var.environment
  }

  policy_dir = "${path.module}/../../policies/ecr"
  manifest   = jsondecode(file("${local.policy_dir}/manifest.json"))
  # Repository name to the role that pulls it.
  repositories = local.manifest.repositories
  kind         = { true = "home", false = "copy" }[tostring(var.region == var.home_region)]
  copies       = { home = var.copy_regions, copy = [] }[local.kind]
  accounts     = sort(var.core_account_ids)

  policies = {
    for name, puller in local.repositories : name => jsonencode(jsondecode(templatefile("${local.policy_dir}/${local.manifest.policies[local.kind]}", {
      ci_account_id = var.account_id
      # These placeholders stand inside JSON lists: ["${puller_role_arns}"].
      core_account_roots = join("\", \"", [for id in local.accounts : "arn:aws:iam::${id}:root"])
      puller_role_arns   = join("\", \"", [for id in local.accounts : "arn:aws:iam::${id}:role/${puller}"])
    })))
  }
}

resource "aws_ecr_repository" "this" {
  for_each = local.repositories

  name = each.key
  # A tag never moves. A second signature in cosign's older format would need that; verifiers accept the
  # public keys of all generations instead.
  image_tag_mutability = "IMMUTABLE"
  force_delete         = false
  # Images hold no secrets, and a key of ours would need a grant for every account that pulls.
  encryption_configuration {
    encryption_type = "AES256"
  }
  tags = merge(local.tags, { Name = each.key })

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = data.aws_region.current.region == var.region
      error_message = "The provider is configured for another region than the one given."
    }
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.account_id
      error_message = "The provider's credentials belong to another account than the CI account."
    }
  }
}

# No lifecycle policy: ECR does not know which image is running, or is needed for a rollback.
resource "aws_ecr_repository_policy" "this" {
  for_each = local.repositories

  repository = aws_ecr_repository.this[each.key].name
  policy     = local.policies[each.key]
}

# One configuration per account and region, owned here.
resource "aws_ecr_registry_scanning_configuration" "this" {
  scan_type = "BASIC"
  rule {
    scan_frequency = "SCAN_ON_PUSH"
    repository_filter {
      filter      = "*"
      filter_type = "WILDCARD"
    }
  }
}

# One configuration per account and region, owned here. The copy regions are applied first: AWS creates a
# missing repository itself, without our policy and with tags that can move. For the same reason the
# filter names our repositories instead of a common beginning. It still matches longer names, so nobody may
# create a repository whose name starts with one of ours.
resource "aws_ecr_replication_configuration" "this" {
  for_each   = { for region in [var.region] : region => region if length(local.copies) > 0 }
  depends_on = [aws_ecr_repository_policy.this]

  replication_configuration {
    rule {
      dynamic "destination" {
        for_each = local.copies
        content {
          region      = destination.value
          registry_id = var.account_id
        }
      }
      dynamic "repository_filter" {
        for_each = local.repositories
        content {
          filter      = repository_filter.key
          filter_type = "PREFIX_MATCH"
        }
      }
    }
  }
}
