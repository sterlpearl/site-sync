# Postgres 16 for event-processor (SPEC 6.4). Single-AZ and the smallest class: a test
# environment, not production (see README.md).

resource "aws_db_subnet_group" "main" {
  name       = var.name
  subnet_ids = aws_subnet.private[*].id
}

resource "aws_db_instance" "main" {
  identifier     = var.name
  engine         = "postgres"
  engine_version = "16"
  instance_class = var.db_instance_class

  allocated_storage = var.db_allocated_storage
  storage_type      = "gp3"
  storage_encrypted = true

  db_name  = "sitesync"
  username = "sitesync"
  # RDS creates the password and keeps it in Secrets Manager (about $0.40/month), so it never
  # appears in Terraform state or the task definition.
  manage_master_user_password = true
  # For drill_reader (migration V5): the drills sign in with short-lived IAM tokens, not a password.
  iam_database_authentication_enabled = true

  db_subnet_group_name   = aws_db_subnet_group.main.name
  vpc_security_group_ids = [aws_security_group.db.id]
  publicly_accessible    = false
  multi_az               = false

  backup_retention_period = 1
  # A test environment: destroy removes the data. Set these for anything that matters.
  skip_final_snapshot = true
  deletion_protection = false
  apply_immediately   = true
}
