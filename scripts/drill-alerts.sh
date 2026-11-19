#!/usr/bin/env bash
# Alert drill (SPEC 6.5 and 7). With the stack running (docker compose up -d --build), makes each
# alert fire and then resolve:
#   1. SITE_OFFLINE: cut Site A off through Toxiproxy until it fires, then reconnect until it resolves;
#   2. SITE_GAP: send events 1 and 3 for a made-up site straight to SQS, wait for the alert, then send 2;
#   3. DLQ_NOT_EMPTY: send a poison message, wait until it's dead-lettered and the alert fires,
#      then delete it from the DLQ and wait for the alert to resolve.
# The made-up site's rows and alerts are deleted at the end. Prints PASS (exit 0) or FAIL (exit 1).
#
# The waits assume compose's short thresholds (ALERTS_OFFLINE_AFTER 45s, ALERTS_GAP_FOR 30s).
# Environment: TOXIPROXY_URL (default http://localhost:8474), ALERT_TIMEOUT (default 240).
set -euo pipefail
cd "$(dirname "$0")/.."

toxiproxy=${TOXIPROXY_URL:-http://localhost:8474}
timeout=${ALERT_TIMEOUT:-240}
drill_site=drill-alerts-site
queue=http://localhost:4566/000000000000/inventory-events
dlq=http://localhost:4566/000000000000/inventory-events-dlq
poison="drill-alerts poison $(date +%s)"

log()  { printf '[alerts %s] %s\n' "$(date +%H:%M:%S)" "$*"; }
fail() { log "$*"; echo "FAIL"; exit 1; }

site_a_link() {
  curl -sf -o /dev/null -X POST "$toxiproxy/proxies/site-a" -H 'content-type: application/json' -d "{\"enabled\":$1}"
}
psql_query() {
  docker compose exec -T postgres psql -U sitesync -d sitesync -At -v ON_ERROR_STOP=1 "$@"
}
sqs() { docker compose exec -T localstack awslocal sqs "$@"; }
wait_until() { # wait_until <description> <command...>
  local what=$1; shift
  local deadline=$((SECONDS + timeout))
  until "$@" >/dev/null 2>&1; do
    (( SECONDS < deadline )) || fail "timed out after ${timeout}s waiting for: $what"
    sleep 2
  done
}
# active <kind> <site or "">: the alert is fired and unresolved.
active() {
  [[ $(psql_query -c "SELECT count(*) FROM v_active_alerts WHERE kind = '$1' AND site_id IS NOT DISTINCT FROM NULLIF('$2', '')") == 1 ]]
}
inactive() { ! active "$@"; }
send_event() { # send_event <siteSeq>, straight to SQS as ingest-api would
  local body
  body=$(printf '{"eventId":"%s","siteId":"%s","siteSeq":%s,"sku":"SKU-DRILL","type":"RECEIVED","quantity":1,"occurredAt":"%s"}' \
    "$(uuidgen | tr 'A-Z' 'a-z')" "$drill_site" "$1" "$(date -u +%Y-%m-%dT%H:%M:%SZ)")
  sqs send-message --queue-url "$queue" --message-body "$body" \
    --message-attributes '{"kind":{"DataType":"String","StringValue":"event"}}' >/dev/null
}
delete_poison() { # receive from the DLQ and delete only the drill's poison message
  local out handle body
  out=$(sqs receive-message --queue-url "$dlq" --max-number-of-messages 10 --wait-time-seconds 1 \
    --query 'Messages[].[ReceiptHandle,Body]' --output text 2>/dev/null) || return 1
  while IFS=$'\t' read -r handle body; do
    [[ $body == "$poison" ]] && sqs delete-message --queue-url "$dlq" --receipt-handle "$handle" && return 0
  done <<<"$out"
  return 1
}
cleanup() {
  site_a_link true 2>/dev/null || true # never leave Site A cut off
  psql_query -c "DELETE FROM inventory_event WHERE site_id = '$drill_site'" \
             -c "DELETE FROM inventory_level WHERE site_id = '$drill_site'" \
             -c "DELETE FROM site_sync_state WHERE site_id = '$drill_site'" \
             -c "DELETE FROM alert WHERE site_id = '$drill_site'" >/dev/null 2>&1 || true
}
trap cleanup EXIT

log "Waiting for the stack"
wait_until "Toxiproxy" curl -sf "$toxiproxy/proxies/site-a"
wait_until "the alert table" psql_query -c "SELECT 1 FROM alert LIMIT 1"
site_a_link true
[[ $(sqs get-queue-attributes --queue-url "$dlq" --attribute-names ApproximateNumberOfMessages \
     --query Attributes.ApproximateNumberOfMessages --output text) == 0 ]] ||
  fail "the DLQ isn't empty; replay or clear it first (scripts/replay-dlq.sh), so DLQ_NOT_EMPTY can be checked"
wait_until "Site A not offline before the drill" inactive SITE_OFFLINE site-a

log "1/3 SITE_OFFLINE: cutting Site A off"
site_a_link false
wait_until "SITE_OFFLINE for site-a" active SITE_OFFLINE site-a
log "  fired; reconnecting"
site_a_link true
wait_until "SITE_OFFLINE for site-a to resolve" inactive SITE_OFFLINE site-a
log "  resolved"

log "2/3 SITE_GAP: events 1 and 3 for $drill_site"
send_event 1
send_event 3
wait_until "SITE_GAP for $drill_site" active SITE_GAP "$drill_site"
log "  fired; sending event 2"
send_event 2
wait_until "SITE_GAP for $drill_site to resolve" inactive SITE_GAP "$drill_site"
log "  resolved"

log "3/3 DLQ_NOT_EMPTY: sending a poison message (dead-lettered after 5 receives)"
sqs send-message --queue-url "$queue" --message-body "$poison" >/dev/null
wait_until "DLQ_NOT_EMPTY" active DLQ_NOT_EMPTY ""
log "  fired; deleting the poison message from the DLQ"
wait_until "the poison message deleted from the DLQ" delete_poison
wait_until "DLQ_NOT_EMPTY to resolve" inactive DLQ_NOT_EMPTY ""
log "  resolved"

echo "PASS"
