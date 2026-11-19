#!/usr/bin/env bash
# Crash drill (SPEC section 7). With the stack running (docker compose up -d --build):
#   1. several scanners send scans to Site A continuously, logging every scan the edge-agent acknowledged;
#   2. Site A's edge-agent is force-killed (SIGKILL: no shutdown, like pulling the plug) at a random moment,
#      restarted, and killed again, CRASHES times;
#   3. scanning stops; wait until Site A's outbox is empty and the processor has drained the queue;
#   4. check that:
#      - every scan Site A acknowledged reached the cloud,
#      - no siteSeq was acknowledged twice,
#      - the processor saw no reused siteSeq,
#      - Site A's local on-hand matches the cloud's inventory_level for every SKU,
#      - the cloud has no gap for Site A.
# Prints PASS (exit 0) or FAIL (exit 1), listing every check that failed.
#
# A scan whose request was cut off by the kill got no answer, so it may or may not have been recorded.
# Either is fine. Only acknowledged scans must survive.
#
# Environment: CRASHES (default 20), SCANNERS (parallel scan loops, default 4), LOAD_SKUS (default 20),
# CATCHUP_TIMEOUT (default 180), SITE_A_URL (default http://localhost:8081).
set -euo pipefail
cd "$(dirname "$0")/.."

