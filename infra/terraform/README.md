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
| Site certificates | S3 bucket for step-ca's bundle and CRL, ALB trust store, imported ACM certificate | cents |
| SQS, CloudWatch Logs (7 days), ECR | | cents |
| Budget alert | $10/month across the account's resources (support fees excluded), emails at 80% and 100% of actual spend | $0 (the first two budgets are free) |
| NAT gateway | **none**: tasks use public IPs, and their security groups admit nothing from the internet | $0 (saves about $33) |

That's **about $50/month left running**, and **a few dollars** for an apply, test, and destroy in one sitting.

## Apply

Each step below creates billable resources. The whole procedure, with mutual TLS in one apply, was last run on 2026-12-07/08 (docs/scale-test.md).

You need the AWS CLI and its Session Manager plugin (`brew install --cask session-manager-plugin`), which ECS Exec uses.

**iCloud Private Relay on a Mac.** In the 2026-11 and 2026-12 sessions, with "Limit IP address tracking" on for the Wi-Fi network, plain-HTTP traffic left through Apple's relay addresses while HTTPS left from the Mac's own address, and the ALB, which admits only `allowed_cidrs`, dropped the relayed traffic. The sites now use only HTTPS, which wasn't affected, but if the ALB refuses connections, check that these two print the same address, and turn the setting off if they don't:

```bash
curl -s https://checkip.amazonaws.com; curl -s http://checkip.amazonaws.com
```

Sites authenticate only with certificates from the step-ca in your local compose stack (ADR 0013 amendments 3 and 4, SPEC 7.1): the load balancer checks them itself (mutual TLS), and ingest-api takes the site from the certificate it forwards. step-ca stays on your machine: AWS only gets copies of its public certificates and its revocation list. So the compose stack must be running. From the repo root:

1. **The trust store and the revocation list:** `scripts/aws-tls.sh files`. This writes `infra/terraform/mtls/ca-bundle.pem` and `crl.pem`, which are gitignored.
2. **The load balancer's HTTPS certificate:** `scripts/aws-tls.sh server-certificate`. step-ca issues it for `*.us-east-1.elb.amazonaws.com`, which matches whatever name AWS gives the load balancer, plus `toxiproxy` and `localhost` for the drills. Only our edges trust our root, so the wildcard vouches for nothing to anyone else. It's imported into ACM and its ARN printed; the key goes straight to ACM and is never in Terraform state. It lasts 24 hours. For a later session, pass the old ARN to re-import into it.
3. **Variables:** `cp example.tfvars terraform.tfvars`, then set:
   - `allowed_cidrs` to the sites' public IPs;
   - `certificate_arn` to the ARN from step 2, `mtls_ca_bundle_file = "mtls/ca-bundle.pem"` and `mtls_crl_file = "mtls/crl.pem"`;
   - for the scale test (docs/scale-test.md): `ingest_cpu = 512` and `ingest_memory = 1024`. At the default 0.25 vCPU / 512 MB, ingest-api was killed for running out of memory under 200 sites; 0.5 vCPU / 1 GB held them;
   - `budget_email` to where the budget alerts should go. The budget is destroyed with everything else, so it guards the session, not the account afterwards.
4. **Image repositories first,** so there's somewhere to push:
   ```bash
   tf init && tf apply -target='aws_ecr_repository.service'
   ```
5. **Push the images** (ARM64, which is what the task definitions ask for), from the repo root:
   ```bash
   registry=$(aws sts get-caller-identity --query Account --output text).dkr.ecr.us-east-1.amazonaws.com
   aws ecr get-login-password | docker login --username AWS --password-stdin "$registry"
   for service in ingest-api event-processor; do
     docker buildx build --platform linux/arm64 --target "$service" --provenance=false -t "$registry/site-sync/${service}:latest" --push .
   done
   ```
6. **Everything else:** `tf apply`. RDS takes about 5–10 minutes. The processor creates the schema (Flyway) when it first starts. Port 443 opens to `allowed_cidrs`, and port 80 only redirects to it.
7. **Point an edge at it:** its `INGEST_URL` is the `ingest_url` output, and it presents its own site certificate (`EDGE_IDENTITY_ENABLED`), enrolled from the same step-ca. Its site must be in `site_ids` (default `site-a`, `site-b`). The drills set this up themselves.

**After revoking a certificate** (`scripts/enrol-site.sh retire`), run `scripts/aws-tls.sh files` and `tf apply` again. That replaces the revocation list in AWS.

**After destroy:** `scripts/aws-tls.sh delete <ARN>`. Imported certificates are free, but they would pile up.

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

This removes everything, including the database (no final snapshot) and the images. The imported ACM certificate is left; delete it with `scripts/aws-tls.sh delete <ARN>`.

## Drills against it

Both drills run against this environment with `CLOUD=aws` (SPEC 7.1). Edges stay on your machine, and their Toxiproxy proxy points at the load balancer. The cloud checks read RDS through the ECS Exec port forward, as the read-only `drill_reader` role with a 15-minute IAM token, so no database password is ever on your machine. You need the local compose stack running, for Toxiproxy and the edges, plus credentials (`aws login --profile site-sync`, then `export AWS_PROFILE=site-sync`).

