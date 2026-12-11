output "ingest_url" {
  description = "Point each edge-agent's INGEST_URL here."
  value       = "https://${aws_lb.ingest.dns_name}"
}

output "ecr_repositories" {
  description = "Push the service images here (see README.md)."
  value       = { for service, repo in aws_ecr_repository.service : service => repo.repository_url }
}

output "queue_url" {
  value = aws_sqs_queue.events.url
}

output "dlq_url" {
  value = aws_sqs_queue.dlq.url
}

output "region" {
  value = var.region
}

output "ingest_host" {
  description = "The load balancer's host name, for the drills' Toxiproxy upstream."
  value       = aws_lb.ingest.dns_name
}

output "database_host" {
  description = "For the ECS Exec port forward and drill_reader's IAM tokens."
  value       = aws_db_instance.main.address
}

output "ingest_config_secret_arn" {
  description = "Extra ingest-api config as JSON (ingest_config.tf); the fleet rehearsal writes its tokens here."
  value       = aws_secretsmanager_secret.ingest_config.arn
}

output "database_endpoint" {
  description = "Reachable only from event-processor's security group."
  value       = aws_db_instance.main.endpoint
}

output "cluster_name" {
  description = "For ECS Exec (README.md)."
  value       = aws_ecs_cluster.main.name
}

output "database_secret_arn" {
  description = "Secrets Manager secret holding the database password (managed by RDS)."
  value       = aws_db_instance.main.master_user_secret[0].secret_arn
}

# --- ADR 0015 (EKS). Null without enable_eks. scripts/eks-bootstrap.sh reads these. ---

output "eks_cluster_name" {
  value = var.enable_eks ? aws_eks_cluster.main[0].name : null
}

output "eks_ingest_target_group_name" {
  description = "The chart's ingestApi.targetGroupName."
  value       = var.enable_eks ? aws_lb_target_group.ingest_eks[0].name : null
}

output "github_deploy_role_arn" {
  description = "Set as the aws-test environment's AWS_DEPLOY_ROLE_ARN variable in GitHub."
  value       = var.enable_eks ? aws_iam_role.github_deploy[0].arn : null
}

output "ingest_weights" {
  description = "Current traffic split between ECS and EKS."
  value       = var.enable_eks ? var.ingest_weights : { ecs = 100, eks = 0 }
}

output "vpc_id" {
  value = aws_vpc.main.id
}

output "vpc_cidr" {
  description = "The VPC's range. scripts/lib/cloud.sh lets its EKS database forwarder reach Postgres in it."
  value       = aws_vpc.main.cidr_block
}

output "queue_name" {
  value = aws_sqs_queue.events.name
}

output "dlq_name" {
  value = aws_sqs_queue.dlq.name
}

output "database_name" {
  value = aws_db_instance.main.db_name
}

output "database_user" {
  value = aws_db_instance.main.username
}

output "site_ids" {
  description = "ingest-api's known sites. The fleet rehearsal adds its own to these (SPEC 7.1)."
  value       = var.site_ids
}
