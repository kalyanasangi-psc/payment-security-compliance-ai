# Organisation rules (SCPs), applied in the management account (ADR-0014 amendment 1, ADR-0015 amendment 4).
# They come from the reviewed files in policies/scp and policies/kms; this module holds no policy text.
#
# An SCP only denies: AWS's default policy FullAWSAccess must stay attached to every account and to every unit
# above it. Not here: the organisation itself, its units and accounts, and the SCP policy type, which must be
# enabled there first.

data "aws_caller_identity" "current" {}
data "aws_organizations_organization" "current" {}
data "aws_organizations_organizational_unit_descendant_accounts" "platform" {
  parent_id = var.platform_unit_id
}

locals {
  tags = {
    "psc:cell" = "shared"
    "psc:unit" = "org-guardrails"
    "psc:env"  = var.environment
  }

  policies_dir = "${path.module}/../../policies"
  manifest     = jsondecode(file("${local.policies_dir}/scp/manifest.json"))

  # Encoded again, without spaces: AWS counts them against its limit.
  policies = merge(
    {
      for name in keys(local.manifest.policies) : name => jsonencode(jsondecode(templatefile("${local.policies_dir}/scp/${name}.json", {
        ci_account_id       = var.ci_account_id
        security_account_id = var.security_account_id
        # This placeholder stands inside a JSON list: ["${registry_regions}"].
        registry_regions = join("\", \"", sort(var.registry_regions))
      })))
    },
    # Names the account and its DR region, so every core account has its own.
    {
      for account, region in var.core_accounts : "tenant-keys-${account}" => jsonencode(jsondecode(templatefile("${local.policies_dir}/kms/scp-tenant-key-guard.json", {
        core_account_id = account
        dr_region       = region
      })))
    },
  )

  attachments = merge(
    {
      platform    = { policy = "platform", target = var.platform_unit_id }
      ci-account  = { policy = "ci-account", target = var.ci_account_id }
      log-archive = { policy = "log-archive", target = var.log_archive_account_id }
    },
    { for account in keys(var.core_accounts) : "core-account-${account}" => { policy = "core-account", target = account } },
    { for account in keys(var.core_accounts) : "tenant-keys-${account}" => { policy = "tenant-keys-${account}", target = account } },
  )

  named_accounts = concat([var.ci_account_id, var.log_archive_account_id, var.security_account_id], keys(var.core_accounts), tolist(var.other_accounts))
  unit_accounts  = data.aws_organizations_organizational_unit_descendant_accounts.platform.accounts[*].id
}

resource "aws_organizations_policy" "this" {
  for_each    = local.policies
  name        = "psc-${each.key}"
  description = "Reviewed organisation rule, see infrastructure/policies (ADR-0014)."
  type        = "SERVICE_CONTROL_POLICY"
  content     = each.value
  tags        = merge(local.tags, { Name = "psc-${each.key}" })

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
      # Outside the unit an account would miss the rule for all platform accounts. An unnamed one could be a core
      # account without its own rules.
      condition     = length(setsubtract(local.named_accounts, local.unit_accounts)) == 0 && length(setsubtract(local.unit_accounts, local.named_accounts)) == 0
      error_message = "The accounts named here and those in the platform unit must be the same."
    }
    precondition {
      condition     = length(each.value) <= 10240
      error_message = "The policy is longer than AWS allows."
    }
  }
}

resource "aws_organizations_policy_attachment" "this" {
  for_each  = local.attachments
  policy_id = aws_organizations_policy.this[each.value.policy].id
  target_id = each.value.target

  lifecycle {
    prevent_destroy = true
  }
}