crashes=${CRASHES:-20}
scanners=${SCANNERS:-4}
skus=${LOAD_SKUS:-20}
catchup_timeout=${CATCHUP_TIMEOUT:-180}
site_a=${SITE_A_URL:-http://localhost:8081}
work=$(mktemp -d)
scanner_pids=()
problems=()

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

log()  { printf '[crash %s] %s\n' "$(date +%H:%M:%S)" "$*"; }
fail() { log "$*"; echo "FAIL"; exit 1; }

site_a_unsent() {
  edge_curl -sf "$site_a/sync/status" | sed -E 's/.*"unsent":([0-9]+).*/\1/'
}
queue_messages() { # visible + in flight on the main queue
  docker compose exec -T localstack awslocal sqs get-queue-attributes \
    --queue-url http://localhost:4566/000000000000/inventory-events \
    --attribute-names ApproximateNumberOfMessages ApproximateNumberOfMessagesNotVisible \
    --query 'Attributes.[ApproximateNumberOfMessages,ApproximateNumberOfMessagesNotVisible]' --output text |
    awk '{ print $1 + $2 }'
}
psql_query() {
  docker compose exec -T postgres psql -U sitesync -d sitesync -At -v ON_ERROR_STOP=1 "$@"
}
wait_until() { # wait_until <description> <timeout seconds> <command...>; returns 1 on timeout
  local what=$1 timeout=$2; shift 2
  local deadline=$((SECONDS + timeout))
  until "$@" >/dev/null 2>&1; do
    if (( SECONDS >= deadline )); then log "  timed out after ${timeout}s waiting for: $what"; return 1; fi
    sleep 1
  done
}
is_zero() { [[ "$("$@")" == 0 ]]; }

# One scanner: scans at Site A until killed, appending "<siteSeq> <eventId>" for every 200 it gets.
scanner() {
  local acked=$1 roll type body response
  while true; do
    roll=$((RANDOM % 10))
    if   (( roll < 5 )); then type=RECEIVED
    elif (( roll < 9 )); then type=SOLD
    else                      type=COUNTED
    fi
    body="{\"sku\":\"SKU-$((RANDOM % skus + 1))\",\"type\":\"$type\",\"quantity\":$((RANDOM % 30))}"
    if response=$(edge_curl -sf --max-time 5 -X POST "$site_a/scans" -H 'content-type: application/json' -d "$body"); then
      sed -E 's/.*"eventId":"([^"]+)".*"siteSeq":([0-9]+).*/\2 \1/' <<<"$response" >>"$acked"
    else
      sleep 0.2 # the agent is down or restarting
    fi
  done
}
stop_scanners() {
  (( ${#scanner_pids[@]} )) && kill "${scanner_pids[@]}" 2>/dev/null || true
  (( ${#scanner_pids[@]} )) && wait "${scanner_pids[@]}" 2>/dev/null || true
  scanner_pids=()
}
cleanup() {
  stop_scanners
  docker start "$container" >/dev/null 2>&1 || true # never leave Site A down
  rm -rf "$work"
}

container=$(docker compose ps -q edge-site-a)
[[ -n $container ]] || fail "edge-site-a isn't running; start the stack with docker compose up -d --build"
trap cleanup EXIT

log "Waiting for the stack"
wait_until "Site A edge-agent" 180 edge_curl -sf "$site_a/sync/status" || fail "Site A never came up"
wait_until "Site A synced before the drill" 120 is_zero site_a_unsent || fail "Site A has a backlog before the drill"
started_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)

log "Scanning at Site A with $scanners scanners"
for i in $(seq "$scanners"); do
  : >"$work/acked.$i"
  scanner "$work/acked.$i" &
  scanner_pids+=($!)
done

for n in $(seq "$crashes"); do
  sleep "$((RANDOM % 3 + 1)).$((RANDOM % 10))" # let scans and syncs run for 1-4s
  before=$(cat "$work"/acked.* | wc -l | tr -d ' ')
  docker kill -s KILL "$container" >/dev/null
  log "  crash $n/$crashes: killed Site A after $before acknowledged scans; restarting"
  docker start "$container" >/dev/null
  wait_until "Site A to restart" 120 edge_curl -sf "$site_a/sync/status" || fail "Site A didn't come back after crash $n"
done
sleep 3

log "Stopping the scans"
stop_scanners
sort -n "$work"/acked.* >"$work/acked"
acked=$(wc -l <"$work/acked" | tr -d ' ')
(( acked > 0 )) || fail "no scans were acknowledged"

log "Waiting for Site A to sync and the processor to catch up"
wait_until "Site A outbox empty" "$catchup_timeout" is_zero site_a_unsent || problems+=("Site A's outbox never emptied")
wait_until "event queue drained" "$catchup_timeout" is_zero queue_messages || problems+=("messages are stuck on the event queue")

log "Checking $acked acknowledged scans"

# Every acknowledged scan reached the cloud.
psql_query -c "SELECT event_id FROM inventory_event WHERE site_id = 'site-a'" | sort >"$work/cloud_ids"
cut -d' ' -f2 "$work/acked" | sort >"$work/acked_ids"
lost=$(comm -23 "$work/acked_ids" "$work/cloud_ids" | wc -l | tr -d ' ')
(( lost == 0 )) || problems+=("$lost acknowledged scans never reached the cloud")

# No siteSeq was acknowledged twice: a lost scan's number gets handed out again.
reused=$(cut -d' ' -f1 "$work/acked" | uniq -d | wc -l | tr -d ' ')
(( reused == 0 )) || problems+=("$reused siteSeq values were acknowledged for two different scans")

reuse_logged=$(docker compose logs --no-log-prefix --since "$started_at" event-processor 2>/dev/null | grep -c 'reused siteSeq' || true)
(( reuse_logged == 0 )) || problems+=("the processor rejected $reuse_logged messages for a reused siteSeq")

# Local and cloud agree.
local_json=$(edge_curl -sf "$site_a/inventory")
mismatches=$(psql_query -v local="$local_json" <<'SQL'
WITH local AS (
    SELECT sku, "onHand" AS on_hand FROM json_to_recordset(:'local'::json) AS t(sku text, "onHand" int)
), cloud AS (
    SELECT sku, on_hand FROM inventory_level WHERE site_id = 'site-a'
)
SELECT count(*) FROM local l FULL JOIN cloud c USING (sku) WHERE l.on_hand IS DISTINCT FROM c.on_hand;
SQL
)
(( mismatches == 0 )) || problems+=("$mismatches SKUs disagree between Site A and the cloud")

freshness=$(psql_query -c "SELECT format('complete_through_seq=%s highest=%s gap=%s', complete_through_seq, highest_seq_received, gap) FROM v_site_freshness WHERE site_id = 'site-a'")
log "  cloud: $freshness"
[[ $freshness == *"gap=0" ]] || problems+=("the cloud is missing events for Site A")

if (( ${#problems[@]} )); then
  log "Problems after $crashes crashes:"
  printf '  - %s\n' "${problems[@]}"
  echo "FAIL"
  exit 1
fi
log "Every acknowledged scan survived $crashes crashes; Site A and the cloud agree"
echo "PASS"
