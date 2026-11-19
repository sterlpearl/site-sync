#!/usr/bin/env bash
# Scale-test rehearsal (issue #10, docs/scale-test.md) against the local compose stack.
#
#   1. generates FLEET_SITES site tokens and restarts ingest-api so it accepts them;
#   2. runs the fleet simulator (fleet-sim: one edge-agent per site in one JVM) through Toxiproxy;
#   3. after STEADY seconds of scanning, cuts the fleet's link for OUTAGE seconds, then restores
#      it while scanning continues: every site reconnects at once with a backlog;
#   4. scanning stops after DURATION seconds and the fleet drains;
#   5. checks that every fleet site is complete in the cloud (no gap, nothing left at the edge) and
#      reports catch-up time, queue depth, and processor throughput;
#   6. removes the fleet's rows from Postgres and restores ingest-api's normal configuration.
#
# Prints PASS (exit 0) or FAIL (exit 1). With the stack running (docker compose up -d --build):
#   scripts/fleet-rehearsal.sh
# Environment: FLEET_SITES (default 50), SCAN_RATE (scans/s per site, default 1), DURATION (default 300),
# STEADY (default 60), OUTAGE (default 120), DRAIN_TIMEOUT (default 600).
set -euo pipefail
cd "$(dirname "$0")/.."

sites=${FLEET_SITES:-50}
rate=${SCAN_RATE:-1}
duration=${DURATION:-300}
steady=${STEADY:-60}
outage=${OUTAGE:-120}
drain_timeout=${DRAIN_TIMEOUT:-600}
out=build/fleet-rehearsal
work=$(mktemp -d)
fleet_pid=""

log()  { printf '[fleet %s] %s\n' "$(date +%H:%M:%S)" "$*"; }
fail() { log "$*"; echo "FAIL"; exit 1; }
(( steady + outage < duration )) || fail "STEADY + OUTAGE must be shorter than DURATION"

