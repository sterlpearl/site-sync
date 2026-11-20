# ADR 0014: The cheapest AWS test environment

- **Status:** Accepted. Written and checked with `terraform validate` and `plan`, but not applied yet.
- **Date:** 2026-11-19
- **Spec:** section 7.1

## Context

Issue #8 asks for Terraform that creates a working environment (SQS, ECS Fargate, RDS Postgres 16) and passes the outage drill against it. Its purpose is to test the system on real AWS, for #8 itself and the scale test in #10, not to serve production. Whatever is up costs money, so it should be cheap to leave running and nearly free to create and destroy. The owner chose `us-east-1`, and no apply without their approval.

## Decision

`infra/terraform`, run from the `hashicorp/terraform:1.17.1` image (nothing to install), with the AWS provider `~> 6.70`, locked to 6.73.0 for macOS and Linux.

| Choice | Instead of | Saves (about) |
|---|---|---|
| No NAT gateway: tasks in public subnets with public IPs, and security groups that admit nothing from the internet | Private subnets + NAT | $33/month |
| RDS `db.t4g.micro`, single-AZ, 20 GB gp3, 1-day backups, no final snapshot | Multi-AZ, larger class | $15–$60/month |
| Fargate ARM64, 0.25 vCPU / 0.5 GB | x86 | about 20% |
| Site tokens in SSM Parameter Store (free), created outside Terraform | Secrets Manager ($0.40 per secret) | small, and no secrets in state |
| DB password managed by RDS in Secrets Manager ($0.40/month) | `random_password` in Terraform state | (costs 40¢, keeps the password out of state) |

Security, kept even though this is a test environment:
- The load balancer accepts only `allowed_cidrs` (no default).
- ingest-api accepts traffic only from the load balancer.
- event-processor accepts nothing, so its dashboard stays private.
- RDS sits in private subnets with no route out, and accepts only the processor.
- Each service's IAM role allows only its own SQS actions.

Operator access and cost guard (settled with the owner, 2026-11-19):
- **ECS Exec on event-processor** is the way into RDS and the dashboard: an SSM port forward through the running task. Nothing extra runs, there's no SSH key, and no inbound port opens. The processor's role gains only the four `ssmmessages` channel actions ECS Exec needs.
- **An AWS Budget** of $10/month (`budget_limit_usd`), emailing `budget_email` at 80% and 100% of actual spend. It leaves out support plan fees, which would otherwise fill it before anything runs. It's free (the first two budgets are), and `destroy` removes it with the rest.
- **Plain HTTP without `certificate_arn`** is accepted for short sessions from `allowed_cidrs`, with tokens generated for the run.
- **Drills read RDS as `drill_reader`** (migration V5): a role that can only `SELECT`, signing in with IAM database authentication. The operator never holds the database password. That also follows the AWS agent guidance this repo is worked with, which says not to read Secrets Manager values into an agent's context.
- **The fleet's tokens go in one Secrets Manager secret** (`ingest-extra-config`), which ECS passes to ingest-api as `MICRONAUT_APPLICATION_JSON`. Terraform creates it holding `{}` and ignores later values. Micronaut reads that variable through `micronaut-jackson-core`, already on the classpath, so no dependency is added. The alternative, one SSM parameter per fleet site, means 200 parameters and a 200-entry task definition, rebuilt by Terraform for each scenario.

ingest-api gained `GET /health` for the load balancer, rather than adding Micronaut's management module, which would be a new dependency.

### Alternatives considered
- **Production-shaped from the start** (NAT, Multi-AZ, private tasks): about $110/month or more for an environment that's mostly torn down.
- **App Runner or Lightsail containers:** cheaper to run idle, but not ECS, which is what the spec and a real deployment would use.
- **Terraform modules from the registry** (VPC, ECS): less to write, but much more to review, and they default to NAT gateways.

## Consequences
- About $50/month left running, and under $1 for an apply, test, and destroy.
- **Cost:** not production. One AZ for the database, public IPs on tasks, and plain HTTP unless `certificate_arn` is given (tokens are then unencrypted on the wire; only for a short test from known IPs).
- **Cost:** local state. Fine for one operator; move to an S3 backend before more.
- **Cost:** ECS Exec needs the Session Manager plugin on the operator's machine, and the processor task's ID changes on every restart.
- **Cost:** budget data lags by hours, so the alert catches a forgotten environment, not a runaway within minutes.
- **Found by the scale test (#10):** the smallest ingest-api, 0.25 vCPU / 512 MB, is fine for two sites but was killed for running out of memory under 200. Its size is now a variable, and the scale test used 1 vCPU / 2 GB. The processor at 0.25 vCPU tops out near 200 messages/s, but not because of CPU (docs/scale-test.md).

### Alternatives considered for operator access
- **A short-lived bastion host:** about $0.01/hour, but one more instance, an SSH key, and an inbound port to open and remember to remove.
