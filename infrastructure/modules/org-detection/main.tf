# The administrator of GuardDuty and Security Hub, Security Hub's plan and the refusal of AI training for the whole
# organisation, applied once in the management account, before modules/guardduty and modules/security-hub
# (ADR-0013 amendments 3 and 4).
#
# Regions and policy come from the reviewed files in policies/detection. Done by hand first: trusted access for
# GuardDuty and Security Hub, and the policy types for AI services and Security Hub.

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
  hub_title     = "psc-security-hub-plan"
  hub_plan = jsonencode(jsondecode(templatefile("${local.policies_dir}/security-hub-plan.json", {
    regions = join("\",\"", sort(var.security_hub_regions))
  })))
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

# Security Hub's own administrator follows from this one. Named in the home region; central configuration, made by
# modules/security-hub, names it in the others.
resource "aws_securityhub_organization_admin_account" "this" {
  region           = var.home_region
  admin_account_id = var.security_account_id
  depends_on       = [aws_organizations_policy_attachment.ai_opt_out]

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = contains(data.aws_organizations_organization.current.aws_service_access_principals, "securityhub.amazonaws.com")
      error_message = "The organisation has not given Security Hub trusted access."
    }
  }
}

# The plan without charge, named for every region: AWS takes the paid one where a policy names none.
resource "aws_organizations_policy" "security_hub" {
  name        = local.hub_title
  description = "Security Hub in the regions we use, without the paid plan (ADR-0013 amendment 4)."
  type        = "SECURITYHUB_POLICY"
  content     = local.hub_plan
  tags        = merge(local.tags, { Name = local.hub_title })
  depends_on  = [aws_securityhub_organization_admin_account.this]

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = contains(data.aws_organizations_organization.current.enabled_policy_types, "SECURITYHUB_POLICY")
      error_message = "The policy type for Security Hub is not enabled in the organisation."
    }
  }
}

resource "aws_organizations_policy_attachment" "security_hub" {
  policy_id = aws_organizations_policy.security_hub.id
  target_id = data.aws_organizations_organization.current.roots[0].id

  lifecycle {
    prevent_destroy = true
  }
}
