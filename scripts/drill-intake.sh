#!/usr/bin/env bash
# Intake drill (SPEC 8, M8.4, M8.7.4). Needs the stack's .env; brings up intake with INTAKE_LLM=fake, so no API key.
# It runs against the intake COMPOSE_PROFILES picks (SPEC 6.9): intake-ts (the default) or intake-kotlin.
#   1. (re)starts that intake (stopping the other), ingest-api and both edges with intake on (INTAKE_URL,
#      EDGE_RECEIPTS_ENABLED=true, INTAKE_LLM=fake);
#   2. cuts Site A's link to ingest-api through Toxiproxy;
#   3. submits a packing slip for Site A; the fake model makes both its lines READY;
#   4. checks the READY receipts wait while Site A is cut off: still READY, on-hand unchanged;
#   5. restores the link and waits for both receipts to be APPLIED;
#   6. checks each receipt was applied once (on-hand rose by exactly the receipts, and the cloud
#      got exactly one event per receipt from device `intake`), and that Site A's local on-hand
#      matches the cloud's for every SKU.
# Prints PASS (exit 0) or FAIL (exit 1). The stack keeps intake on afterwards, with the fake model.
#
# Environment: COMPOSE_PROFILES (else .env's), SITE_A_URL (default http://localhost:8081), INTAKE_OPERATOR_URL (default
# http://localhost:3000), TOXIPROXY_URL (default http://localhost:8474), WAIT_TIMEOUT (default 180).
set -euo pipefail
cd "$(dirname "$0")/.."
CLOUD=local
source scripts/lib/cloud.sh

