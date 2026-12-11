# The cloud side of the drills (SPEC 7.1), sourced by drill-outage.sh and fleet-rehearsal.sh.
#
#   CLOUD=local (default): the compose stack (docker compose exec into postgres and localstack).
#   CLOUD=aws:             the infra/terraform environment. Addresses come from Terraform's
#                          outputs; Postgres is reached through a port forward, as the read-only
#                          drill_reader role with a 15-minute IAM token; queue depth comes from SQS.
#                          Needs AWS credentials (e.g. AWS_PROFILE=site-sync after `aws login`).
#
# The port forward goes through wherever event-processor runs (ADR 0015): ECS Exec into its ECS
# task while it has one (needs the Session Manager plugin), otherwise `kubectl port-forward` to a
# short-lived socat pod in the EKS cluster (needs kubectl and the site-sync-eks context that
# scripts/eks-bootstrap.sh sets). The pod and its network policy are deleted by cloud_close.
#
# Call cloud_init first and cloud_close on exit. Then:
#   cloud_psql [psql args]     psql -At with ON_ERROR_STOP; stdin passes through
#   cloud_queue_messages       visible + in-flight messages on the event queue
#   cloud_ingest_upstream      host:port for a Toxiproxy proxy in front of ingest-api
#   cloud_ingest_host          the load balancer's host name (aws), or "local"
#   cloud_site_ids             ingest-api's known sites in AWS, comma-separated (aws)
#   cloud_restart_ingest       restart ingest-api wherever it runs, so it rereads ingest-extra-config (aws)
CLOUD=${CLOUD:-local}
cloud_tunnel_pid=""
cloud_tunnel_port=${CLOUD_DB_PORT:-15432}
cloud_forwarder=""
cloud_eks_context=${CLOUD_EKS_CONTEXT:-site-sync-eks}
cloud_eks_namespace=site-sync
# alpine/socat 1.8.1.3, pinned by digest (multi-arch; the nodes are ARM64).
cloud_socat_image=alpine/socat@sha256:0e7fa20211dba39c1759e602901c4b0121a17ab626cdce7f2c001ad73a5f6771

cloud_log() { printf '[cloud %s] %s\n' "$(date +%H:%M:%S)" "$*" >&2; }

cloud_init() {
  case $CLOUD in
    local) return 0 ;;
    aws) ;;
    *) cloud_log "CLOUD must be local or aws, not '$CLOUD'"; return 1 ;;
  esac
  command -v aws >/dev/null || { cloud_log "the AWS CLI isn't installed"; return 1; }

  local outputs
  outputs=$(docker run --rm -v "$PWD/infra/terraform":/w -w /w hashicorp/terraform:1.17.1 output -json) ||
    { cloud_log "couldn't read Terraform's outputs; has infra/terraform been applied?"; return 1; }
  _tf() { python3 -c 'import json,sys; print(json.load(sys.stdin)[sys.argv[1]]["value"])' "$1" <<<"$outputs"; }
  cloud_region=$(_tf region)
  cloud_cluster=$(_tf cluster_name)
  cloud_queue_url=$(_tf queue_url)
  cloud_db_host=$(_tf database_host)
  cloud_ingest=$(_tf ingest_host)
  cloud_ingest_config_arn=$(_tf ingest_config_secret_arn)
  cloud_eks_cluster=$(_tf eks_cluster_name)
  [[ $cloud_eks_cluster == None ]] && cloud_eks_cluster=""
  cloud_vpc_cidr=$(_tf vpc_cidr)
  cloud_site_ids=$(python3 -c 'import json,sys; print(",".join(json.load(sys.stdin)["site_ids"]["value"]))' <<<"$outputs")

  cloud_aws sts get-caller-identity >/dev/null ||
    { cloud_log "no working AWS credentials: run 'aws login --profile site-sync' and export AWS_PROFILE=site-sync"; return 1; }

  mkdir -p build
  local task
  task=$(cloud_aws ecs list-tasks --cluster "$cloud_cluster" --service-name event-processor \
    --desired-status RUNNING --query 'taskArns[0]' --output text)
  if [[ $task == arn:* ]]; then
    cloud_forward_ecs "$task" || return 1
  elif [[ -n $cloud_eks_cluster ]]; then
    cloud_forward_eks || return 1
  else
    cloud_log "no running event-processor task to forward through, and no EKS cluster"; return 1
  fi
  local _
  for _ in $(seq 1 30); do
    nc -z 127.0.0.1 "$cloud_tunnel_port" 2>/dev/null && break
    kill -0 "$cloud_tunnel_pid" 2>/dev/null || { cat build/cloud-tunnel.log >&2; cloud_log "the port forward exited"; return 1; }
    sleep 1
  done
  cloud_psql -c 'SELECT 1' >/dev/null || { cloud_log "can't query RDS as drill_reader through the port forward"; return 1; }
}

