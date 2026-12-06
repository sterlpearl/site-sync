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
# Short-lived credentials from your profile (works with `aws login`, which Terraform can't refresh
# through a read-only ~/.aws), passed in the environment, never printed.
tf() {
  eval "$(aws configure export-credentials --format env)"
  docker run --rm -it -v "$PWD":/w -w /w -e AWS_ACCESS_KEY_ID -e AWS_SECRET_ACCESS_KEY -e AWS_SESSION_TOKEN \
    -e AWS_REGION=us-east-1 hashicorp/terraform:1.17.1 "$@"
}
```

## Cost (us-east-1, while it's up)

| | Choice | About |
|---|---|---|
| RDS | `db.t4g.micro`, single-AZ, 20 GB gp3 | $15/month (free tier if the account has it) |
| Fargate | 2 tasks, 0.25 vCPU / 0.5 GB, ARM64 (ingest-api's size is `ingest_cpu` / `ingest_memory`) | $15/month |
| Load balancer | 1 ALB | $17/month plus traffic |
| Secrets | DB password in Secrets Manager (managed by RDS) | $0.40/month |
| Site tokens | SSM Parameter Store, standard | $0 |
| SQS, CloudWatch Logs (7 days), ECR | | cents |
| Budget alert | $10/month across the account's resources (support fees excluded), emails at 80% and 100% of actual spend | $0 (the first two budgets are free) |
| NAT gateway | **none**: tasks use public IPs, and their security groups admit nothing from the internet | $0 (saves about $33) |

That's **about $50/month left running**, and **well under $1** for an apply, test, and destroy in one sitting.

## Apply

Nothing here has been applied yet. Each step below creates billable resources.

You need the AWS CLI and its Session Manager plugin (`brew install --cask session-manager-plugin`), which ECS Exec uses.

**On a Mac with iCloud Private Relay, turn it off for the session.** Either turn off "Limit IP address tracking" in the Wi-Fi network's details, or turn off Private Relay. Otherwise plain-HTTP traffic leaves through Apple's rotating relay addresses, not your IP, and the ALB silently drops it. To check, these two must print the same address:

```bash
curl -s https://checkip.amazonaws.com; curl -s http://checkip.amazonaws.com
```

Check again before each run: on 2026-12-05 the setting came back on by itself partway through a session.

1. **Variables:** `cp example.tfvars terraform.tfvars`, then set:
   - `allowed_cidrs` to the sites' public IPs. Without `certificate_arn`, the listener is plain HTTP and tokens cross the network unencrypted. The owner accepted that for short test sessions from those IPs only, with tokens generated for the run.
   - For the scale test (docs/scale-test.md): `ingest_cpu = 512` and `ingest_memory = 1024`. At the default 0.25 vCPU / 512 MB, ingest-api was killed for running out of memory under 200 sites; 0.5 vCPU / 1 GB held them.
   - `budget_email` to where the budget alerts should go. The budget is destroyed with everything else, so it guards the session, not the account afterwards.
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
     docker buildx build --platform linux/arm64 --target "$service" -t "$registry/site-sync/${service}:latest" --push .
   done
   ```
5. **Everything else:** `tf apply`. RDS takes about 5–10 minutes. The processor creates the schema (Flyway) when it first starts.
6. **Point an edge at it:** set its `INGEST_URL` to the `ingest_url` output. Its `SITE_TOKEN` must match the SSM parameter for its site.

## Site certificates (mutual TLS)

ADR 0013 amendment 3, SPEC 7.1. The load balancer checks each site's certificate itself, against the step-ca running in your local compose stack. step-ca stays on your machine: AWS only gets copies of its public certificates and its revocation list. There's no extra cost. These steps follow the first apply, because the load balancer's certificate needs the load balancer's DNS name. From the repo root, with the compose stack running:

1. **The trust store and the revocation list:** `scripts/aws-tls.sh files`. This writes `infra/terraform/mtls/ca-bundle.pem` and `crl.pem`, which are gitignored.
2. **The load balancer's HTTPS certificate:** `scripts/aws-tls.sh server-certificate`. It's issued by step-ca for the load balancer's name, plus `toxiproxy` and `localhost` for the drills, imported into ACM, and its ARN printed. The key goes straight to ACM and is never in Terraform state. It lasts 24 hours. For a later session, pass the old ARN to re-import into it.
3. **In `terraform.tfvars`,** set:
   ```hcl
   certificate_arn     = "<the ARN>"
   mtls_ca_bundle_file = "mtls/ca-bundle.pem"
   mtls_crl_file       = "mtls/crl.pem"
   ```
   Then run `tf apply`. Port 443 opens to `allowed_cidrs`. The listener requires site certificates, and ingest-api takes the site from them (`ingest_mtls` = true). Port 80 only redirects.
4. **After revoking a certificate** (`scripts/enrol-site.sh retire`), run `scripts/aws-tls.sh files` and `tf apply` again. That replaces the revocation list in AWS.
5. **After destroy:** `scripts/aws-tls.sh delete <ARN>`. Imported certificates are free, but they would pile up.

The drills switch to certificates by themselves when `ingest_mtls` is true.

## Reaching the database and the dashboard (ECS Exec)

RDS and the processor accept nothing from the internet. Both are reached with a port forward through the running processor task, so there's no bastion host and no SSH key. The drills open the database forward themselves (`scripts/lib/cloud.sh`). By hand:

```bash
cluster=site-sync
task=$(aws ecs list-tasks --cluster $cluster --service-name event-processor --query 'taskArns[0]' --output text)
runtime=$(aws ecs describe-tasks --cluster $cluster --tasks "$task" \
  --query 'tasks[0].containers[?name==`event-processor`].runtimeId | [0]' --output text)
target="ecs:${cluster}_${task##*/}_${runtime}"
db_host=$(aws rds describe-db-instances --db-instance-identifier site-sync --query 'DBInstances[0].Endpoint.Address' --output text)

# Postgres on localhost:15432. Read-only, with no password: user drill_reader and an IAM token
# from `aws rds generate-db-auth-token --hostname "$db_host" --port 5432 --username drill_reader`
aws ssm start-session --target "$target" --document-name AWS-StartPortForwardingSessionToRemoteHost \
  --parameters "{\"host\":[\"$db_host\"],\"portNumber\":[\"5432\"],\"localPortNumber\":[\"15432\"]}"

# The dashboard on localhost:18080/dashboard
aws ssm start-session --target "$target" --document-name AWS-StartPortForwardingSession \
  --parameters '{"portNumber":["8080"],"localPortNumber":["18080"]}'
```

The task gets a new ID each time it restarts, so look it up again after a deploy.

## Destroy

```bash
tf destroy
```

This removes everything, including the database (no final snapshot) and the images. The SSM token parameters are left; delete them with `aws ssm delete-parameter`.

## Drills against it

Both drills run against this environment with `CLOUD=aws` (SPEC 7.1). Edges stay on your machine, and their Toxiproxy proxy points at the load balancer. The cloud checks read RDS through the ECS Exec port forward, as the read-only `drill_reader` role with a 15-minute IAM token, so no database password is ever on your machine. You need the local compose stack running, for Toxiproxy and the edges, plus credentials (`aws login --profile site-sync`, then `export AWS_PROFILE=site-sync`).

```bash
CLOUD=aws scripts/drill-outage.sh    # #8: a separate Site A edge (port 8083) against AWS
# #10: see docs/scale-test.md for the three scenarios
```

## Not done yet
- An S3 backend for state, before more than one person applies.
- A public certificate for a real domain. For now, HTTPS uses a certificate from our own step-ca, which the sites trust (above).
