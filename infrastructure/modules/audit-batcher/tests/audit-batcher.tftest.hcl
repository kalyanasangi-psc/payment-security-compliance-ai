# What the module makes of its inputs. Mocked provider, synthetic values.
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
  cell                 = "cell-1"
  environment          = "dev"
  geography            = "eu"
  region               = "eu-central-1"
  account_id           = "111111111111"
  eks_cluster_arn      = "arn:aws:eks:eu-central-1:111111111111:cluster/psc-cell-1-dev"
  database_resource_id = "db-ABCDEFGHIJKL01234"
  anchor_bucket        = "psc-cell-1-dev-audit-anchors-eu-north-1-a1b2c3d4"
}

override_resource {
  target = aws_iam_role.this
  values = { arn = "arn:aws:iam::111111111111:role/psc-audit-batcher" }
}

run "dev" {
  command = apply
  variables {
    environment   = "dev"
    anchor_bucket = "psc-cell-1-dev-audit-anchors-eu-north-1-a1b2c3d4"
  }
  assert {
    condition     = { for s in jsondecode(aws_iam_role_policy.this.policy).Statement : s.Action => s.Resource }["rds-db:connect"] == "arn:aws:rds-db:eu-central-1:111111111111:dbuser:db-ABCDEFGHIJKL01234/psc_audit"
    error_message = "The role logs in to one database, as one user."
  }
  assert {
    condition     = { for s in jsondecode(aws_iam_role_policy.this.policy).Statement : s.Action => s.Resource if startswith(s.Action, "s3:") } == { "s3:PutObject" = "arn:aws:s3:::psc-cell-1-dev-audit-anchors-eu-north-1-a1b2c3d4/chains/*", "s3:GetObject" = "arn:aws:s3:::psc-cell-1-dev-audit-anchors-eu-north-1-a1b2c3d4/*", "s3:ListBucket" = "arn:aws:s3:::psc-cell-1-dev-audit-anchors-eu-north-1-a1b2c3d4" }
    error_message = "It writes anchors only, in this cell's bucket."
  }
  assert {
    condition     = aws_iam_role.this.name == "psc-audit-batcher" && aws_iam_role_policy.this.role == "psc-audit-batcher" && aws_iam_role.this.max_session_duration == 3600
    error_message = "The bucket policy and the organisation rules know the role by this name."
  }
  assert {
    condition     = jsondecode(aws_iam_role.this.assume_role_policy).Statement[0].Condition.StringEquals == { "aws:RequestTag/eks-cluster-arn" = "arn:aws:eks:eu-central-1:111111111111:cluster/psc-cell-1-dev", "aws:RequestTag/kubernetes-namespace" = "psc-core", "aws:RequestTag/kubernetes-service-account" = "audit-batcher" }
    error_message = "Only the batcher's pods may take the role."
  }
  assert {
    condition     = aws_eks_pod_identity_association.this.cluster_name == "psc-cell-1-dev" && aws_eks_pod_identity_association.this.namespace == "psc-core" && aws_eks_pod_identity_association.this.service_account == "audit-batcher" && aws_eks_pod_identity_association.this.role_arn == "arn:aws:iam::111111111111:role/psc-audit-batcher"
    error_message = "The association is for the batcher's service account."
  }
  assert {
    condition     = aws_iam_role_policies_exclusive.this.policy_names == toset(["psc-audit-batcher"]) && length(aws_iam_role_policy_attachments_exclusive.this.policy_arns) == 0
    error_message = "No other policy stays on the role."
  }
  assert {
    condition     = aws_iam_role.this.tags["psc:env"] == "dev" && aws_iam_role.this.tags["psc:cell"] == "cell-1"
    error_message = "Everything is tagged."
  }
}

