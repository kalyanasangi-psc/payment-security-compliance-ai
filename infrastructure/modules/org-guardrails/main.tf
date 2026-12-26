# Organisation rules (SCPs), applied in the management account. So far the one of the CI account
# (ADR-0015 amendment 4). It comes from the reviewed file in policies/scp; this module holds no policy text.
#
# An SCP only denies: AWS's default policy FullAWSAccess must stay attached to the account and to every unit
# above it. Not here: the organisation itself, and the SCP policy type, which must be enabled there first.

data "aws_caller_identity" "current" {}
data "aws_organizations_organization" "current" {}

locals {
  tags = {
    "psc:cell" = "shared"
    "psc:unit" = "org-guardrails"
    "psc:env"  = var.environment
  }

  policy_dir = "${path.module}/../../policies/scp"
  manifest   = jsondecode(file("${local.policy_dir}/manifest.json"))

  # Encoded again, without spaces: AWS counts them against its limit.
  policy = jsonencode(jsondecode(templatefile("${local.policy_dir}/${local.manifest.policies["ci-account"]}", {
    ci_account_id = var.ci_account_id
    # This placeholder stands inside a JSON list: ["${registry_regions}"].
    registry_regions = join("\", \"", sort(var.registry_regions))
  })))
}

resource "aws_organizations_policy" "ci_account" {
  name        = "psc-ci-account"
  description = "Limits who fills and changes the container registry, and who changes the CI roles (ADR-0015)."
  type        = "SERVICE_CONTROL_POLICY"
  content     = local.policy
  tags        = merge(local.tags, { Name = "psc-ci-account" })

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.management_account_id
      error_message = "The provider's credentials belong to another account than the management account."
    }
    precondition {
      condition     = data.aws_organizations_organization.current.master_account_id == var.management_account_id
      error_message = "management_account_id is not the management account of this organisation."
    }
    precondition {
      condition     = contains(data.aws_organizations_organization.current.accounts[*].id, var.ci_account_id)
      error_message = "The CI account is not in this organisation."
    }
    precondition {
      condition     = length(local.policy) <= 10240
      error_message = "The policy is longer than AWS allows."
    }
  }
}

resource "aws_organizations_policy_attachment" "ci_account" {
  policy_id = aws_organizations_policy.ci_account.id
  target_id = var.ci_account_id

  lifecycle {
    prevent_destroy = true
  }
}
