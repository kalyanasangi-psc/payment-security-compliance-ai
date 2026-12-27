# The backups of a cell's databases in its second region (ADR-0024 rev 5). RDS copies snapshots and transaction
# logs there as they become ready, encrypted with the second region's own key, so the databases can be restored
# to a point in time after the first region is lost.
#
# Applied in the second region, with a state of its own there: the loss of the first region must not take it away.

data "aws_region" "current" {}
data "aws_caller_identity" "current" {}

resource "aws_db_instance_automated_backups_replication" "this" {
  for_each = var.database_arns

  source_db_instance_arn = each.value
  kms_key_id             = var.database_key_arn
  retention_period       = 35 # as in the first region

  lifecycle {
    prevent_destroy = true
    precondition {
      condition     = data.aws_region.current.region == var.region
      error_message = "The provider is configured for another region than the cell's second one."
    }
    precondition {
      condition     = data.aws_caller_identity.current.account_id == var.account_id
      error_message = "The provider's credentials belong to another account than the cell's."
    }
  }
}
