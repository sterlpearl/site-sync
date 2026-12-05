#!/usr/bin/env bash
# Scale test (issue #10, docs/scale-test.md): the local rehearsal, or a scenario on AWS.
#
#   1. generates FLEET_SITES site tokens and makes ingest-api accept them; locally, also enrols each
#      site with step-ca, so the fleet syncs over HTTPS with certificates (FLEET_CERTIFICATES);
#   2. runs the fleet simulator (fleet-sim: one edge-agent per site in one JVM) through Toxiproxy;
#   3. after STEADY seconds of scanning, cuts the fleet's link for OUTAGE seconds, then restores
#      it while scanning continues: every site reconnects at once with a backlog (OUTAGE=0 skips it);
#   4. scanning stops after DURATION seconds and the fleet drains;
#   5. checks that every fleet site is complete in the cloud (no gap, nothing left at the edge) and
#      reports catch-up time, queue depth, and processor throughput;
#   6. locally, restores ingest-api's configuration and removes the fleet's rows from Postgres
#      (unless FLEET_STATE_DIR keeps the fleet for a later run).
#
# Prints PASS (exit 0) or FAIL (exit 1). With the stack running (docker compose up -d --build):
#   scripts/fleet-rehearsal.sh
#
# CLOUD=aws runs it against the infra/terraform environment (SPEC 7.1): the tokens go into the
# ingest-extra-config secret and ingest-api is redeployed; the fleet's Toxiproxy upstream is the
# load balancer; the cloud checks go through scripts/lib/cloud.sh. Nothing is removed afterwards.
#
# Environment: CLOUD (local or aws), FLEET_SITES (default 50), SCAN_RATE (scans/s per site,
# default 1), DURATION (default 300), STEADY (default 60), OUTAGE (default 120), DRAIN_TIMEOUT
# (default 600), COUNTED_PERCENT (default 10), FLEET_PREFIX (site IDs <prefix>-001...; default
# fleet), FLEET_STATE_DIR (keeps the fleet's tokens and SQLite files there, and reuses them if
# present, so a later run continues the same sites and their history; default: a temporary
# directory), OUT (report directory; default build/fleet-rehearsal/<prefix>), FLEET_CERTIFICATES
# (default yes: enrol every fleet site with the local step-ca and sync over HTTPS with those
# certificates, as real edges do; no: tokens over HTTP. In AWS, yes only when the load balancer
# requires site certificates, Terraform's ingest_mtls).
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib/cloud.sh

sites=${FLEET_SITES:-50}
rate=${SCAN_RATE:-1}
duration=${DURATION:-300}
steady=${STEADY:-60}
outage=${OUTAGE:-120}
drain_timeout=${DRAIN_TIMEOUT:-600}
counted=${COUNTED_PERCENT:-10}
prefix=${FLEET_PREFIX:-fleet}
certificates=${FLEET_CERTIFICATES:-yes}
[[ $certificates == yes || $certificates == no ]] || { echo "FLEET_CERTIFICATES must be yes or no" >&2; exit 2; }
out=${OUT:-build/fleet-rehearsal/$prefix}
work=$(mktemp -d)
state=${FLEET_STATE_DIR:-$work/state}
fleet_pid=""

log()  { printf '[fleet %s] %s\n' "$(date +%H:%M:%S)" "$*"; }
fail() { log "$*"; echo "FAIL"; exit 1; }
(( steady + outage < duration )) || fail "STEADY + OUTAGE must be shorter than DURATION"
[[ $prefix =~ ^[a-z0-9]+$ ]] || fail "FLEET_PREFIX must be lower-case letters and digits"

