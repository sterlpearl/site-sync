# ADR 0015: EKS alongside ECS, with a weighted cutover

- **Status:** Accepted for the test environment (2026-12-10). Steps 1 to 3 done: applied and run on 2026-12-11 (results below), then destroyed. "What we'd change for production" below lists what this design trades away to stay cheap and short-lived.
- **Date:** 2026-12-05
- **Spec:** section 7.2
- **Issue:** #33

## Context

The cloud side (ingest-api, event-processor) runs on ECS Fargate in the test environment (ADR 0014), and the scale test (#10) ran there. The owner wants the same services on Amazon EKS as well: deployed with Helm from a GitHub Actions pipeline, reached through the existing load balancer, and with AWS access through Pod Identity. The point is to run the system on Kubernetes the way a team would, and to move it there from ECS without dropping a scan.

Constraints carried over from ADR 0014: cheap, nearly free to create and destroy, no NAT gateway, nothing open to the internet that doesn't have to be, no secrets in Terraform state, and no apply without the owner's approval.

## Decision

**EKS runs next to ECS in the same Terraform, off unless `enable_eks`.** Both share the VPC, the queue, the database and the load balancer. ECS stays the default and the fallback.

**ingest-api moves by weight, not by DNS.** The load balancer gets a second target group for the EKS pods. Its listener forwards to both by `ingest_weights` (`{ ecs = 100, eks = 0 }` by default). The cutover is 100/0, then 90/10, then 0/100. Rollback is the reverse, in one apply, with no DNS TTL to wait out. The edges never see a change: `INGEST_URL`, the drills' Toxiproxy upstream and Terraform's outputs stay as they are.

The EKS pods join that target group through a **TargetGroupBinding** (the AWS Load Balancer Controller's resource), found by name, not an Ingress. Terraform owns the load balancer, so there's one load balancer, one set of security groups and one place for the weights. An Ingress would create a second load balancer that Terraform doesn't know about.

**event-processor moves by replica count.** It takes no traffic, so there's nothing to weigh. Two processors on one queue are safe: writes are idempotent (ADR 0001, 0004) and alert checks take an advisory lock (SPEC 6.5). Scale EKS to 1, then ECS to 0. It moves last (step 3), because the drills reach RDS through ECS Exec on the ECS processor until `scripts/lib/cloud.sh` learns to use `kubectl port-forward`.

| Choice | Instead of | Why |
|---|---|---|
| One managed node group, 2 × `t4g.medium` (ARM64), on-demand | EKS Auto Mode; Fargate profiles | The parts a team operates (the load balancer controller, Pod Identity, the CNI) stay visible. ARM64 like the Fargate tasks, so the images are the same. |
| Nodes in the public subnets with public IPs, no NAT gateway | Private subnets + NAT | ADR 0014's saving ($33/month). The cluster security group admits nothing from the internet. |
| Pod Identity, one role per service account, reusing the ECS task roles' policy documents | IRSA; the node role | No OIDC provider per cluster, and each service keeps exactly its ECS permissions. |
| Nodes with IMDSv2 and a hop limit of 1 | The default | A pod can't reach instance metadata, so it can't borrow the node's role. |
| Network policies (VPC CNI's agent) | Security groups for pods | t4g instances can't give pods their own security groups (no trunk interface). The policies do what the ECS security groups do: nothing reaches event-processor, ingest-api takes 8080 from the VPC and can't reach Postgres, only the processor reaches Postgres. |
| Config and secrets written into the cluster by `scripts/eks-bootstrap.sh`, from Terraform's outputs, SSM and Secrets Manager | Secrets Store CSI driver; External Secrets | Nothing more to install, and the values go from the AWS CLI to kubectl without being printed. The chart holds no environment values and no secrets. |
| A deploy workflow that assumes its role through GitHub's OIDC provider, only from the `aws-test` environment | AWS keys in GitHub secrets | No long-lived keys. The environment's required reviewers are the approval gate. |
| The deployer's Kubernetes access is a group bound to a Role in the `site-sync` namespace | An EKS access policy | Access policies can't grant TargetGroupBinding, and this keeps the deployer out of every other namespace. Helm keeps its history in ConfigMaps, so the role needs no access to Secrets. |
| Upgrade policy `STANDARD` | The default (extended support) | At the end of standard support the cluster upgrades rather than moving to $0.60/hour. |

Deploys roll ingest-api one pod at a time with `maxUnavailable: 0`, and the namespace's readiness gate holds each new pod out of Ready until the load balancer itself calls it healthy. A stopping pod sleeps 35s in `preStop` while the target group drains it (30s). ingest-api scales on CPU (2 to 4 pods); the processor stays at one.

## Rollout

1. **Step 1 (this ADR):** Terraform, chart, bootstrap script and deploy workflow, checked by CI. Nothing applied.
2. **Step 2, ingest-api:** apply with `enable_eks`, bootstrap, deploy. With the weights at 100/0, check that the EKS target group shows healthy pods. Then 90/10 and 0/100, running `CLOUD=aws scripts/drill-outage.sh` at each. Then rehearse the rollback (100/0) during a drill. Verify on the way: Pod Identity credentials through the Micronaut AWS client, and kubelet probes with the default-deny policy.
3. **Step 3, event-processor and the drills:** `cloud.sh` gets a `CLOUD=aws` path through `kubectl port-forward` (a small forwarding pod for RDS), and `fleet-rehearsal.sh` restarts ingest-api with `kubectl rollout restart` after it changes the known sites (it does `ecs update-service --force-new-deployment` today). Then move the processor and rerun scenario 1 of the scale test, which also answers #27 a third way: does ingest-api scale out on CPU before it runs out of memory?

## Results (2026-12-11, us-east-1)

- **Step 2, ingest-api:** the outage drill passed at 100/0 (ECS), 90/10 and 0/100, and with a rollback from 0/100 to 100/0 applied during the cut. Each time, Site A caught up within 67s of reconnecting and all 20 SKUs matched. The load balancer's request counts show the split taking effect. Pod Identity and the default-deny network policies worked as designed; kubelet probes weren't affected.
- **Step 3, event-processor:** moved by setting ECS's count to 0. The drill, now reaching RDS through a socat pod and `kubectl port-forward`, passed.
- **Scale-test scenario 1 on EKS** (200 sites, 1 scan/s each, 15 minutes): 179,490 scans acknowledged and stored, none lost, nothing in the DLQ. The oldest queue message stayed at or under 1s (ECS: 111s), and peak queue depth was 1,489 (ECS: 13,198). The processor isn't capped on EKS (a 250m request, no CPU limit; median 202m, peak 489m), so this isn't a like-for-like comparison with ECS's 0.25 vCPU.
- **#27, a third way:** ingest-api scaled out on CPU before memory ran short. CPU reached 188% of its request when scanning started and the autoscaler went from 2 to 4 pods within about 36s; memory peaked at 247 Mi of 512 Mi, with no restarts.

Found on the way, fixed in the same PR:
- The deploy role trusted only GitHub's classic OIDC subject (`repo:owner/repo`); this repository's tokens carry the immutable form (`repo:owner@id/repo@id`). The trust policy accepts both (`github_immutable_subject_prefix`).
- The image scan check: buildx's provenance attestation made each tag an image index, which ECR's basic scan doesn't cover, and the check ran before the scan existed. Images are pushed with `--provenance=false`, and the check waits for the scan to appear.
- Helm 4 creates test pods with a server-side apply, so the deployer's Role needs `patch` on pods. A failed smoke test on a first install has no revision to roll back to; the workflow now says so instead of failing again.
- The drills' SSM tunnel plugin outlived each drill and kept the port; `kubectl port-forward` ends whenever the network blips, so the drills restart it.
- One `tf apply` of the whole environment outlasts the 15-minute credentials `aws login` hands to the Terraform container (EKS and RDS take longer). If it stops with `ExpiredToken`, wait for the resources with the AWS CLI, `terraform untaint` them, and apply again.

## What we'd change for production

This design is for a test environment that's up a few hours at a time. These are the choices that are fine there and that we'd revisit for anything long-lived, most important first.

| Today | For production | Why it matters |
|---|---|---|
| Public Kubernetes API endpoint (`0.0.0.0/0`), so GitHub-hosted runners can deploy | A private endpoint, with deploys from a self-hosted runner in the VPC (or GitHub's larger runners with fixed IPs, allow-listed) | Every request needs IAM credentials and an access entry, so it's a locked door, not an open one. But a stolen credential or an EKS flaw is reachable from anywhere, and it's the first thing a security review flags. |
| Secrets copied into Kubernetes by `eks-bootstrap.sh` | External Secrets Operator (or the Secrets Store CSI driver) syncing from Secrets Manager | The copies go stale. RDS rotates its password every 7 days, and a cluster left up longer stops writing to the database until someone reruns the script. |
| Pods share the nodes' security group; network policies keep services apart | Security groups for pods (needs instance types with trunk interfaces), with the network policies kept as a second layer | If the policy agent stops, separation is gone at the network level. Production wants two independent layers. |
| Nodes in public subnets with public IPs, no NAT gateway | Private subnets with a NAT gateway or VPC endpoints for ECR, STS, SQS and the rest | The security group admits nothing from the internet, so this is mostly appearance, but it's one misconfigured rule away from exposure, and auditors expect private nodes. |
| One node group, 2 nodes, on-demand | Nodes across three availability zones, Karpenter or Cluster Autoscaler, and Spot for spare capacity | Two nodes can't survive losing a zone during a deploy, and nothing adds nodes when the pod autoscaler wants more. |
| One event-processor replica | Two or more (safe already: idempotent writes and the alert advisory lock) | One pod is a single point of delay: if it's rescheduled, scans queue up until it's back. |
| ECS and EKS both running during the cutover | Retire one once the other has carried full traffic through a drill and a rollback | Two live copies double the cost and make "which one is serving?" a question someone has to answer during an incident. |
| Images gated only on critical ECR findings | Also sign images and verify the signature at admission | Proves what's running is what CI built. |

## Alternatives considered

- **Replace ECS with EKS.** Simpler Terraform, but no fallback, and no way to compare the two on the same queue and database.
- **An Ingress and its own load balancer.** The most common setup, but traffic would move by DNS (slow to roll back, and the edges hold the address), and the drills would need a second upstream.
- **A separate Terraform root for EKS.** It would have to read the VPC, queue and database from the first one's state, and the weights would span two applies.

## Consequences

- **Cost:** about $0.17/hour while EKS is up: $0.10 for the control plane and about $0.07 for the two nodes, on top of ADR 0014's environment. That's about $4 a day, so raise `budget_limit_usd` for a long session, and destroy when done.
- **Cost:** the Kubernetes API endpoint is public. GitHub-hosted runners have no fixed addresses, so the deploy workflow needs `eks_api_cidrs = ["0.0.0.0/0"]`. Every request still needs IAM credentials and an access entry. Narrow it when deploying by hand.
- **Cost:** pods share the nodes' security group, so the separation between services rests on the network policies. If the policy agent isn't running, ingest-api pods can reach Postgres at the network level (they still have no password).
- **Cost:** Kubernetes Secrets are copies. When RDS rotates its password (every 7 days by default) or the fleet rehearsal changes `ingest-extra-config`, rerun `scripts/eks-bootstrap.sh --secrets-only` and restart the deployments. On ECS, a new task reads them itself.
- **Cost:** anyone who can create pods in the namespace can mount its Secrets, the deployer included. Its role is reachable only through the approved GitHub environment.
- **Cost:** two places run the same services while both are up. The weights and replica counts are the switch, and both are visible in `terraform output ingest_weights` and `kubectl get deploy`.
- The load balancer controller's IAM policy is vendored for its version (`infra/terraform/policies/aws-load-balancer-controller-v3.7.1.json`). Upgrading the controller means replacing that file in the same change.
