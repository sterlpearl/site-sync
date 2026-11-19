# AWS deployment (Terraform)

SPEC section 7.1 and [ADR 0014](../../docs/adr/0014-cheapest-aws-test-environment.md). It creates:
- SQS: the event queue, plus the DLQ after 5 receives;
- RDS Postgres 16;
- ECS Fargate services for ingest-api and event-processor;
- a load balancer in front of ingest-api.

This is a **test environment**: one availability zone for the database, the smallest sizes, and data that `destroy` deletes. The edges stay where they are and point `INGEST_URL` at the load balancer.

Terraform runs from its Docker image, so nothing needs installing:

```bash
cd infra/terraform
tf() { docker run --rm -it -v "$PWD":/w -w /w -v "$HOME/.aws":/root/.aws:ro hashicorp/terraform:1.17.1 "$@"; }
```

## Cost (us-east-1, while it's up)

| | Choice | About |
|---|---|---|
| RDS | `db.t4g.micro`, single-AZ, 20 GB gp3 | $15/month (free tier if the account has it) |
| Fargate | 2 tasks, 0.25 vCPU / 0.5 GB, ARM64 | $15/month |
| Load balancer | 1 ALB | $17/month plus traffic |
| Secrets | DB password in Secrets Manager (managed by RDS) | $0.40/month |
| Site tokens | SSM Parameter Store, standard | $0 |
| SQS, CloudWatch Logs (7 days), ECR | | cents |
| NAT gateway | **none**: tasks use public IPs, and their security groups admit nothing from the internet | $0 (saves about $33) |

That's **about $50/month left running**, and **well under $1** for an apply, test, and destroy in one sitting.

## Apply

Nothing here has been applied yet. Each step below creates billable resources.

1. **Variables:** `cp example.tfvars terraform.tfvars`, then set `allowed_cidrs` to the sites' public IPs. Without `certificate_arn`, the listener is plain HTTP and tokens cross the network unencrypted, so only use it for a short test from those IPs.
2. **Site tokens:** these are SSM SecureString parameters, created outside Terraform so they never enter its state. From the repo root, reading `.env`:
   ```bash
   for site in site-a site-b; do
     var=$(echo "${site}_TOKEN" | tr 'a-z-' 'A-Z_')
     aws ssm put-parameter --name "/site-sync/site-tokens/$site" --type SecureString \
       --value "$(sed -n "s/^$var=//p" .env)" --overwrite >/dev/null
   done
   ```
3. **Image repositories first,** so there's somewhere to push:
   ```bash
   tf init && tf apply -target='aws_ecr_repository.service'
   ```
4. **Push the images** (ARM64, which is what the task definitions ask for), from the repo root:
   ```bash
   registry=$(aws sts get-caller-identity --query Account --output text).dkr.ecr.us-east-1.amazonaws.com
   aws ecr get-login-password | docker login --username AWS --password-stdin "$registry"
   for service in ingest-api event-processor; do
     docker buildx build --platform linux/arm64 --target "$service" -t "$registry/site-sync/$service:latest" --push .
   done
   ```
5. **Everything else:** `tf apply`. RDS takes about 5–10 minutes. The processor creates the schema (Flyway) when it first starts.
6. **Point an edge at it:** set its `INGEST_URL` to the `ingest_url` output. Its `SITE_TOKEN` must match the SSM parameter for its site.

## Destroy

```bash
tf destroy
```

This removes everything, including the database (no final snapshot) and the images. The SSM token parameters are left; delete them with `aws ssm delete-parameter`.

## Not done yet
- **Running `scripts/drill-outage.sh` against it** (#8's "done when"). The edge side works by pointing Toxiproxy's upstream at the load balancer. The drill's cloud check reads Postgres through `docker compose exec`, though, and RDS is private. That check needs a way in, such as ECS Exec into the processor or a short-lived bastion, which is to be decided in the session that applies this.
- An S3 backend for state, before more than one person applies.
- HTTPS needs a domain and an ACM certificate (`certificate_arn`). Mutual TLS for sites is designed in ADR 0013.
