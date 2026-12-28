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
  cell              = "cell-1"
  environment       = "dev"
  geography         = "eu"
  region            = "eu-central-1"
  account_id        = "111111111111"
  eks_cluster_arn   = "arn:aws:eks:eu-central-1:111111111111:cluster/psc-cell-1-dev"
  master_secret_arn = "arn:aws:secretsmanager:eu-central-1:111111111111:secret:rds!db-01234567-89ab-cdef-0123-456789abcdef-AbC123"
}

override_resource {
  target = aws_iam_role.this
  values = { arn = "arn:aws:iam::111111111111:role/psc-database-setup" }
}

run "dev" {
  command = apply
  variables {
    environment = "dev"
  }
  assert {
    condition     = [for s in jsondecode(aws_iam_role_policy.this.policy).Statement : [s.Effect, s.Action, s.Resource]] == [["Allow", "secretsmanager:GetSecretValue", "arn:aws:secretsmanager:eu-central-1:111111111111:secret:rds!db-01234567-89ab-cdef-0123-456789abcdef-AbC123"]]
    error_message = "The role reads one password and may do nothing else."
  }
  assert {
    condition     = aws_iam_role.this.name == "psc-database-setup" && aws_iam_role_policy.this.role == "psc-database-setup" && aws_iam_role.this.max_session_duration == 3600
    error_message = "The organisation rules know the role by this name."
  }
  assert {
    condition     = jsondecode(aws_iam_role.this.assume_role_policy).Statement[0].Condition.StringEquals == { "aws:RequestTag/eks-cluster-arn" = "arn:aws:eks:eu-central-1:111111111111:cluster/psc-cell-1-dev", "aws:RequestTag/kubernetes-namespace" = "psc-core", "aws:RequestTag/kubernetes-service-account" = "database-setup" }
    error_message = "Only the job's pods may take the role."
  }
  assert {
    condition     = aws_eks_pod_identity_association.this.cluster_name == "psc-cell-1-dev" && aws_eks_pod_identity_association.this.namespace == "psc-core" && aws_eks_pod_identity_association.this.service_account == "database-setup" && aws_eks_pod_identity_association.this.role_arn == "arn:aws:iam::111111111111:role/psc-database-setup"
    error_message = "The association is for the job's service account."
  }
  assert {
    condition     = aws_iam_role_policies_exclusive.this.policy_names == toset(["psc-database-setup"]) && length(aws_iam_role_policy_attachments_exclusive.this.policy_arns) == 0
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
    environment = "staging"
  }
  assert {
    condition     = [for s in jsondecode(aws_iam_role_policy.this.policy).Statement : [s.Effect, s.Action, s.Resource]] == [["Allow", "secretsmanager:GetSecretValue", "arn:aws:secretsmanager:eu-central-1:111111111111:secret:rds!db-01234567-89ab-cdef-0123-456789abcdef-AbC123"]]
    error_message = "The role reads one password and may do nothing else."
  }
  assert {
    condition     = aws_iam_role.this.name == "psc-database-setup" && aws_iam_role_policy.this.role == "psc-database-setup" && aws_iam_role.this.max_session_duration == 3600
    error_message = "The organisation rules know the role by this name."
  }
  assert {
    condition     = jsondecode(aws_iam_role.this.assume_role_policy).Statement[0].Condition.StringEquals == { "aws:RequestTag/eks-cluster-arn" = "arn:aws:eks:eu-central-1:111111111111:cluster/psc-cell-1-dev", "aws:RequestTag/kubernetes-namespace" = "psc-core", "aws:RequestTag/kubernetes-service-account" = "database-setup" }
    error_message = "Only the job's pods may take the role."
  }
  assert {
    condition     = aws_eks_pod_identity_association.this.cluster_name == "psc-cell-1-dev" && aws_eks_pod_identity_association.this.namespace == "psc-core" && aws_eks_pod_identity_association.this.service_account == "database-setup" && aws_eks_pod_identity_association.this.role_arn == "arn:aws:iam::111111111111:role/psc-database-setup"
    error_message = "The association is for the job's service account."
  }
  assert {
    condition     = aws_iam_role_policies_exclusive.this.policy_names == toset(["psc-database-setup"]) && length(aws_iam_role_policy_attachments_exclusive.this.policy_arns) == 0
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
    environment = "prod"
  }
  assert {
    condition     = [for s in jsondecode(aws_iam_role_policy.this.policy).Statement : [s.Effect, s.Action, s.Resource]] == [["Allow", "secretsmanager:GetSecretValue", "arn:aws:secretsmanager:eu-central-1:111111111111:secret:rds!db-01234567-89ab-cdef-0123-456789abcdef-AbC123"]]
    error_message = "The role reads one password and may do nothing else."
  }
  assert {
    condition     = aws_iam_role.this.name == "psc-database-setup" && aws_iam_role_policy.this.role == "psc-database-setup" && aws_iam_role.this.max_session_duration == 3600
    error_message = "The organisation rules know the role by this name."
  }
  assert {
    condition     = jsondecode(aws_iam_role.this.assume_role_policy).Statement[0].Condition.StringEquals == { "aws:RequestTag/eks-cluster-arn" = "arn:aws:eks:eu-central-1:111111111111:cluster/psc-cell-1-dev", "aws:RequestTag/kubernetes-namespace" = "psc-core", "aws:RequestTag/kubernetes-service-account" = "database-setup" }
    error_message = "Only the job's pods may take the role."
  }
  assert {
    condition     = aws_eks_pod_identity_association.this.cluster_name == "psc-cell-1-dev" && aws_eks_pod_identity_association.this.namespace == "psc-core" && aws_eks_pod_identity_association.this.service_account == "database-setup" && aws_eks_pod_identity_association.this.role_arn == "arn:aws:iam::111111111111:role/psc-database-setup"
    error_message = "The association is for the job's service account."
  }
  assert {
    condition     = aws_iam_role_policies_exclusive.this.policy_names == toset(["psc-database-setup"]) && length(aws_iam_role_policy_attachments_exclusive.this.policy_arns) == 0
    error_message = "No other policy stays on the role."
  }
  assert {
    condition     = aws_iam_role.this.tags["psc:env"] == "prod" && aws_iam_role.this.tags["psc:cell"] == "cell-1"
    error_message = "Everything is tagged."
  }
}
