#!/usr/bin/env bash
# Outage drill (SPEC section 7). With the stack running (docker compose up -d --build):
#   1. both sites scan continuously (scripts/load.sh);
#   2. Site A's link to ingest-api is cut through Toxiproxy for 2 minutes, while scanning continues;
#   3. the link is restored and scanning stops;
#   4. wait until Site A's outbox is empty and the processor has drained the queue;
#   5. compare Site A's local on-hand with the cloud's inventory_level for every SKU.
# Prints PASS (exit 0) or FAIL (exit 1).
#
# CLOUD=aws runs it against the infra/terraform environment instead (SPEC 7.1): Site A is then
# edge-site-a-aws (docker/aws/compose.aws.yml), syncing to the load balancer through its own
# Toxiproxy proxy, and the cloud checks go through scripts/lib/cloud.sh.
#
# Environment: CLOUD (local or aws), OUTAGE_SECONDS (default 120), CATCHUP_TIMEOUT (default 180),
# SITE_A_URL (default http://localhost:8081, or :8083 with CLOUD=aws), TOXIPROXY_URL (default http://localhost:8474).
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib/cloud.sh

outage_seconds=${OUTAGE_SECONDS:-120}
catchup_timeout=${CATCHUP_TIMEOUT:-180}
toxiproxy=${TOXIPROXY_URL:-http://localhost:8474}
if [[ $CLOUD == aws ]]; then
  site_a=${SITE_A_URL:-http://localhost:8083}
  proxy=site-a-aws
else
  site_a=${SITE_A_URL:-http://localhost:8081}
  proxy=site-a
fi
load_pid=

# The first device key for a site (SPEC 6.1), from the environment or .env:
# SITE_A_DEVICE_KEYS=scanner-1=<key>,scanner-2=<key> gives <key>.
device_key() {
  local var=$1 value=${!1:-}
  [[ -z $value && -f .env ]] && value=$(sed -n "s/^$var=//p" .env | tail -n 1)
  value=${value%%,*}
  value=${value#*=}
  [[ -n $value ]] || { echo "$var isn't set (see .env.example)" >&2; return 1; }
  printf '%s' "$value"
}
site_a_key=$(device_key SITE_A_DEVICE_KEYS)
edge_curl() { curl -H "Authorization: Bearer $site_a_key" "$@"; }

log()  { printf '[drill %s] %s\n' "$(date +%H:%M:%S)" "$*"; }
fail() { log "$*"; echo "FAIL"; exit 1; }
# set -e exits quietly; say where (the line number only: commands here can hold keys and tokens).
trap 'log "stopped by a failed command on line $LINENO"' ERR

toxi() { # toxi <method> <path> [json body]
  local args=(-sf -o /dev/null -X "$1" "$toxiproxy$2")
  [[ $# -ge 3 ]] && args+=(-H 'content-type: application/json' -d "$3")
  curl "${args[@]}"
}
site_a_link() { toxi POST "/proxies/$proxy" "{\"enabled\":$1}"; }
site_a_unsent() {
  edge_curl -sf "$site_a/sync/status" | sed -E 's/.*"unsent":([0-9]+).*/\1/'
}
queue_messages() { cloud_queue_messages; } # visible + in flight on the main queue
psql_query() { cloud_psql "$@"; }
wait_until() { # wait_until <description> <timeout seconds> <command...>
  local what=$1 timeout=$2; shift 2
  local deadline=$((SECONDS + timeout))
  until "$@" >/dev/null 2>&1; do
    (( SECONDS < deadline )) || fail "timed out after ${timeout}s waiting for: $what"
    sleep 2
  done
}
cleanup() {
  [[ -n $load_pid ]] && kill "$load_pid" 2>/dev/null || true
  site_a_link true 2>/dev/null || true # never leave Site A cut off
  cloud_close
}
trap cleanup EXIT
cloud_init || fail "couldn't reach the $CLOUD cloud"

if [[ $CLOUD == aws ]]; then
  compose_aws() { docker compose -f docker-compose.yml -f docker/aws/compose.aws.yml "$@"; }
  # With site certificates at the load balancer, the AWS edge presents its own (SPEC 7.1).
  if [[ $(cloud_mtls) == yes ]]; then
    export EDGE_AWS_INGEST_URL=https://toxiproxy:8668 EDGE_AWS_IDENTITY=true
    log "The load balancer requires site certificates: edge-site-a-aws presents its own"
  fi
  # A new environment (a new load balancer) has never seen this edge's sequence numbers, so the
  # edge starts empty for it. A rerun against the same environment keeps the edge's history.
  marker=build/aws-drill/edge-environment
  if [[ ! -f $marker || $(cat "$marker") != "$(cloud_ingest_host)" ]]; then
    log "New AWS environment: starting edge-site-a-aws with an empty outbox"
    compose_aws rm -sf edge-site-a-aws >/dev/null 2>&1 || true
    volume=$(docker volume ls -q --filter label=com.docker.compose.volume=edge-site-a-aws-data)
    [[ -z $volume ]] || docker volume rm "$volume" >/dev/null
  fi
  # Up first: it can recreate Toxiproxy (after a fleet rehearsal changed its config), which drops
  # proxies made through its API. The edge retries until the proxy below exists.
  compose_aws up -d --build edge-site-a-aws >/dev/null
  wait_until "Toxiproxy" 60 curl -sf "$toxiproxy/version"
  toxi DELETE "/proxies/$proxy" || true
  toxi POST /proxies "{\"name\":\"$proxy\",\"listen\":\"0.0.0.0:8668\",\"upstream\":\"$(cloud_ingest_upstream)\"}" ||
    fail "couldn't create Toxiproxy's $proxy proxy"
  mkdir -p "$(dirname "$marker")" && cloud_ingest_host >"$marker"
fi

is_zero() { [[ "$("$@")" == 0 ]]; }

log "Waiting for the stack"
wait_until "Site A edge-agent" 180 edge_curl -sf "$site_a/sync/status"
wait_until "Toxiproxy" 60 curl -sf "$toxiproxy/proxies/$proxy"
site_a_link true
wait_until "Site A synced before the drill" 120 is_zero site_a_unsent

if [[ $CLOUD == aws ]]; then
  log "Scanning at Site A (AWS)"
  SITE_A_URL=$site_a SITE_B_URL= scripts/load.sh 0 &
else
  log "Scanning at both sites"
  SITE_A_URL=$site_a scripts/load.sh 0 &
fi
load_pid=$!
sleep 10

log "Cutting Site A off from ingest-api for ${outage_seconds}s; scanning continues"
site_a_link false
outage_end=$((SECONDS + outage_seconds))
while (( SECONDS < outage_end )); do
  sleep $(( outage_end - SECONDS < 30 ? outage_end - SECONDS : 30 ))
  log "  Site A unsent: $(site_a_unsent)"
done
piled_up=$(site_a_unsent)
(( piled_up > 0 )) || fail "nothing piled up in Site A's outbox during the outage"

log "Restoring Site A's link; stopping the scans"
site_a_link true
kill "$load_pid"; wait "$load_pid" || true
load_pid=

log "Waiting for Site A to drain $piled_up+ events and the processor to catch up"
started=$SECONDS
wait_until "Site A outbox empty" "$catchup_timeout" is_zero site_a_unsent
wait_until "event queue drained" "$catchup_timeout" is_zero queue_messages
log "  caught up in $((SECONDS - started))s"

log "Comparing Site A's local on-hand with the cloud, per SKU"
local_json=$(edge_curl -sf "$site_a/inventory")
mismatches=$(psql_query -v local="$local_json" <<'SQL'
WITH local AS (
    SELECT sku, "onHand" AS on_hand FROM json_to_recordset(:'local'::json) AS t(sku text, "onHand" int)
), cloud AS (
    SELECT sku, on_hand FROM inventory_level WHERE site_id = 'site-a'
)
SELECT format('%s local=%s cloud=%s', sku, l.on_hand, c.on_hand)
FROM local l FULL JOIN cloud c USING (sku)
WHERE l.on_hand IS DISTINCT FROM c.on_hand
ORDER BY sku;
SQL
)
skus=$(psql_query -v local="$local_json" <<'SQL'
SELECT count(*) FROM json_to_recordset(:'local'::json) AS t(sku text);
SQL
)
freshness=$(psql_query -c "SELECT format('complete_through_seq=%s highest=%s gap=%s', complete_through_seq, highest_seq_received, gap) FROM v_site_freshness WHERE site_id = 'site-a'")
log "  cloud: $freshness"

if [[ -n $mismatches ]]; then
  log "Site A local and cloud disagree:"
  printf '  %s\n' "$mismatches"
  echo "FAIL"
  exit 1
fi
(( skus > 0 )) || fail "Site A has no inventory to compare"
[[ $freshness == *"gap=0" ]] || fail "the cloud is missing events for Site A: $freshness"

log "All $skus SKUs match ($piled_up events piled up during the outage)"
echo "PASS"
