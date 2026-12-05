#!/usr/bin/env bash
# One-time (and repeatable) setup of the EKS cluster after `tf apply` with enable_eks (SPEC 7.2,
# ADR 0015). Run it from the repo root as the identity that applied Terraform, which is the
# cluster's admin:
#
#   1. points kubectl at the cluster (context site-sync-eks);
#   2. applies deploy/k8s/cluster.yaml: the site-sync namespace and the deployer's RBAC;
#   3. installs the AWS Load Balancer Controller (pinned; its IAM policy in infra/terraform/policies
#      matches this version);
#   4. writes each service's ConfigMap from Terraform's outputs;
#   5. writes each service's Secret from SSM and Secrets Manager (`--secrets-only` repeats just
#      this, after the fleet rehearsal changes ingest-extra-config or RDS rotates its password).
#
# Secret values go from the AWS CLI to kubectl through a pipe and are never printed. Afterwards,
# restart the services so they read new values: kubectl -n site-sync rollout restart deploy.
#
# Needs: the AWS CLI with credentials (as for the drills), kubectl, helm (v4), python3, and docker
# (for Terraform's outputs, as scripts/lib/cloud.sh reads them).
set -euo pipefail
cd "$(dirname "$0")/.."

LBC_CHART_VERSION=3.7.1 # keep in step with infra/terraform/policies/aws-load-balancer-controller-v*.json
namespace="site-sync"
context="site-sync-eks"

log() { printf '[eks-bootstrap %s] %s\n' "$(date +%H:%M:%S)" "$*" >&2; }

secrets_only=false
[[ ${1:-} == --secrets-only ]] && secrets_only=true

for tool in aws kubectl helm python3 docker; do
  command -v "$tool" >/dev/null || { log "$tool isn't installed"; exit 1; }
done

outputs=$(docker run --rm -v "$PWD/infra/terraform":/w -w /w hashicorp/terraform:1.17.1 output -json) ||
  { log "couldn't read Terraform's outputs; has infra/terraform been applied?"; exit 1; }
tf() { python3 -c '
import json, sys
value = json.load(sys.stdin)[sys.argv[1]]["value"]
print(" ".join(value) if isinstance(value, list) else ("" if value is None else value))' "$1" <<<"$outputs"; }

region=$(tf region)
cluster=$(tf eks_cluster_name)
[[ -n $cluster ]] || { log "no EKS cluster in Terraform's outputs: apply with enable_eks = true first"; exit 1; }
awsr() { aws --region "$region" "$@"; }
k() { kubectl --context "$context" "$@"; }

# --- 1. kubeconfig ---
log "kubectl context $context -> cluster $cluster"
awsr eks update-kubeconfig --name "$cluster" --alias "$context" >/dev/null

if ! $secrets_only; then
  # --- 2. namespace and RBAC ---
  log "Applying deploy/k8s/cluster.yaml"
  k apply -f deploy/k8s/cluster.yaml >/dev/null

  # --- 3. AWS Load Balancer Controller ---
  # Region and VPC are given, not discovered: the nodes block pods from instance metadata
  # (infra/terraform/eks.tf). Its service account's role comes from Pod Identity.
  log "Installing the AWS Load Balancer Controller $LBC_CHART_VERSION"
  helm repo add eks https://aws.github.io/eks-charts --force-update >/dev/null
  helm --kube-context "$context" upgrade --install aws-load-balancer-controller eks/aws-load-balancer-controller \
    --namespace kube-system --version "$LBC_CHART_VERSION" \
    --set clusterName="$cluster" \
    --set region="$region" \
    --set vpcId="$(tf vpc_id)" \
    --set serviceAccount.name=aws-load-balancer-controller \
    --wait --timeout 5m >/dev/null

  # --- 4. ConfigMaps: what ECS sets as plain environment (infra/terraform/ecs.tf) ---
  log "Writing the services' ConfigMaps"
  sqs_endpoint="https://sqs.$region.amazonaws.com"
  k -n "$namespace" create configmap ingest-api-config --dry-run=client -o yaml \
    --from-literal=AWS_REGION="$region" \
    --from-literal=SQS_ENDPOINT="$sqs_endpoint" \
    --from-literal=SQS_QUEUE_NAME="$(tf queue_name)" | k apply -f - >/dev/null
  k -n "$namespace" create configmap event-processor-config --dry-run=client -o yaml \
    --from-literal=AWS_REGION="$region" \
    --from-literal=SQS_ENDPOINT="$sqs_endpoint" \
    --from-literal=SQS_QUEUE_NAME="$(tf queue_name)" \
    --from-literal=SQS_DLQ_NAME="$(tf dlq_name)" \
    --from-literal=DATABASE_URL="jdbc:postgresql://$(tf database_endpoint)/$(tf database_name)?sslmode=require" \
    --from-literal=DATABASE_USER="$(tf database_user)" | k apply -f - >/dev/null
fi

# --- 5. Secrets: what ECS injects from SSM and Secrets Manager ---
# Reads each value into this script's environment and builds the Secret's YAML in python, so
# nothing reaches argv, a file, or the terminal.
apply_secret() { # name, then KEY=env-var pairs
  local name=$1; shift
  python3 - "$name" "$namespace" "$@" <<'PY' | k apply -f - >/dev/null
import base64, json, os, sys
name, namespace, pairs = sys.argv[1], sys.argv[2], sys.argv[3:]
data = {}
for pair in pairs:
    key, var = pair.split("=", 1)
    data[key] = base64.b64encode(os.environ[var].encode()).decode()
print(json.dumps({"apiVersion": "v1", "kind": "Secret", "type": "Opaque",
                  "metadata": {"name": name, "namespace": namespace}, "data": data}))
PY
}

log "Writing the services' Secrets"
pairs=()
for site in $(tf site_ids); do
  var="$(tr 'a-z-' 'A-Z_' <<<"$site")_TOKEN"
  token=$(awsr ssm get-parameter --name "/site-sync/site-tokens/$site" --with-decryption \
    --query Parameter.Value --output text)
  export "$var=$token"
  pairs+=("$var=$var")
done
MICRONAUT_APPLICATION_JSON=$(awsr secretsmanager get-secret-value --secret-id "$(tf ingest_config_secret_arn)" \
  --query SecretString --output text)
export MICRONAUT_APPLICATION_JSON
apply_secret ingest-api-secrets "${pairs[@]}" MICRONAUT_APPLICATION_JSON=MICRONAUT_APPLICATION_JSON

DATABASE_PASSWORD=$(awsr secretsmanager get-secret-value --secret-id "$(tf database_secret_arn)" \
  --query SecretString --output text | python3 -c 'import json, sys; print(json.load(sys.stdin)["password"])')
export DATABASE_PASSWORD
apply_secret event-processor-secrets DATABASE_PASSWORD=DATABASE_PASSWORD

log "Done. Next: set the aws-test environment's AWS_DEPLOY_ROLE_ARN in GitHub to $(tf github_deploy_role_arn),"
log "then run the 'Deploy to EKS' workflow. Traffic stays on ECS until ingest_weights changes."