psql_query() { cloud_psql "$@"; }
queue_messages() { cloud_queue_messages; } # visible + in flight on the main queue
like="$prefix-%"
fleet_events() { psql_query -c "SELECT count(*) FROM inventory_event WHERE site_id LIKE '$like'"; }
fleet_complete_total() { psql_query -c "SELECT COALESCE(sum(complete_through_seq), 0) FROM site_sync_state WHERE site_id LIKE '$like'"; }
command -v sqlite3 >/dev/null || { echo "sqlite3 is needed to check the edges' sequence numbers" >&2; exit 2; }
toxi() { # toxi <method> <path> [json body]
  local args=(-sf -X "$1" "http://localhost:8474$2")
  [[ $# -ge 3 ]] && args+=(-H 'content-type: application/json' -d "$3")
  curl "${args[@]}" >/dev/null
}
compose_fleet() { # local: ingest-api with the fleet's tokens; both: the fleet's Toxiproxy port
  local files=(-f docker-compose.yml -f docker/fleet/compose.fleet-proxy.yml)
  [[ $CLOUD == local ]] && files+=(-f docker/fleet/compose.fleet.yml)
  docker compose "${files[@]}" "$@"
}

cleanup() {
  [[ -n $fleet_pid ]] && docker rm -f site-sync-fleet >/dev/null 2>&1 || true
  toxi DELETE /proxies/fleet || true
  if [[ $CLOUD == local ]]; then
    # A kept fleet (FLEET_STATE_DIR) keeps its rows too, so a later run can continue its sites.
    if [[ -z ${FLEET_STATE_DIR:-} ]]; then
      log "Removing the fleet's rows"
      psql_query -c "DELETE FROM alert WHERE site_id LIKE '$like'; DELETE FROM inventory_level WHERE site_id LIKE '$like';
                     DELETE FROM inventory_event WHERE site_id LIKE '$like'; DELETE FROM site_sync_state WHERE site_id LIKE '$like';" >/dev/null || true
    else
      log "Keeping the $prefix sites' rows for a later run (FLEET_STATE_DIR)"
    fi
    log "Restoring ingest-api"
    docker compose up -d ingest-api toxiproxy >/dev/null 2>&1 || true
  fi
  cloud_close
  rm -rf "$work"
}
trap cleanup EXIT
cloud_init || fail "couldn't reach the $CLOUD cloud"
# In AWS the fleet uses certificates when the load balancer requires them, and tokens otherwise.
[[ $CLOUD == local ]] || certificates=$(cloud_mtls)

log "Building the fleet simulator"
./gradlew -q :fleet-sim:shadowJar
jar=$(ls fleet-sim/build/libs/*-all.jar)

mkdir -p "$out" "$state/data"
chmod 700 "$state"
# Docker bind mounts need absolute paths.
out=$(cd "$out" && pwd)
state=$(cd "$state" && pwd)
if [[ -s $state/tokens.txt ]]; then
  reused=yes
  [[ $(wc -l <"$state/tokens.txt") -eq $sites ]] || fail "$state/tokens.txt holds $(wc -l <"$state/tokens.txt") sites, not FLEET_SITES=$sites"
  head -n 1 "$state/tokens.txt" | grep -q "^$prefix-" || fail "$state/tokens.txt isn't for FLEET_PREFIX=$prefix"
  log "Reusing $sites sites, their tokens, and their SQLite files from $state"
else
  reused=no
  log "Generating $sites site tokens"
  for i in $(seq -f '%03g' 1 "$sites"); do echo "$prefix-$i $(openssl rand -hex 24)"; done >"$state/tokens.txt"
fi
chmod 600 "$state/tokens.txt"

if [[ $CLOUD == local ]]; then
  log "Restarting ingest-api with the fleet's tokens"
  { printf 'ingest:\n  site-tokens:\n'; awk '{ printf "    %s: %s\n", $1, $2 }' "$state/tokens.txt"; } >"$work/fleet-tokens.yml"
  chmod 600 "$work/fleet-tokens.yml"
  FLEET_TOKENS_YML="$work/fleet-tokens.yml" compose_fleet up -d ingest-api toxiproxy >/dev/null
else
  log "Writing the fleet's tokens to the ingest-extra-config secret and redeploying ingest-api"
  python3 -c 'import json,sys
print(json.dumps({"ingest": {"site-tokens": dict(line.split() for line in open(sys.argv[1]) if line.strip())}}))' \
    "$state/tokens.txt" >"$work/ingest-config.json"
  chmod 600 "$work/ingest-config.json"
  cloud_aws secretsmanager put-secret-value --secret-id "$cloud_ingest_config_arn" \
    --secret-string "file://$work/ingest-config.json" >/dev/null
  cloud_aws ecs update-service --cluster "$cloud_cluster" --service ingest-api --force-new-deployment >/dev/null
  cloud_aws ecs wait services-stable --cluster "$cloud_cluster" --services ingest-api ||
    fail "ingest-api didn't become stable with the fleet's tokens"
  compose_fleet up -d toxiproxy >/dev/null
fi
if [[ $certificates == yes ]]; then
  # One certificate per site, the key made on the "edge" side as for a real site (ADR 0013).
  # enrol.sh skips a site that already has a key, so a kept fleet (FLEET_STATE_DIR) keeps its
  # own; the fleet renews any that have expired when it starts.
  mkdir -p "$state/identity"
  log "Enrolling $sites sites with step-ca"
  # shellcheck disable=SC2046 # one argument per site ID
  docker compose run --rm --no-deps -T -v "$state/identity":/fleet-identity --entrypoint /bin/bash enrol-site-a \
    -c 'for site in "$@"; do /site-sync/enrol.sh "$site" "/fleet-identity/$site" >/dev/null || exit 1; done' \
    enrol $(cut -d' ' -f1 "$state/tokens.txt") || fail "couldn't enrol the fleet's sites"
  [[ $CLOUD == local ]] && upstream=ingest-api:8443 || upstream=$(cloud_ingest_upstream)
  fleet_url=https://toxiproxy:8670
  # As the first site: in AWS the load balancer refuses a connection without a certificate.
  first="$state/identity/$(head -n 1 "$state/tokens.txt" | cut -d' ' -f1)"
  health=(--cacert "$first/ca-root.crt" --cert "$first/site.crt" --key "$first/site.key" https://localhost:8670/health)
  fleet_identity=(-v "$state/identity":/fleet/identity)
  identity_args=(--identity-dir /fleet/identity)
else
  upstream=$(cloud_ingest_upstream)
  fleet_url=http://toxiproxy:8670
  health=(http://localhost:8670/health)
  fleet_identity=()
  identity_args=()
fi

toxi DELETE /proxies/fleet || true
for _ in $(seq 1 30); do
  toxi POST /proxies "{\"name\":\"fleet\",\"listen\":\"0.0.0.0:8670\",\"upstream\":\"$upstream\"}" && break
  sleep 1
done
toxi GET /proxies/fleet || fail "couldn't create the fleet's Toxiproxy proxy on port 8670"
answering() { [[ $(curl -s -o /dev/null -w '%{http_code}' "${health[@]}") != 000 ]]; } # any HTTP answer
for _ in $(seq 1 90); do answering && break; sleep 1; done
answering || fail "ingest-api isn't answering through Toxiproxy"

# A reused fleet continues its sites, so its earlier events count toward the baseline.
stored_before=$(fleet_events)
[[ $reused == yes || $stored_before == 0 ]] ||
  fail "$stored_before events for $prefix-* sites are already stored; use a new FLEET_PREFIX, or FLEET_STATE_DIR to continue those sites"

log "Starting $sites sites at $rate scans/s each for ${duration}s ($counted% COUNTED; $([[ $certificates == yes ]] && echo certificates || echo tokens))"
# In a container on the stack's network, so only Docker is needed (as for the other drills).
network=$(docker inspect -f '{{range $name, $_ := .NetworkSettings.Networks}}{{$name}}{{end}}' "$(docker compose ps -q toxiproxy)")
docker run --rm --name site-sync-fleet --network "$network" \
  -v "$state/tokens.txt":/fleet/tokens.txt:ro -v "$state/data":/fleet/data -v "$PWD/$jar":/fleet/fleet.jar:ro -v "$out":/out \
  ${fleet_identity[@]+"${fleet_identity[@]}"} \
  eclipse-temurin:25-jre java --enable-native-access=ALL-UNNAMED -jar /fleet/fleet.jar \
  --tokens /fleet/tokens.txt --ingest-url "$fleet_url" --data-dir /fleet/data ${identity_args[@]+"${identity_args[@]}"} \
  --scan-rate "$rate" --duration "$duration" --drain-timeout "$drain_timeout" --heartbeat 10 \
  --counted-percent "$counted" --report /out/fleet.csv >"$out/fleet.log" 2>&1 &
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
if (( outage > 0 )); then
  log "Cutting the fleet's link for ${outage}s (sites keep scanning)"
  toxi POST /proxies/fleet '{"enabled":false}'
  cut_at=$(date +%s)
  sleep "$outage"
  toxi POST /proxies/fleet '{"enabled":true}'
  reconnect_at=$(date +%s)
  log "Reconnected; every site now syncs its backlog at once"
else
  cut_at=$(date +%s)
  reconnect_at=$cut_at
fi

wait "$fleet_pid" && drained=yes || drained=no
fleet_pid=""
[[ $drained == yes ]] || log "  the fleet didn't drain within ${drain_timeout}s"

log "Waiting for the processor to empty the queue"
deadline=$((SECONDS + drain_timeout))
until [[ $(queue_messages) == 0 ]]; do (( SECONDS < deadline )) || break; sleep 2; done
done_at=$(date +%s)

# --- Results ----------------------------------------------------------------------------------
problems=()
incomplete=$(psql_query -c "SELECT count(*) FROM v_site_freshness WHERE site_id LIKE '$like'
  AND (gap > 0 OR not_yet_received > 0 OR complete_through_seq < COALESCE(edge_highest_seq, 0))")
# edge_highest_seq comes from heartbeats (every 10s here), so it can lag the last few scans. The
# exact check reads each site's SQLite file (the fleet has stopped): the cloud must be complete
# through every siteSeq the edges ever handed out, across all runs of these sites.
complete_total=$(fleet_complete_total)
edge_total=$(for db in "$state"/data/*/edge.db; do sqlite3 "$db" "SELECT next_seq - 1 FROM site_sequence"; done |
  awk '{ s += $1 } END { print s + 0 }')
fleet_sites=$(psql_query -c "SELECT count(*) FROM v_site_freshness WHERE site_id LIKE '$like'")
stored=$(( $(fleet_events) - stored_before ))
scanned=$(tail -n 1 "$out/fleet.csv" | cut -d, -f4)
peak_unsent=$(awk -F, 'NR > 1 && $6 > max { max = $6 } END { print max + 0 }' "$out/fleet.csv")
peak_queue=$(awk -F, 'NR > 1 && $2 > max { max = $2 } END { print max + 0 }' "$out/cloud.csv")
# The edge has caught up once its backlog is back to the most it reached in steady state before
# the outage, while scans keep coming.
steady_unsent=$(awk -F, -v c="$cut_at" 'NR > 1 && $2 < c && $6 > max { max = $6 } END { print max + 0 }' "$out/fleet.csv")
edge_caught_up=$(awk -F, -v r="$reconnect_at" -v s="$steady_unsent" \
  'NR > 1 && $2 >= r && $6 <= s { print $2 - r; found = 1; exit } END { if (!found) print "never" }' "$out/fleet.csv")
peak_rate=$(awk -F, 'NR > 1 { if (prev_at && $1 > prev_at) { r = ($3 - prev) / ($1 - prev_at); if (r > max) max = r } prev_at = $1; prev = $3 }
  END { printf "%d", max }' "$out/cloud.csv")

log "Results ($CLOUD: $sites sites, $rate scans/s each, ${outage}s outage)"
log "  scans acknowledged at the edge: $scanned; events stored in the cloud: $stored"
log "  all runs of these sites: the edges handed out $edge_total siteSeqs; the cloud is complete through $complete_total"
log "  peak edge backlog: $peak_unsent events; peak queue depth: $peak_queue messages; peak storing rate: $peak_rate events/s"
if (( outage > 0 )); then
  log "  edge backlog back to its steady-state peak ($steady_unsent) ${edge_caught_up}s after reconnecting"
  log "  everything in the cloud $((done_at - reconnect_at))s after reconnecting (outage began $((reconnect_at - cut_at))s before that)"
fi
log "  report: $out/fleet.csv (edge, 1/s), $out/cloud.csv (cloud, 1/5s), $out/fleet.log"

[[ $drained == yes ]] || problems+=("some edge outboxes never emptied")
[[ $fleet_sites == "$sites" ]] || problems+=("the cloud knows $fleet_sites $prefix sites, expected $sites")
[[ $incomplete == 0 ]] || problems+=("$incomplete $prefix sites are incomplete in the cloud (gap, backlog, or behind the edge's last heartbeat)")
(( stored >= scanned )) || problems+=("the cloud stored $stored events but the edges acknowledged $scanned")
(( complete_total == edge_total )) || problems+=("the cloud is complete through $complete_total events in total, but the edges handed out $edge_total")
if (( ${#problems[@]} )); then
  printf '[fleet]   %s\n' "${problems[@]}"
  echo "FAIL"
  exit 1
fi
echo "PASS"
