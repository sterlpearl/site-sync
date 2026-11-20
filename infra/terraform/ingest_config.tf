# Extra configuration for ingest-api, passed in as MICRONAUT_APPLICATION_JSON (SPEC 7.1). The
# fleet rehearsal writes the simulated sites' tokens here and redeploys ingest-api. Terraform only
# creates it holding "{}", and ignores what's written later, so no token enters its state.

resource "aws_secretsmanager_secret" "ingest_config" {
  name = "${var.name}/ingest-extra-config"
  # Deleted at once on destroy, so the name is free for the next apply.
  recovery_window_in_days = 0
}

resource "aws_secretsmanager_secret_version" "ingest_config" {
  secret_id     = aws_secretsmanager_secret.ingest_config.id
  secret_string = "{}"

  lifecycle {
    ignore_changes = [secret_string, version_stages]
  }
}