# ECS Exec into the processor's task, which can reach RDS (its security group allows it).
cloud_forward_ecs() {
  local task=$1 runtime target
  command -v session-manager-plugin >/dev/null ||
    { cloud_log "the Session Manager plugin isn't installed: brew install --cask session-manager-plugin"; return 1; }
  runtime=$(cloud_aws ecs describe-tasks --cluster "$cloud_cluster" --tasks "$task" \
    --query 'tasks[0].containers[?name==`event-processor`].runtimeId | [0]' --output text)
  target="ecs:${cloud_cluster}_${task##*/}_${runtime}"
  cloud_log "Forwarding localhost:$cloud_tunnel_port to RDS through event-processor (ECS Exec)"
  cloud_aws ssm start-session --target "$target" --document-name AWS-StartPortForwardingSessionToRemoteHost \
    --parameters "{\"host\":[\"$cloud_db_host\"],\"portNumber\":[\"5432\"],\"localPortNumber\":[\"$cloud_tunnel_port\"]}" \
    >build/cloud-tunnel.log 2>&1 &
  cloud_tunnel_pid=$!
}

cloud_kubectl() { kubectl --context "$cloud_eks_context" -n "$cloud_eks_namespace" "$@"; }

# A socat pod that relays to RDS, and a policy that lets only it through the namespace's
# default-deny to Postgres (deploy/helm/site-sync/templates/networkpolicy.yaml). It meets the
# namespace's "restricted" Pod Security level. kubectl port-forward reaches it through the kubelet,
# which network policies don't filter.
cloud_forward_eks() {
  command -v kubectl >/dev/null || { cloud_log "kubectl isn't installed"; return 1; }
  cloud_kubectl get namespace "$cloud_eks_namespace" >/dev/null 2>&1 ||
    { cloud_log "no kubectl context $cloud_eks_context: run scripts/eks-bootstrap.sh"; return 1; }
  cloud_forwarder=drill-db-forward
  cloud_log "Forwarding localhost:$cloud_tunnel_port to RDS through a socat pod in EKS"
  cloud_kubectl delete pod "$cloud_forwarder" --ignore-not-found --wait >/dev/null
  cloud_kubectl apply -f - >/dev/null <<YAML || { cloud_log "couldn't create the forwarding pod"; return 1; }
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: $cloud_forwarder
spec:
  podSelector:
    matchLabels:
      app.kubernetes.io/name: $cloud_forwarder
  policyTypes: [Egress]
  egress:
    - to:
        - ipBlock:
            cidr: $cloud_vpc_cidr
      ports:
        - { protocol: TCP, port: 5432 }
---
apiVersion: v1
kind: Pod
metadata:
  name: $cloud_forwarder
  labels:
    app.kubernetes.io/name: $cloud_forwarder
spec:
  automountServiceAccountToken: false
  restartPolicy: Never
  activeDeadlineSeconds: 14400
  securityContext:
    runAsNonRoot: true
    runAsUser: 65534
    seccompProfile: { type: RuntimeDefault }
  containers:
    - name: socat
      image: $cloud_socat_image
      args: ["TCP-LISTEN:5432,fork,reuseaddr", "TCP:$cloud_db_host:5432"]
      ports:
        - containerPort: 5432
      resources:
        requests: { cpu: 10m, memory: 16Mi }
        limits: { memory: 64Mi }
      securityContext:
        allowPrivilegeEscalation: false
        readOnlyRootFilesystem: true
        capabilities: { drop: [ALL] }
YAML
  cloud_kubectl wait --for=condition=Ready "pod/$cloud_forwarder" --timeout=120s >/dev/null ||
    { cloud_kubectl describe pod "$cloud_forwarder" >&2; cloud_log "the forwarding pod didn't start"; return 1; }
  cloud_eks_port_forward
}

cloud_eks_port_forward() {
  # exec, so $! is kubectl itself and not a subshell around it.
  (exec kubectl --context "$cloud_eks_context" -n "$cloud_eks_namespace" port-forward "pod/$cloud_forwarder" \
    "$cloud_tunnel_port:5432" >>build/cloud-tunnel.log 2>&1) &
  cloud_tunnel_pid=$!
}

