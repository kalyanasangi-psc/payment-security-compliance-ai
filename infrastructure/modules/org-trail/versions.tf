# OpenTofu (ADR-0014, D-22). Only features Terraform supports too; iac_lint.py rejects the known others.
terraform {
  required_version = ">= 1.9.0"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.75.0"
    }
  }
}
