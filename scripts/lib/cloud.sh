# The cloud side of the drills (SPEC 7.1), sourced by drill-outage.sh and fleet-rehearsal.sh.
#
#   CLOUD=local (default): the compose stack (docker compose exec into postgres and localstack).
#   CLOUD=aws:             the infra/terraform environment. Addresses come from Terraform's
#                          outputs; Postgres is reached through an ECS Exec port forward, as the
#                          read-only drill_reader role with a 15-minute IAM token; queue depth
#                          comes from SQS. Needs AWS credentials (e.g. AWS_PROFILE=site-sync after
#                          `aws login`) and the Session Manager plugin.
#
# Call cloud_init first and cloud_close on exit. Then:
#   cloud_psql [psql args]     psql -At with ON_ERROR_STOP; stdin passes through
#   cloud_queue_messages       visible + in-flight messages on the event queue
#   cloud_ingest_upstream      host:port for a Toxiproxy proxy in front of ingest-api
#   cloud_ingest_host          the load balancer's host name (aws), or "local"
#   cloud_mtls                 yes if the load balancer requires site certificates (aws), else no
CLOUD=${CLOUD:-local}
cloud_tunnel_pid=""
cloud_tunnel_port=${CLOUD_DB_PORT:-15432}

cloud_log() { printf '[cloud %s] %s\n' "$(date +%H:%M:%S)" "$*" >&2; }

cloud_init() {
  case $CLOUD in
    local) return 0 ;;
    aws) ;;
    *) cloud_log "CLOUD must be local or aws, not '$CLOUD'"; return 1 ;;
  esac
  command -v aws >/dev/null || { cloud_log "the AWS CLI isn't installed"; return 1; }
  command -v session-manager-plugin >/dev/null ||
    { cloud_log "the Session Manager plugin isn't installed: brew install --cask session-manager-plugin"; return 1; }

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
  [[ $(_tf ingest_mtls) == True ]] && cloud_mtls_on=yes || cloud_mtls_on=no

  cloud_aws sts get-caller-identity >/dev/null ||
    { cloud_log "no working AWS credentials: run 'aws login --profile site-sync' and export AWS_PROFILE=site-sync"; return 1; }

  local task runtime target
  task=$(cloud_aws ecs list-tasks --cluster "$cloud_cluster" --service-name event-processor \
    --desired-status RUNNING --query 'taskArns[0]' --output text)
  [[ $task == arn:* ]] || { cloud_log "no running event-processor task to forward through"; return 1; }
  runtime=$(cloud_aws ecs describe-tasks --cluster "$cloud_cluster" --tasks "$task" \
    --query 'tasks[0].containers[?name==`event-processor`].runtimeId | [0]' --output text)
  target="ecs:${cloud_cluster}_${task##*/}_${runtime}"

  cloud_log "Forwarding localhost:$cloud_tunnel_port to RDS through event-processor (ECS Exec)"
  mkdir -p build
  cloud_aws ssm start-session --target "$target" --document-name AWS-StartPortForwardingSessionToRemoteHost \
    --parameters "{\"host\":[\"$cloud_db_host\"],\"portNumber\":[\"5432\"],\"localPortNumber\":[\"$cloud_tunnel_port\"]}" \
    >build/cloud-tunnel.log 2>&1 &
  cloud_tunnel_pid=$!
  local _
  for _ in $(seq 1 30); do
    nc -z 127.0.0.1 "$cloud_tunnel_port" 2>/dev/null && break
    kill -0 "$cloud_tunnel_pid" 2>/dev/null || { cat build/cloud-tunnel.log >&2; cloud_log "the port forward exited"; return 1; }
    sleep 1
  done
  cloud_psql -c 'SELECT 1' >/dev/null || { cloud_log "can't query RDS as drill_reader through the port forward"; return 1; }
}

cloud_close() {
  [[ -n $cloud_tunnel_pid ]] && kill "$cloud_tunnel_pid" 2>/dev/null || true
  cloud_tunnel_pid=""
}

cloud_aws() { aws --region "$cloud_region" "$@"; }

cloud_psql() {
  if [[ $CLOUD == local ]]; then
    docker compose exec -T postgres psql -U sitesync -d sitesync -At -v ON_ERROR_STOP=1 "$@"
    return
  fi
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

# With site certificates the load balancer listens on 443 (HTTPS with mutual TLS), else on 80.
cloud_ingest_upstream() {
  if [[ $CLOUD == local ]]; then echo ingest-api:8080
  elif [[ $(cloud_mtls) == yes ]]; then echo "$cloud_ingest:443"
  else echo "$cloud_ingest:80"; fi
}
cloud_ingest_host() { [[ $CLOUD == local ]] && echo local || echo "$cloud_ingest"; }
cloud_mtls() { [[ $CLOUD == aws ]] && echo "${cloud_mtls_on:-no}" || echo no; }
