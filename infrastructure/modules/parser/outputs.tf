output "worker_settings" {
  description = "The parse worker's settings about its tasks (pipeline/worker.py)."
  value = {
    PSC_PARSER_CLUSTER         = aws_ecs_cluster.this.arn
    PSC_PARSER_TASK_DEFINITION = aws_ecs_task_definition.this.arn
    PSC_PARSER_SUBNETS         = join(",", [for z in keys(local.zones) : aws_subnet.this[z].id])
    PSC_PARSER_SECURITY_GROUP  = aws_security_group.task.id
  }
  # Nobody learns where to start a task before its network is complete.
  depends_on = [
    aws_default_security_group.locked,
    aws_iam_role_policy.this,
    aws_route53_resolver_firewall_config.this,
    aws_route53_resolver_firewall_rule_group_association.this,
    aws_route_table_association.this,
    aws_vpc_endpoint.registry,
    aws_vpc_security_group_egress_rule.task_to_registry,
    aws_vpc_security_group_egress_rule.task_to_s3,
    aws_vpc_security_group_ingress_rule.registry_from_task,
  ]
}

output "s3_endpoint_id" {
  description = "The parsers' S3 endpoint. For modules/s3-evidence, as parser_s3_endpoint_id and never in s3_endpoint_ids, which opens the evidence bucket too."
  value       = aws_vpc_endpoint.s3.id
}

output "vpc_id" {
  description = "The parsers' VPC, for its flow logs and resolver query logs (detection)."
  value       = aws_vpc.parser.id
}

output "launcher_role_arn" {
  description = "The launcher's role, for its Pod Identity association."
  value       = aws_iam_role.this["psc-parser-launcher"].arn
}