psql_query() { docker compose exec -T postgres psql -U sitesync -d sitesync -At -v ON_ERROR_STOP=1 "$@"; }
queue_messages() { # visible + in flight on the main queue
  docker compose exec -T localstack awslocal sqs get-queue-attributes \
    --queue-url http://localhost:4566/000000000000/inventory-events \
    --attribute-names ApproximateNumberOfMessages ApproximateNumberOfMessagesNotVisible \
    --query 'Attributes.[ApproximateNumberOfMessages,ApproximateNumberOfMessagesNotVisible]' --output text |
    awk '{ print $1 + $2 }'
}
fleet_events() { psql_query -c "SELECT count(*) FROM inventory_event WHERE site_id LIKE 'fleet-%'"; }
toxi() { # toxi <method> <path> [json body]
  local args=(-sf -X "$1" "http://localhost:8474$2")
  [[ $# -ge 3 ]] && args+=(-H 'content-type: application/json' -d "$3")
  curl "${args[@]}" >/dev/null
}

cleanup() {
  [[ -n $fleet_pid ]] && docker rm -f site-sync-fleet >/dev/null 2>&1 || true
  toxi DELETE /proxies/fleet || true
  log "Removing the fleet's rows and restoring ingest-api"
  psql_query -c "DELETE FROM alert WHERE site_id LIKE 'fleet-%'; DELETE FROM inventory_level WHERE site_id LIKE 'fleet-%';
                 DELETE FROM inventory_event WHERE site_id LIKE 'fleet-%'; DELETE FROM site_sync_state WHERE site_id LIKE 'fleet-%';" >/dev/null || true
  docker compose up -d ingest-api toxiproxy >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

log "Building the fleet simulator"
./gradlew -q :fleet-sim:shadowJar
jar=$(ls fleet-sim/build/libs/*-all.jar)

log "Generating $sites site tokens (this run only)"
mkdir -p "$out"
: >"$work/tokens.txt"
printf 'ingest:\n  site-tokens:\n' >"$work/fleet-tokens.yml"
for i in $(seq -f '%03g' 1 "$sites"); do
  token=$(openssl rand -hex 24)
  echo "fleet-$i $token" >>"$work/tokens.txt"
  echo "    fleet-$i: $token" >>"$work/fleet-tokens.yml"
done
chmod 600 "$work/tokens.txt" "$work/fleet-tokens.yml"

log "Restarting ingest-api with the fleet's tokens"
FLEET_TOKENS_YML="$work/fleet-tokens.yml" docker compose -f docker-compose.yml -f docker/fleet/compose.fleet.yml \
  up -d ingest-api toxiproxy >/dev/null
toxi DELETE /proxies/fleet || true
for _ in $(seq 1 30); do toxi POST /proxies '{"name":"fleet","listen":"0.0.0.0:8670","upstream":"ingest-api:8080"}' && break; sleep 1; done
toxi GET /proxies/fleet || fail "couldn't create the fleet's Toxiproxy proxy on port 8670"
answering() { [[ $(curl -s -o /dev/null -w '%{http_code}' http://localhost:8670/health) != 000 ]]; } # any HTTP answer
for _ in $(seq 1 90); do answering && break; sleep 1; done
answering || fail "ingest-api isn't answering through Toxiproxy"
[[ $(fleet_events) == 0 ]] || fail "fleet rows already in Postgres; a previous run didn't clean up"

log "Starting $sites sites at $rate scans/s each for ${duration}s"
# In a container on the stack's network, so only Docker is needed (as for the other drills). The
# sites' SQLite files stay inside it.
network=$(docker inspect -f '{{range $name, $_ := .NetworkSettings.Networks}}{{$name}}{{end}}' "$(docker compose ps -q toxiproxy)")
docker run --rm --name site-sync-fleet --network "$network" \
  -v "$work/tokens.txt":/fleet/tokens.txt:ro -v "$PWD/$jar":/fleet/fleet.jar:ro -v "$PWD/$out":/out \
  eclipse-temurin:25-jre java --enable-native-access=ALL-UNNAMED -jar /fleet/fleet.jar \
  --tokens /fleet/tokens.txt --ingest-url http://toxiproxy:8670 --data-dir /tmp/fleet-data \
  --scan-rate "$rate" --duration "$duration" --drain-timeout "$drain_timeout" --heartbeat 10 \
  --report /out/fleet.csv >"$out/fleet.log" 2>&1 &
fleet_pid=$!
until grep -q "sites started" "$out/fleet.log"; do
  kill -0 "$fleet_pid" 2>/dev/null || { tail -n 20 "$out/fleet.log"; fail "the fleet simulator died while starting"; }
  sleep 1
done
log "  $(grep -o '[0-9]* sites started' "$out/fleet.log")"

# Cloud-side samples every 5s: queue depth and events stored, for the summary.
echo "at,queue,stored" >"$out/cloud.csv"
( while kill -0 "$fleet_pid" 2>/dev/null; do echo "$(date +%s),$(queue_messages),$(fleet_events)" >>"$out/cloud.csv"; sleep 5; done ) &

sleep "$steady"
log "Cutting the fleet's link for ${outage}s (sites keep scanning)"
toxi POST /proxies/fleet '{"enabled":false}'
cut_at=$(date +%s)
sleep "$outage"
toxi POST /proxies/fleet '{"enabled":true}'
reconnect_at=$(date +%s)
log "Reconnected; every site now syncs its backlog at once"

wait "$fleet_pid" && drained=yes || drained=no
fleet_pid=""
[[ $drained == yes ]] || log "  the fleet didn't drain within ${drain_timeout}s"

log "Waiting for the processor to empty the queue"
deadline=$((SECONDS + drain_timeout))
until [[ $(queue_messages) == 0 ]]; do (( SECONDS < deadline )) || break; sleep 2; done
done_at=$(date +%s)

# --- Results ----------------------------------------------------------------------------------
problems=()
incomplete=$(psql_query -c "SELECT count(*) FROM v_site_freshness WHERE site_id LIKE 'fleet-%'
  AND (gap > 0 OR not_yet_received > 0 OR complete_through_seq < COALESCE(edge_highest_seq, 0))")
# edge_highest_seq comes from heartbeats (every 10s here), so it can lag the last few scans; the
# exact check is that the complete sequences add up to every scan the edges acknowledged.
complete_total=$(psql_query -c "SELECT COALESCE(sum(complete_through_seq), 0) FROM site_sync_state WHERE site_id LIKE 'fleet-%'")
fleet_sites=$(psql_query -c "SELECT count(*) FROM v_site_freshness WHERE site_id LIKE 'fleet-%'")
stored=$(fleet_events)
scanned=$(tail -n 1 "$out/fleet.csv" | cut -d, -f4)
peak_unsent=$(awk -F, 'NR > 1 && $6 > max { max = $6 } END { print max + 0 }' "$out/fleet.csv")
peak_queue=$(awk -F, 'NR > 1 && $2 > max { max = $2 } END { print max + 0 }' "$out/cloud.csv")
# The edge has caught up once its backlog is back to the most it reached in steady state before
# the outage, while scans keep coming.
steady_unsent=$(awk -F, -v c="$cut_at" 'NR > 1 && $2 < c && $6 > max { max = $6 } END { print max + 0 }' "$out/fleet.csv")
edge_caught_up=$(awk -F, -v r="$reconnect_at" -v s="$steady_unsent" \
  'NR > 1 && $2 >= r && $6 <= s { print $2 - r; found = 1; exit } END { if (!found) print "never" }' "$out/fleet.csv")

log "Results ($sites sites, $rate scans/s each, ${outage}s outage)"
log "  scans acknowledged at the edge: $scanned; events stored in the cloud: $stored"
log "  peak edge backlog: $peak_unsent events; peak queue depth: $peak_queue messages"
log "  edge backlog back to its steady-state peak ($steady_unsent) ${edge_caught_up}s after reconnecting"
log "  everything in the cloud $((done_at - reconnect_at))s after reconnecting (outage began $((reconnect_at - cut_at))s before that)"
log "  report: $out/fleet.csv (edge, 1/s), $out/cloud.csv (cloud, 1/5s), $out/fleet.log"

[[ $drained == yes ]] || problems+=("some edge outboxes never emptied")
[[ $fleet_sites == "$sites" ]] || problems+=("the cloud knows $fleet_sites fleet sites, expected $sites")
[[ $incomplete == 0 ]] || problems+=("$incomplete fleet sites are incomplete in the cloud (gap, backlog, or behind the edge's last heartbeat)")
(( stored >= scanned )) || problems+=("the cloud stored $stored events but the edges acknowledged $scanned")
(( complete_total == scanned )) || problems+=("the fleet sites are complete through $complete_total events in total, but the edges acknowledged $scanned")
if (( ${#problems[@]} )); then
  printf '[fleet]   %s\n' "${problems[@]}"
  echo "FAIL"
  exit 1
fi
echo "PASS"
