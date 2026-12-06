# Extra configuration for ingest-api, passed in as MICRONAUT_APPLICATION_JSON (SPEC 7.1): its
# known sites. Terraform creates it holding site_ids; the fleet rehearsal adds the simulated
# sites and redeploys ingest-api, so Terraform ignores what's written later.

resource "aws_secretsmanager_secret" "ingest_config" {
  name = "${var.name}/ingest-extra-config"
  # Deleted at once on destroy, so the name is free for the next apply.
  recovery_window_in_days = 0
}

resource "aws_secretsmanager_secret_version" "ingest_config" {
  secret_id     = aws_secretsmanager_secret.ingest_config.id
  secret_string = jsonencode({ ingest = { sites = var.site_ids } })

  lifecycle {
    ignore_changes = [secret_string, version_stages]
  }
}
