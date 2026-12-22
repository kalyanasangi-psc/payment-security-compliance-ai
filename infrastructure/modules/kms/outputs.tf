output "service_key_arns" {
  description = "Service keys by manifest name, for the modules that encrypt with them."
  value       = { for name, spec in local.specs : name => aws_kms_key.this[name].arn if spec.class == "service" }
}

output "signing_key_arns" {
  description = "Every generation of each signing key. Verifiers need the public keys of all of them."
  value = {
    for name, spec in local.specs : name => { for g in local.generations[name].all : g => aws_kms_key.this["${name}/${g}"].arn } if spec.class == "signing"
  }
}

output "signing_aliases" {
  description = "Alias of the active generation of each signing key."
  value       = { for name, a in aws_kms_alias.signing : name => a.name }
}

output "signing_alias_targets" {
  description = "The key address each signing alias points to, as name/generation."
  value       = local.alias_targets
}

output "rendered_policies" {
  description = "Key policies as sent to AWS. ci-cd/scripts/kms_render_check.py compares them with the reviewed templates. Contains account ids and role names."
  value       = local.policies

  # On an output, so it is checked even when an account would get no key at all.
  precondition {
    condition     = length(local.unowned) == 0
    error_message = "Manifest keys without a key admin in one of the four accounts, or of an unknown class: ${join(", ", local.unowned)}."
  }
  precondition {
    condition     = !anytrue([for p in values(local.policies) : strcontains(p, "$${")])
    error_message = "A key policy still contains a placeholder."
  }
}