# kubectl port-forward is one stream through the Kubernetes API, and it ends when the network
# blips (an address change, a dropped Wi-Fi link). The pod keeps running, so start a new stream.
cloud_eks_tunnel_alive() {
  [[ -z $cloud_forwarder ]] && return 0
  nc -z 127.0.0.1 "$cloud_tunnel_port" 2>/dev/null && return 0
  cloud_log "The port forward dropped; starting it again"
  kill "$cloud_tunnel_pid" 2>/dev/null || true
  cloud_eks_port_forward
  local _
  for _ in $(seq 1 30); do
    nc -z 127.0.0.1 "$cloud_tunnel_port" 2>/dev/null && return 0
    sleep 1
  done
  cloud_log "couldn't restart the port forward"; return 1
}

cloud_close() {
  if [[ -n $cloud_tunnel_pid ]]; then
    kill "$cloud_tunnel_pid" 2>/dev/null || true
    # The CLI's session-manager-plugin outlives it (it's reparented, not a child we can find), and
    # would keep the port, so the next drill's tunnel couldn't bind it: stop whatever listens there.
    lsof -t -iTCP:"$cloud_tunnel_port" -sTCP:LISTEN 2>/dev/null | xargs kill 2>/dev/null || true
  fi
  cloud_tunnel_pid=""
  if [[ -n $cloud_forwarder ]]; then
    cloud_kubectl delete pod,networkpolicy "$cloud_forwarder" --ignore-not-found --wait=false >/dev/null 2>&1 || true
    cloud_forwarder=""
  fi
}

cloud_aws() { aws --region "$cloud_region" "$@"; }

cloud_psql() {
  if [[ $CLOUD == local ]]; then
    docker compose exec -T postgres psql -U sitesync -d sitesync -At -v ON_ERROR_STOP=1 "$@"
    return
  fi
  cloud_eks_tunnel_alive || return 1
  # The token is a password for 15 minutes; it goes to psql through the environment, not argv.
  PGPASSWORD=$(cloud_aws rds generate-db-auth-token --hostname "$cloud_db_host" --port 5432 --username drill_reader) \
    docker run --rm -i -e PGPASSWORD postgres:16-alpine \
    psql "host=host.docker.internal port=$cloud_tunnel_port dbname=sitesync user=drill_reader sslmode=require" \
    -At -v ON_ERROR_STOP=1 "$@"
}

cloud_queue_messages() {
  local attributes=(--attribute-names ApproximateNumberOfMessages ApproximateNumberOfMessagesNotVisible
    --query 'Attributes.[ApproximateNumberOfMessages,ApproximateNumberOfMessagesNotVisible]' --output text)
  if [[ $CLOUD == local ]]; then
    docker compose exec -T localstack awslocal sqs get-queue-attributes \
      --queue-url http://localhost:4566/000000000000/inventory-events "${attributes[@]}"
  else
    cloud_aws sqs get-queue-attributes --queue-url "$cloud_queue_url" "${attributes[@]}"
  fi | awk '{ print $1 + $2 }'
}

# Sites reach ingest-api over HTTPS with their certificates: locally on 8443, in AWS through the
# load balancer's 443 (mutual TLS, SPEC 7.1).
cloud_ingest_upstream() {
  if [[ $CLOUD == local ]]; then echo ingest-api:8443
  else echo "$cloud_ingest:443"; fi
}
cloud_ingest_host() { [[ $CLOUD == local ]] && echo local || echo "$cloud_ingest"; }

# ingest-api reads the ingest-extra-config secret when it starts. On ECS a new task reads it
# itself; on EKS the Kubernetes Secret is a copy (ADR 0015), so it's copied again first. Both
# restart when both run: while traffic is split, either may serve a site.
cloud_restart_ingest() {
  local ecs_count
  ecs_count=$(cloud_aws ecs describe-services --cluster "$cloud_cluster" --services ingest-api \
    --query 'services[0].desiredCount' --output text)
  if [[ $ecs_count =~ ^[1-9] ]]; then
    cloud_log "Restarting ingest-api on ECS"
    cloud_aws ecs update-service --cluster "$cloud_cluster" --service ingest-api --force-new-deployment >/dev/null
    cloud_aws ecs wait services-stable --cluster "$cloud_cluster" --services ingest-api || return 1
  fi
  if [[ -n $cloud_eks_cluster ]]; then
    cloud_log "Copying ingest-extra-config into EKS and restarting ingest-api there"
    scripts/eks-bootstrap.sh --secrets-only >/dev/null || return 1
    cloud_kubectl rollout restart deploy/ingest-api >/dev/null
    cloud_kubectl rollout status deploy/ingest-api --timeout=10m >/dev/null || return 1
  fi
}
