# GuardDuty's administrator and the refusal of AI training for the whole organisation, applied once in the
# management account, before modules/guardduty (ADR-0013 amendment 3).
#
# Regions and policy come from the reviewed files in policies/detection. Done by hand first: trusted access for
# GuardDuty, and the policy type for AI services.

data "aws_caller_identity" "current" {}
data "aws_organizations_organization" "current" {}

locals {
  tags = {
    "psc:cell" = "shared"
    "psc:unit" = "org-detection"
    "psc:env"  = var.environment
  }

  policies_dir  = "${path.module}/../../policies/detection"
  regions       = toset(concat(jsondecode(file("${local.policies_dir}/guardduty.json")).regions, var.optin_regions))
  opt_out       = jsonencode(jsondecode(file("${local.policies_dir}/ai-opt-out.json")))
  opt_out_title = "psc-ai-opt-out"
}

# AWS may use what its AI services see to improve them, unless the organisation objects. GuardDuty is one of them.
resource "aws_organizations_policy" "ai_opt_out" {
  name        = local.opt_out_title
  description = "No AI service of AWS may keep or use our data to improve itself (ADR-0013 amendment 3)."
  type        = "AISERVICES_OPT_OUT_POLICY"
  content     = local.opt_out
  tags        = merge(local.tags, { Name = local.opt_out_title })

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.management_account_id
      error_message = "The provider's credentials belong to another account than the management account."
    }
    precondition {
      condition     = data.aws_organizations_organization.current.master_account_id == var.management_account_id && data.aws_organizations_organization.current.id == var.organization_id
      error_message = "management_account_id or organization_id is not that of this organisation."
    }
    precondition {
      condition     = contains(data.aws_organizations_organization.current.accounts[*].id, var.security_account_id)
      error_message = "security_account_id is not an account of this organisation."
    }
    precondition {
      condition     = contains(data.aws_organizations_organization.current.aws_service_access_principals, "guardduty.amazonaws.com")
      error_message = "The organisation has not given GuardDuty trusted access."
    }
    precondition {
      condition     = contains(data.aws_organizations_organization.current.enabled_policy_types, "AISERVICES_OPT_OUT_POLICY")
      error_message = "The policy type for AI services is not enabled in the organisation."
    }
  }
}

resource "aws_organizations_policy_attachment" "ai_opt_out" {
  policy_id = aws_organizations_policy.ai_opt_out.id
  target_id = data.aws_organizations_organization.current.roots[0].id

  lifecycle {
    prevent_destroy = true
  }
}

# First the refusal, then GuardDuty. The administrator must be the same account in every region.
resource "aws_guardduty_organization_admin_account" "this" {
  for_each         = local.regions
  region           = each.key
  admin_account_id = var.security_account_id
  depends_on       = [aws_organizations_policy_attachment.ai_opt_out]

  lifecycle {
    prevent_destroy = true
  }
}
