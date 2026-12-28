# The role of the audit batcher (ADR-0017 amendment 6), in the cell's core account. It is also the batcher's login to
# the business database: AWS lets it connect to the one database whose id is given here. After a restore, giving
# the new id is a step of the restore procedure; until then the batcher cannot connect.
#
# The policies come from the reviewed files in policies/iam; this module holds no policy text. Not here: the
# program's image and manifest, its way to the third region, and the database user psc_audit.

data "aws_region" "current" {}
data "aws_caller_identity" "current" {}

locals {
  name = "psc-audit-batcher"
  tags = {
    "psc:cell" = var.cell
    "psc:unit" = "audit-batcher"
    "psc:env"  = var.environment
  }

  policy_dir = "${path.module}/../../policies/iam"
  values = {
    anchor_bucket        = var.anchor_bucket
    core_account_id      = var.account_id
    database_resource_id = var.database_resource_id
    eks_cluster_arn      = var.eks_cluster_arn
    region               = var.region
  }
  trust       = templatefile("${local.policy_dir}/audit-batcher-trust.json", local.values)
  permissions = templatefile("${local.policy_dir}/audit-batcher.json", local.values)
}

resource "aws_iam_role" "this" {
  name                 = local.name
  assume_role_policy   = local.trust
  max_session_duration = 3600
  tags                 = merge(local.tags, { Name = local.name })

  lifecycle {
    precondition {
      condition     = data.aws_region.current.region == var.region
      error_message = "The provider works in another region than the cell's."
    }
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.account_id
      error_message = "The provider works in another account than account_id."
    }
  }
}

resource "aws_iam_role_policy" "this" {
  name   = local.name
  role   = aws_iam_role.this.name
  policy = local.permissions
}

# Nothing else may give this role rights: a policy added by hand is removed with the next apply.
resource "aws_iam_role_policies_exclusive" "this" {
  role_name    = aws_iam_role.this.name
  policy_names = [aws_iam_role_policy.this.name]
}

resource "aws_iam_role_policy_attachments_exclusive" "this" {
  role_name   = aws_iam_role.this.name
  policy_arns = []
}

# The pods' service account. The trust policy names it as well.
resource "aws_eks_pod_identity_association" "this" {
  cluster_name    = split("/", var.eks_cluster_arn)[1]
  namespace       = "psc-core"
  service_account = "audit-batcher"
  role_arn        = aws_iam_role.this.arn
  tags            = merge(local.tags, { Name = local.name })
}