```bash
CLOUD=aws scripts/drill-outage.sh    # #8: a separate Site A edge (port 8083) against AWS
# #10: see docs/scale-test.md for the three scenarios
```

## EKS alongside ECS (`enable_eks`)

SPEC 7.2 and [ADR 0015](../../docs/adr/0015-eks-alongside-ecs-weighted-cutover.md). The same services on EKS, sharing this environment's VPC, queue, database and load balancer. ingest-api traffic moves between ECS and EKS by `ingest_weights`; nothing changes for the edges. Applied and cut over on 2026-12-11 (ADR 0015, "Results").

**Cost:** about $0.17/hour on top of the table above ($0.10 for the control plane, about $0.07 for two `t4g.medium` nodes), so about $4 a day. Raise `budget_limit_usd` for a long session, and destroy when done.

You also need `kubectl` and `helm` (v4): `brew install kubectl helm`.

1. **Variables** in `terraform.tfvars`:
   ```hcl
   enable_eks    = true
   eks_api_cidrs = ["0.0.0.0/0"] # the deploy workflow's runners have no fixed IPs; IAM still guards the API
   ```
   If the account already has GitHub's OIDC provider, add `create_github_oidc_provider = false`.
2. **Apply:** `tf apply`. The cluster takes about 10 minutes, the nodes a few more. That can outlast the credentials `tf` passes in (15 minutes with `aws login`): if it stops with `ExpiredToken`, run `aws eks wait cluster-active --name site-sync` and `aws rds wait db-instance-available --db-instance-identifier site-sync`, then `tf untaint` the two resources it names, and `tf apply` again. Traffic stays on ECS (`ingest_weights = { ecs = 100, eks = 0 }`).
3. **Bootstrap the cluster** from the repo root: `scripts/eks-bootstrap.sh`. It sets the kubectl context `site-sync-eks`, applies the namespace and the deployer's RBAC, installs the AWS Load Balancer Controller, and writes the services' ConfigMaps and Secrets (from Terraform's outputs, SSM and Secrets Manager, never printed).
4. **GitHub, once:** create the environment `aws-test` with yourself as a required reviewer, and set its variable `AWS_DEPLOY_ROLE_ARN` to `tf output -raw github_deploy_role_arn`.
5. **Deploy:** run the **Deploy to EKS** workflow (Actions tab) and approve it. It builds, pushes ARM64 images tagged with the commit, checks the ECR scans, runs `helm upgrade` (rolling back if the pods don't become ready), and runs `helm test`.
6. **Check before moving traffic:** the EKS target group should show healthy targets even at weight 0:
   ```bash
   kubectl --context site-sync-eks -n site-sync get pods,targetgroupbindings
   aws elbv2 describe-target-health --target-group-arn \
     "$(aws elbv2 describe-target-groups --names site-sync-ingest-eks --query 'TargetGroups[0].TargetGroupArn' --output text)"
   ```
7. **Cut over ingest-api:** set `ingest_weights = { ecs = 90, eks = 10 }` and apply, run `CLOUD=aws scripts/drill-outage.sh`, then `{ ecs = 0, eks = 100 }` and run it again. **Rollback** is `{ ecs = 100, eks = 0 }` and one apply.

8. **Move the processor** (ADR 0015, step 3): the chart already runs one on EKS, next to ECS's (safe: idempotent writes, the alert advisory lock). Set `processor_desired_count = 0` and apply. Rollback is `processor_desired_count = 1`.

The drills follow the processor. `scripts/lib/cloud.sh` reaches RDS through ECS Exec while ECS has a processor task, and otherwise through `kubectl port-forward` to a short-lived socat pod in the cluster, with a network policy that lets only that pod reach Postgres; both go when the drill ends. `fleet-rehearsal.sh` restarts ingest-api wherever it runs, copying `ingest-extra-config` into the cluster first. For the scale test's processor CPU on EKS, sample `kubectl --context site-sync-eks -n site-sync top pod` (metrics-server); CloudWatch has no per-pod CPU without Container Insights.

**Day to day:**
- Dashboard: `kubectl --context site-sync-eks -n site-sync port-forward deploy/event-processor 18080:8080`, then `http://localhost:18080/dashboard`.
- Logs: `kubectl --context site-sync-eks -n site-sync logs deploy/ingest-api -f`.
- After RDS rotates its password (every 7 days) or the fleet rehearsal changes `ingest-extra-config`: `scripts/eks-bootstrap.sh --secrets-only`, then `kubectl --context site-sync-eks -n site-sync rollout restart deploy`.
- Helm by hand: set `HELM_DRIVER=configmap` first, which is where the workflow keeps release history.

**Destroy** is the same `tf destroy`; it removes the cluster and its nodes with everything else.

## Not done yet
- An S3 backend for state, before more than one person applies.
- A public certificate for a real domain. For now, HTTPS uses a certificate from our own step-ca, which the sites trust (above).
