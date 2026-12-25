output "vpc_id" {
  description = "Core VPC."
  value       = aws_vpc.core.id
}

output "subnet_ids" {
  description = "Subnet ids by group, then zone."
  value       = { for g in keys(var.subnet_cidrs) : g => { for z in ["a", "b", "c"] : z => aws_subnet.this["${g}-${z}"].id } }
}

output "app_route_table_ids" {
  description = "App route tables by zone. The egress module adds the Network Firewall routes."
  value       = { for z in ["a", "b", "c"] : z => aws_route_table.this["app-${z}"].id }
}

output "endpoint_security_group_ids" {
  description = "Endpoint security groups: shared, s3 and bedrock."
  value       = { for k, sg in aws_security_group.endpoint : k => sg.id }
}

output "k8s_cidr_values" {
  description = "Values for the CIDR placeholders in infrastructure/k8s, by placeholder name."
  value = merge([
    for g in ["alb", "parser", "endpoint", "business_db", "checkpoint_db"] : {
      for z in ["a", "b", "c"] : "${g}_subnet_cidr_${z}" => var.subnet_cidrs[g][z]
    }
  ]...)
}

output "s3_endpoint_id" {
  description = "The S3 interface endpoint. The buckets of modules/s3-evidence accept object requests through it only, except browser uploads."
  value       = aws_vpc_endpoint.interface["s3"].id
}

output "sqs_endpoint_id" {
  description = "The SQS interface endpoint. The queues of modules/sqs accept the stages' requests through it only."
  value       = aws_vpc_endpoint.interface["sqs"].id
}
