# Mocked provider: no credentials and no AWS call. Synthetic values only.
mock_provider "aws" {}

override_data {
  target = data.aws_region.current
  values = { region = "eu-central-1" }
}
override_data {
  target = data.aws_caller_identity.current
  values = { account_id = "333333333333" }
}

variables {
  environment      = "dev"
  region           = "eu-central-1"
  home_region      = "eu-central-1"
  copy_regions     = ["eu-west-1", "us-east-1"]
  account_id       = "333333333333"
  core_account_ids = ["111111111111", "222222222222"]
}

# Plans only: the repositories carry prevent_destroy, which a test's clean-up would run into.
run "home" {
  command = plan
  assert {
    condition     = keys(aws_ecr_repository.this) == ["psc-parser"]
    error_message = "Only the reviewed repositories exist."
  }
  assert {
    condition     = alltrue([for k, r in aws_ecr_repository.this : r.name == k && r.image_tag_mutability == "IMMUTABLE" && length(r.image_tag_mutability_exclusion_filter) == 0 && !r.force_delete && r.encryption_configuration[0].encryption_type == "AES256"])
    error_message = "Tags never move, and a repository with images cannot be deleted."
  }
  assert {
    condition     = alltrue([for r in aws_ecr_repository.this : r.tags["psc:cell"] == "shared" && r.tags["psc:unit"] == "registry" && r.tags["psc:env"] == "dev"])
    error_message = "Every repository carries the psc tags."
  }
  assert {
    condition     = keys(aws_ecr_repository_policy.this) == ["psc-parser"] && alltrue([for k, p in aws_ecr_repository_policy.this : p.repository == k && jsondecode(p.policy) == jsondecode(output.rendered_policies[k])])
    error_message = "Each repository must carry its own rendered policy."
  }
  assert {
    condition     = toset([for s in jsondecode(output.rendered_policies["psc-parser"]).Statement : s.Sid]) == toset(["Pullers", "Writers", "PushingByOthers", "Importing", "AdministrationByOthers"])
    error_message = "The home region has the policy that lets CI push."
  }
  assert {
    condition     = one([for s in jsondecode(output.rendered_policies["psc-parser"]).Statement : s.Condition.ArnEquals["aws:PrincipalArn"] if s.Sid == "Pullers"]) == ["arn:aws:iam::111111111111:role/psc-parser-execution", "arn:aws:iam::222222222222:role/psc-parser-execution"]
    error_message = "The parser's execution role of every core account may pull, and no other."
  }
  assert {
    condition     = aws_ecr_registry_scanning_configuration.this.scan_type == "BASIC" && one(aws_ecr_registry_scanning_configuration.this.rule).scan_frequency == "SCAN_ON_PUSH" && one(one(aws_ecr_registry_scanning_configuration.this.rule).repository_filter).filter == "*"
    error_message = "Every pushed image is scanned."
  }
  assert {
    condition     = length(aws_ecr_replication_configuration.this) == 1 && length(aws_ecr_replication_configuration.this["eu-central-1"].replication_configuration[0].rule) == 1 && toset([for d in aws_ecr_replication_configuration.this["eu-central-1"].replication_configuration[0].rule[0].destination : "${d.registry_id}/${d.region}"]) == toset(["333333333333/eu-west-1", "333333333333/us-east-1"])
    error_message = "Images are copied to the copy regions of the same account, and nowhere else."
  }
  assert {
    condition     = [for f in aws_ecr_replication_configuration.this["eu-central-1"].replication_configuration[0].rule[0].repository_filter : "${f.filter_type} ${f.filter}"] == ["PREFIX_MATCH psc-parser"]
    error_message = "Images are selected by the names of the reviewed repositories."
  }
  assert {
    condition     = output.repository_urls == { "psc-parser" = "333333333333.dkr.ecr.eu-central-1.amazonaws.com/psc-parser" }
    error_message = "The address must have the form modules/parser accepts."
  }
}

run "copy" {
  command = plan
  variables {
    region = "eu-west-1"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  assert {
    condition     = length(aws_ecr_replication_configuration.this) == 0
    error_message = "A copy does not copy further."
  }
  assert {
    condition     = toset([for s in jsondecode(aws_ecr_repository_policy.this["psc-parser"].policy).Statement : s.Sid]) == toset(["Pullers", "Pushing", "AdministrationByOthers"])
    error_message = "Nobody may push to a copy."
  }
  assert {
    condition     = aws_ecr_repository.this["psc-parser"].image_tag_mutability == "IMMUTABLE" && output.repository_urls["psc-parser"] == "333333333333.dkr.ecr.eu-west-1.amazonaws.com/psc-parser"
    error_message = "A copy has the same settings, and its own address."
  }
}

run "no_copies_yet" {
  command = plan
  variables {
    copy_regions = []
  }
  assert {
    condition     = length(aws_ecr_replication_configuration.this) == 0 && length(aws_ecr_repository.this) == 1
    error_message = "Without copy regions nothing is copied."
  }
}

run "staging_home" {
  command = plan
  variables {
    environment = "staging"
    region      = "eu-central-1"
  }
  assert {
    condition     = alltrue([for r in aws_ecr_repository.this : r.image_tag_mutability == "IMMUTABLE" && !r.force_delete && r.tags["psc:env"] == "staging"]) && aws_ecr_registry_scanning_configuration.this.scan_type == "BASIC" && length(aws_ecr_replication_configuration.this) == 1
    error_message = "The environment changes the tag and nothing else."
  }
}

run "staging_copy" {
  command = plan
  variables {
    environment = "staging"
    region      = "eu-west-1"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  assert {
    condition     = alltrue([for r in aws_ecr_repository.this : r.image_tag_mutability == "IMMUTABLE" && !r.force_delete && r.tags["psc:env"] == "staging"]) && aws_ecr_registry_scanning_configuration.this.scan_type == "BASIC" && length(aws_ecr_replication_configuration.this) == 0
    error_message = "The environment changes the tag and nothing else."
  }
}

run "prod_home" {
  command = plan
  variables {
    environment = "prod"
    region      = "eu-central-1"
  }
  assert {
    condition     = alltrue([for r in aws_ecr_repository.this : r.image_tag_mutability == "IMMUTABLE" && !r.force_delete && r.tags["psc:env"] == "prod"]) && aws_ecr_registry_scanning_configuration.this.scan_type == "BASIC" && length(aws_ecr_replication_configuration.this) == 1
    error_message = "The environment changes the tag and nothing else."
  }
}

run "prod_copy" {
  command = plan
  variables {
    environment = "prod"
    region      = "eu-west-1"
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  assert {
    condition     = alltrue([for r in aws_ecr_repository.this : r.image_tag_mutability == "IMMUTABLE" && !r.force_delete && r.tags["psc:env"] == "prod"]) && aws_ecr_registry_scanning_configuration.this.scan_type == "BASIC" && length(aws_ecr_replication_configuration.this) == 0
    error_message = "The environment changes the tag and nothing else."
  }
}