site_a=${SITE_A_URL:-http://localhost:8081}
intake=${INTAKE_OPERATOR_URL:-http://localhost:3000}
toxiproxy=${TOXIPROXY_URL:-http://localhost:8474}
wait_timeout=${WAIT_TIMEOUT:-180}

log()  { printf '[drill %s] %s\n' "$(date +%H:%M:%S)" "$*"; }
fail() { log "$*"; echo "FAIL"; exit 1; }
# set -e exits quietly; say where (the line number only: commands here can hold keys).
trap 'log "stopped by a failed command on line $LINENO"' ERR

# The first device key for Site A (SPEC 6.1), from the environment or .env.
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

site_a_link() { curl -sf -o /dev/null -X POST "$toxiproxy/proxies/site-a" -H 'content-type: application/json' -d "{\"enabled\":$1}"; }
site_a_unsent() { edge_curl -sf "$site_a/sync/status" | sed -E 's/.*"unsent":([0-9]+).*/\1/'; }
# Site A's local on-hand for a SKU; 0 if it was never scanned (404).
on_hand() {
  local body
  body=$(edge_curl -s -w '\n%{http_code}' "$site_a/inventory/$1")
  if [[ ${body##*$'\n'} == 404 ]]; then echo 0; else sed -E 's/.*"onHand":(-?[0-9]+).*/\1/' <<<"${body%$'\n'*}"; fi
}
# Receipt statuses of the document's lines, space-separated, in line order.
receipt_statuses() { curl -sf "$intake/v1/documents/$document_id" | grep -oE '"receiptStatus":"[A-Z]+"' | cut -d'"' -f4 | xargs; }
intake_events() { cloud_psql -c "SELECT count(*) FROM inventory_event WHERE site_id = 'site-a' AND device_id = 'intake'"; }
queue_messages() { cloud_queue_messages; }
is_zero() { [[ "$("$@")" == 0 ]]; }
statuses_are() { [[ "$(receipt_statuses)" == "$1" ]]; }
wait_until() { # wait_until <description> <timeout seconds> <command...>
  local what=$1 timeout=$2; shift 2
  local deadline=$((SECONDS + timeout))
  until "$@" >/dev/null 2>&1; do
    (( SECONDS < deadline )) || fail "timed out after ${timeout}s waiting for: $what"
    sleep 2
  done
}
cleanup() {
  site_a_link true 2>/dev/null || true # never leave Site A cut off
  cloud_close
}
trap cleanup EXIT
cloud_init || fail "couldn't reach the local cloud"

# Which intake: COMPOSE_PROFILES from the environment, else from .env, else intake-ts.
profiles=${COMPOSE_PROFILES-}
[[ -z $profiles && -f .env ]] && profiles=$(sed -n 's/^COMPOSE_PROFILES=//p' .env | tail -n 1)
case ",$profiles," in
  *,intake-ts,*,intake-kotlin,* | *,intake-kotlin,*,intake-ts,*) fail "COMPOSE_PROFILES names both intakes; a stack runs one (SPEC 6.9)" ;;
  *,intake-kotlin,*) intake_service=intake-kotlin other_intake=intake-ts ;;
  *) intake_service=intake-ts other_intake=intake-kotlin ;;
esac

log "Starting $intake_service, ingest-api and the edges with intake on (fake model)"
# Both intakes publish port 3000, so the other one stops first.
docker compose stop "$other_intake" >/dev/null 2>&1 || true
INTAKE_URL=http://intake-service:3001 EDGE_RECEIPTS_ENABLED=true INTAKE_LLM=fake \
  docker compose up -d --build "$intake_service" ingest-api edge-site-a edge-site-b >/dev/null 2>&1 ||
  fail "docker compose up failed"
wait_until "$intake_service" "$wait_timeout" curl -sf "$intake/health"
wait_until "Site A edge-agent" "$wait_timeout" edge_curl -sf "$site_a/sync/status"
wait_until "Toxiproxy" 60 curl -sf "$toxiproxy/proxies/site-a"
site_a_link true
wait_until "Site A synced before the drill" "$wait_timeout" is_zero site_a_unsent

gloves_before=$(on_hand SKU-75)
tape_before=$(on_hand SKU-84)
events_before=$(intake_events)

log "Cutting Site A off from ingest-api"
site_a_link false

# The fixture (intake-service/fixtures/llm/drill-site-a.json) answers for any document with this
# heading; the run line makes each run a new document, since a resubmission creates nothing.
# The text is JSON-safe as written (no quotes or backslashes); \n stays escaped for JSON.
body=$(printf '{"text":"PACKING SLIP PS-DRILL-001\\nDrill run %s\\n\\n2 case Nitrile gloves, powder-free, medium (case/10)\\n6 roll Packing tape, clear, 48 mm x 100 m\\nFreight 12.50"}' "$(date -u +%Y%m%dT%H%M%S)-$RANDOM")
log "Submitting a packing slip for Site A"
response=$(curl -sf -X POST "$intake/v1/sites/site-a/documents" -H 'content-type: application/json' -d "$body") ||
  fail "submitting the document failed"
document_id=$(grep -oE '"documentId":"[0-9a-f]{64}"' <<<"$response" | cut -d'"' -f4)
[[ -n $document_id ]] || fail "no documentId in the response"
auto=$(grep -oE '"decision":"AUTO"' <<<"$response" | wc -l | tr -d ' ')
log "  document ${document_id:0:12}…: $auto of 2 lines READY automatically"
(( auto == 2 )) || fail "expected both lines AUTO"
[[ "$(receipt_statuses)" == "READY READY" ]] || fail "expected both receipts READY, got: $(receipt_statuses)"

log "Checking the receipts wait while Site A is cut off (4 pull intervals)"
sleep 20
[[ "$(receipt_statuses)" == "READY READY" ]] || fail "receipts changed while Site A was cut off: $(receipt_statuses)"
[[ "$(on_hand SKU-75)" == "$gloves_before" && "$(on_hand SKU-84)" == "$tape_before" ]] ||
  fail "Site A's on-hand changed while it was cut off"
log "  both READY, Site A unchanged"

log "Restoring Site A's link"
site_a_link true
wait_until "both receipts APPLIED" "$wait_timeout" statuses_are "APPLIED APPLIED"
log "  both APPLIED"

# A few more pulls, so a receipt applied twice would show.
sleep 15
gloves_delta=$(( $(on_hand SKU-75) - gloves_before ))
tape_delta=$(( $(on_hand SKU-84) - tape_before ))
(( gloves_delta == 20 && tape_delta == 6 )) ||
  fail "Site A's on-hand rose by SKU-75 +$gloves_delta and SKU-84 +$tape_delta; expected +20 and +6"
log "  Site A's on-hand rose by exactly the receipts: SKU-75 +20, SKU-84 +6"

log "Waiting for Site A's events to reach the cloud"
wait_until "Site A outbox empty" "$wait_timeout" is_zero site_a_unsent
wait_until "event queue drained" "$wait_timeout" is_zero queue_messages
new_events=$(( $(intake_events) - events_before ))
(( new_events == 2 )) || fail "the cloud got $new_events events from device intake; expected 2 (one per receipt)"
log "  the cloud got one event per receipt"

log "Comparing Site A's local on-hand with the cloud, per SKU"
local_json=$(edge_curl -sf "$site_a/inventory")
mismatches=$(cloud_psql -v local="$local_json" <<'SQL'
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
if [[ -n $mismatches ]]; then
  log "Site A local and cloud disagree:"
  printf '  %s\n' "$mismatches"
  echo "FAIL"
  exit 1
fi
skus=$(grep -oE '"sku":' <<<"$local_json" | wc -l | tr -d ' ')
log "All $skus SKUs match"
echo "PASS"
