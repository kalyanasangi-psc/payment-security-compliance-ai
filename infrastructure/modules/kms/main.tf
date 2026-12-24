# KMS keys that IaC owns, for one cell or for one shared account (cell = "shared", D-23): service and signing keys (ADR-0030, SECURITY_ARCHITECTURE §3).
#
# Which keys exist, who may use them and every policy come from the reviewed files in policies/kms. This
# module holds no policy text. Tenant keys are never created here: the runtime provisioner does that.
#
# Apply it as psc-key-admin in the account that owns the keys. The policies let no other role manage
# them, so another role would be refused by AWS's lockout check, which stays on.
#
# Fixed when a key is created: its algorithm, and in practice its tags and description, which the policies
# let nobody change. A signing key with another algorithm needs a new name in the manifest.

data "aws_region" "current" {}
data "aws_caller_identity" "current" {}

locals {
  tags = {
    "psc:cell" = var.cell
    "psc:unit" = "kms"
    "psc:env"  = var.environment
  }

  policy_dir = "${path.module}/../../policies/kms"
  manifest   = jsondecode(file("${local.policy_dir}/manifest.json"))

  # The account that owns a key is the one whose key admin the manifest names.
  owners = {
    for spec in local.manifest.keys : spec.name => one(distinct(flatten([
      for g in spec.grants : regexall("^arn:aws:iam::[$]{([a-z_]+)_account_id}:role/psc-key-admin$", g.principal)
    ])))
    if spec.class != "tenant"
  }
  specs = { for spec in local.manifest.keys : spec.name => spec if spec.class != "tenant" && try(local.owners[spec.name], null) == var.account }

  # Deployment variables of the templates. Manifest variables may contain them, so they are filled first.
  deployment = merge({ for k, id in var.account_ids : "${k}_account_id" => id }, { region = var.region })
  policies = {
    for name, spec in local.specs : name => templatefile("${local.policy_dir}/${spec.file}", merge(local.deployment, {
      for k, v in try(spec.vars, {}) : k => replace(replace(replace(replace(replace(v,
        "$${core_account_id}", var.account_ids.core),
        "$${testing_account_id}", var.account_ids.testing),
        "$${ci_account_id}", var.account_ids.ci),
        "$${pack_signing_account_id}", var.account_ids.pack_signing),
      "$${region}", var.region)
    }))
  }

  # The KMS key type that belongs to each signing algorithm the manifest may name.
  key_specs = { ECDSA_SHA_256 = "ECC_NIST_P256" }

  generations = {
    for name, spec in local.specs : name => spec.class == "signing" ? try(var.signing_key_generations[name], { all = toset(["1"]), published = toset(["1"]), active = "1", disabled = toset([]) }) : null
  }
  keys = merge(
    { for name, spec in local.specs : name => { name = name, class = spec.class, spec = "SYMMETRIC_DEFAULT", description = name, enabled = !contains(var.disabled_service_keys, name) } if spec.class == "service" },
    merge([
      for name, spec in local.specs : {
        for g in local.generations[name].all : "${name}/${g}" => {
          name        = name
          class       = spec.class
          spec        = try(local.key_specs[spec.vars.signing_algorithm], null)
          description = "${name}, generation ${g}"
          enabled     = !contains(local.generations[name].disabled, g)
        }
      } if spec.class == "signing"
    ]...)
  )

  # The key each signing alias points to, by its address in aws_kms_key.this.
  alias_targets = { for name, spec in local.specs : name => "${name}/${local.generations[name].active}" if spec.class == "signing" }

  # Entries of the manifest that no account would create, or that this module cannot handle.
  unowned = [
    for spec in local.manifest.keys : spec.name
    if spec.class != "tenant" && !(contains(["service", "signing"], spec.class) && contains(keys(var.account_ids), coalesce(try(local.owners[spec.name], null), "none")))
  ]
}

resource "aws_kms_key" "this" {
  for_each = local.keys

  description                        = "${var.cell} ${each.value.description}"
  is_enabled                         = each.value.enabled
  key_usage                          = each.value.class == "signing" ? "SIGN_VERIFY" : "ENCRYPT_DECRYPT"
  customer_master_key_spec           = each.value.spec
  policy                             = local.policies[each.value.name]
  enable_key_rotation                = each.value.class == "service"
  rotation_period_in_days            = each.value.class == "service" ? 365 : null
  deletion_window_in_days            = 30
  multi_region                       = false
  bypass_policy_lockout_safety_check = false
  tags                               = merge(local.tags, { Name = "${var.cell}-${replace(each.key, "/", "-")}", "psc:key-class" = each.value.class })

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = data.aws_region.current.region == var.region
      error_message = "The provider is configured for another region than the cell's."
    }
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.account_ids[var.account]
      error_message = "The provider's credentials belong to another account than the keys."
    }
    precondition {
      condition     = each.value.spec != null
      error_message = "The manifest names a signing algorithm this module has no key type for."
    }
    precondition {
      condition     = alltrue([for name in var.disabled_service_keys : try(local.specs[name].class, "") == "service"])
      error_message = "disabled_service_keys names a key that is not a service key of this account."
    }
    precondition {
      condition     = alltrue([for name in keys(var.signing_key_generations) : try(local.specs[name].class, "") == "signing"])
      error_message = "signing_key_generations names a key that is not a signing key of this account."
    }
  }
}

# Signers use the alias, so rotation moves it without a deployment (ADR-0030 §3). Service keys have
# none: resources refer to them by ARN, and their policies let nobody create one.
resource "aws_kms_alias" "signing" {
  for_each = local.alias_targets

  name          = "alias/psc/${var.cell}/${each.key}"
  target_key_id = aws_kms_key.this[each.value].key_id
}
