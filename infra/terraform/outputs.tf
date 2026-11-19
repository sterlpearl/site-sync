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
