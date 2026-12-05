# Both services on Fargate, ARM64 (Graviton, about 20% cheaper than x86), at the smallest size.

resource "aws_ecs_cluster" "main" {
  name = var.name
}

resource "aws_cloudwatch_log_group" "service" {
  for_each          = toset(local.services)
  name              = "/${var.name}/${each.key}"
  retention_in_days = var.log_retention_days
}

locals {
  sqs_env = [
    { name = "AWS_REGION", value = var.region },
    { name = "SQS_ENDPOINT", value = "https://sqs.${var.region}.amazonaws.com" },
    { name = "SQS_QUEUE_NAME", value = aws_sqs_queue.events.name },
  ]

  log_options = {
    for service in local.services : service => {
      logDriver = "awslogs"
      options = {
        "awslogs-group"         = aws_cloudwatch_log_group.service[service].name
        "awslogs-region"        = var.region
        "awslogs-stream-prefix" = service
      }
    }
  }
}

resource "aws_ecs_task_definition" "ingest" {
  family                   = "${var.name}-ingest-api"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.ingest_cpu
  memory                   = var.ingest_memory
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.ingest.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }

  container_definitions = jsonencode([{
    name         = "ingest-api"
    image        = "${aws_ecr_repository.service["ingest-api"].repository_url}:${var.image_tag}"
    essential    = true
    portMappings = [{ containerPort = 8080, protocol = "tcp" }]
    environment = concat(local.sqs_env, [
      # Heap as a share of the task's memory. The rest is for Netty's buffers, threads and
      # metaspace; at 75% of 512 MB the container was killed under 200 sites (docs/scale-test.md).
      { name = "JAVA_TOOL_OPTIONS", value = "-XX:MaxRAMPercentage=${var.ingest_max_ram_percent}" },
      ], local.mtls ? [
      # The load balancer verifies site certificates and forwards the leaf (mtls.tf, SPEC 7.1).
      # both: the tokens still work until ADR 0013 step 3b removes them.
      { name = "INGEST_AUTH_MODE", value = "both" },
      { name = "INGEST_CLIENT_CERTIFICATE", value = "alb" },
    ] : [])
    # ingest-api reads SITE_A_TOKEN for site-a, and so on (application.yml).
    secrets = concat(
      [
        for site, arn in local.site_token_arns :
        { name = "${upper(replace(site, "-", "_"))}_TOKEN", valueFrom = arn }
      ],
      # Extra config as JSON, merged over application.yml (ingest_config.tf).
      [{ name = "MICRONAUT_APPLICATION_JSON", valueFrom = aws_secretsmanager_secret.ingest_config.arn }],
    )
    logConfiguration = local.log_options["ingest-api"]
  }])
}

resource "aws_ecs_task_definition" "processor" {
  family                   = "${var.name}-event-processor"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 256
  memory                   = 512
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.processor.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }

  container_definitions = jsonencode([{
    name      = "event-processor"
    image     = "${aws_ecr_repository.service["event-processor"].repository_url}:${var.image_tag}"
    essential = true
    environment = concat(local.sqs_env, [
      # Use most of the 512 MB task for the heap (the JVM's default is a quarter).
      { name = "JAVA_TOOL_OPTIONS", value = "-XX:MaxRAMPercentage=75" },
      { name = "SQS_DLQ_NAME", value = aws_sqs_queue.dlq.name },
      # RDS for Postgres 16 requires TLS (rds.force_ssl is on by default).
      { name = "DATABASE_URL", value = "jdbc:postgresql://${aws_db_instance.main.endpoint}/${aws_db_instance.main.db_name}?sslmode=require" },
      { name = "DATABASE_USER", value = aws_db_instance.main.username },
    ])
    secrets = [
      { name = "DATABASE_PASSWORD", valueFrom = "${aws_db_instance.main.master_user_secret[0].secret_arn}:password::" },
    ]
    logConfiguration = local.log_options["event-processor"]
  }])
}

resource "aws_ecs_service" "ingest" {
  name            = "ingest-api"
  cluster         = aws_ecs_cluster.main.id
  task_definition = aws_ecs_task_definition.ingest.arn
  desired_count   = var.ingest_desired_count
  launch_type     = "FARGATE"

  network_configuration {
    subnets          = aws_subnet.public[*].id
    security_groups  = [aws_security_group.ingest.id]
    assign_public_ip = true # no NAT gateway; see network.tf
  }

  load_balancer {
    target_group_arn = aws_lb_target_group.ingest.arn
    container_name   = "ingest-api"
    container_port   = 8080
  }

  # A JVM needs a moment before /health answers.
  health_check_grace_period_seconds = 60

  # The execution role's policy must exist before the first task asks for its secrets, or ECS
  # fails that task with AccessDenied and retries (seen on the first apply).
  depends_on = [aws_lb_listener.http, aws_secretsmanager_secret_version.ingest_config, aws_iam_role_policy.execution_secrets]
}

resource "aws_ecs_service" "processor" {
  name            = "event-processor"
  cluster         = aws_ecs_cluster.main.id
  task_definition = aws_ecs_task_definition.processor.arn
  desired_count   = var.processor_desired_count
  launch_type     = "FARGATE"

  # Its task reads the database password secret, so the same ordering as ingest-api.
  depends_on = [aws_iam_role_policy.execution_secrets]

  # ECS Exec: the operator's way into the private database (a port forward through this task)
  # and to the dashboard, without a bastion host or an SSH key. See README.md.
  enable_execute_command = true

  network_configuration {
    subnets          = aws_subnet.public[*].id
    security_groups  = [aws_security_group.processor.id]
    assign_public_ip = true # no NAT gateway; see network.tf
  }
}
