output "ingest_url" {
  description = "Point each edge-agent's INGEST_URL here."
  value       = "${var.certificate_arn == null ? "http" : "https"}://${aws_lb.ingest.dns_name}"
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

output "ingest_mtls" {
  description = "Whether the load balancer requires site certificates (mtls.tf). The drills use certificates when it does."
  value       = local.mtls
}