run "staging" {
  command = apply
  variables {
    environment   = "staging"
    anchor_bucket = "psc-cell-1-staging-audit-anchors-eu-north-1-a1b2c3d4"
  }
  assert {
    condition     = { for s in jsondecode(aws_iam_role_policy.this.policy).Statement : s.Action => s.Resource }["rds-db:connect"] == "arn:aws:rds-db:eu-central-1:111111111111:dbuser:db-ABCDEFGHIJKL01234/psc_audit"
    error_message = "The role logs in to one database, as one user."
  }
  assert {
    condition     = { for s in jsondecode(aws_iam_role_policy.this.policy).Statement : s.Action => s.Resource if startswith(s.Action, "s3:") } == { "s3:PutObject" = "arn:aws:s3:::psc-cell-1-staging-audit-anchors-eu-north-1-a1b2c3d4/chains/*", "s3:GetObject" = "arn:aws:s3:::psc-cell-1-staging-audit-anchors-eu-north-1-a1b2c3d4/*", "s3:ListBucket" = "arn:aws:s3:::psc-cell-1-staging-audit-anchors-eu-north-1-a1b2c3d4" }
    error_message = "It writes anchors only, in this cell's bucket."
  }
  assert {
    condition     = aws_iam_role.this.name == "psc-audit-batcher" && aws_iam_role_policy.this.role == "psc-audit-batcher" && aws_iam_role.this.max_session_duration == 3600
    error_message = "The bucket policy and the organisation rules know the role by this name."
  }
  assert {
    condition     = jsondecode(aws_iam_role.this.assume_role_policy).Statement[0].Condition.StringEquals == { "aws:RequestTag/eks-cluster-arn" = "arn:aws:eks:eu-central-1:111111111111:cluster/psc-cell-1-dev", "aws:RequestTag/kubernetes-namespace" = "psc-core", "aws:RequestTag/kubernetes-service-account" = "audit-batcher" }
    error_message = "Only the batcher's pods may take the role."
  }
  assert {
    condition     = aws_eks_pod_identity_association.this.cluster_name == "psc-cell-1-dev" && aws_eks_pod_identity_association.this.namespace == "psc-core" && aws_eks_pod_identity_association.this.service_account == "audit-batcher" && aws_eks_pod_identity_association.this.role_arn == "arn:aws:iam::111111111111:role/psc-audit-batcher"
    error_message = "The association is for the batcher's service account."
  }
  assert {
    condition     = aws_iam_role_policies_exclusive.this.policy_names == toset(["psc-audit-batcher"]) && length(aws_iam_role_policy_attachments_exclusive.this.policy_arns) == 0
    error_message = "No other policy stays on the role."
  }
  assert {
    condition     = aws_iam_role.this.tags["psc:env"] == "staging" && aws_iam_role.this.tags["psc:cell"] == "cell-1"
    error_message = "Everything is tagged."
  }
}

run "prod" {
  command = apply
  variables {
    environment   = "prod"
    anchor_bucket = "psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4"
  }
  assert {
    condition     = { for s in jsondecode(aws_iam_role_policy.this.policy).Statement : s.Action => s.Resource }["rds-db:connect"] == "arn:aws:rds-db:eu-central-1:111111111111:dbuser:db-ABCDEFGHIJKL01234/psc_audit"
    error_message = "The role logs in to one database, as one user."
  }
  assert {
    condition     = { for s in jsondecode(aws_iam_role_policy.this.policy).Statement : s.Action => s.Resource if startswith(s.Action, "s3:") } == { "s3:PutObject" = "arn:aws:s3:::psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4/chains/*", "s3:GetObject" = "arn:aws:s3:::psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4/*", "s3:ListBucket" = "arn:aws:s3:::psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4" }
    error_message = "It writes anchors only, in this cell's bucket."
  }
  assert {
    condition     = aws_iam_role.this.name == "psc-audit-batcher" && aws_iam_role_policy.this.role == "psc-audit-batcher" && aws_iam_role.this.max_session_duration == 3600
    error_message = "The bucket policy and the organisation rules know the role by this name."
  }
  assert {
    condition     = jsondecode(aws_iam_role.this.assume_role_policy).Statement[0].Condition.StringEquals == { "aws:RequestTag/eks-cluster-arn" = "arn:aws:eks:eu-central-1:111111111111:cluster/psc-cell-1-dev", "aws:RequestTag/kubernetes-namespace" = "psc-core", "aws:RequestTag/kubernetes-service-account" = "audit-batcher" }
    error_message = "Only the batcher's pods may take the role."
  }
  assert {
    condition     = aws_eks_pod_identity_association.this.cluster_name == "psc-cell-1-dev" && aws_eks_pod_identity_association.this.namespace == "psc-core" && aws_eks_pod_identity_association.this.service_account == "audit-batcher" && aws_eks_pod_identity_association.this.role_arn == "arn:aws:iam::111111111111:role/psc-audit-batcher"
    error_message = "The association is for the batcher's service account."
  }
  assert {
    condition     = aws_iam_role_policies_exclusive.this.policy_names == toset(["psc-audit-batcher"]) && length(aws_iam_role_policy_attachments_exclusive.this.policy_arns) == 0
    error_message = "No other policy stays on the role."
  }
  assert {
    condition     = aws_iam_role.this.tags["psc:env"] == "prod" && aws_iam_role.this.tags["psc:cell"] == "cell-1"
    error_message = "Everything is tagged."
  }
}
