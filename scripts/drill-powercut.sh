#!/usr/bin/env bash
# Power-cut drill (SPEC section 7, ADR 0005). Runs on its own, without the compose stack.
#
# The crash drill kills the edge-agent process, but whatever it already handed to the operating
# system survives that. A power cut also loses what the OS hadn't written to disk yet. This drill
# runs one edge-agent with its data directory on LazyFS, a FUSE file system that keeps writes in
# its own cache until they're fsynced and drops them on command. Each round:
#   1. several scanners scan continuously, logging every scan the edge-agent acknowledged;
#   2. power cut: SIGKILL the edge-agent, then tell LazyFS to drop everything not fsynced;
#   3. restart the edge-agent on what's left.
# Then it checks that:
#   - no siteSeq was acknowledged twice (a lost scan's number gets handed out again);
#   - a new scan gets a siteSeq above every acknowledged one;
#   - the outbox holds exactly that many events, so the sequence is gapless;
#   - local on-hand per SKU is at least the number of acknowledged scans for it.
#
# It runs twice. First a control run with synchronous=OFF, where SQLite doesn't fsync commits:
# the checks must catch lost scans there, or the drill can't tell anything. Then the real run with
# the edge's own settings (WAL + synchronous=FULL), which must lose nothing.
#
# Sync and heartbeats are off: the cloud isn't involved, so the drill can't corrupt it.
# Prints PASS (exit 0) or FAIL (exit 1).
#
# Environment: ROUNDS (default 10), CONTROL_ROUNDS (default 3), SCANNERS (default 4),
# LOAD_SKUS (default 20), POWERCUT_PORT (default 8095).
set -euo pipefail
cd "$(dirname "$0")/.."

rounds=${ROUNDS:-10}
control_rounds=${CONTROL_ROUNDS:-3}
scanners=${SCANNERS:-4}
skus=${LOAD_SKUS:-20}
port=${POWERCUT_PORT:-8095}
image=site-sync-edge-powercut
container=site-sync-powercut
edge=http://127.0.0.1:$port
key=$(openssl rand -hex 16) # this run's only device key; never leaves this machine
work=$(mktemp -d)
scanner_pids=()

log()  { printf '[powercut %s] %s\n' "$(date +%H:%M:%S)" "$*"; }
fail() { log "$*"; echo "FAIL"; exit 1; }
edge_curl() { curl -H "Authorization: Bearer $key" "$@"; }

wait_until() { # wait_until <description> <timeout seconds> <command...>; returns 1 on timeout
  local what=$1 timeout=$2; shift 2
  local deadline=$((SECONDS + timeout))
  until "$@" >/dev/null 2>&1; do
    if (( SECONDS >= deadline )); then log "  timed out after ${timeout}s waiting for: $what"; return 1; fi
    sleep 0.5
  done
}

# Starts the edge-agent inside the container; $1 is the JDBC URL (empty for the edge's default).
start_edge() {
  local url=$1 env=(-e SITE_ID=site-powercut -e SITE_TOKEN=unused -e "EDGE_DEVICE_KEYS=drill=$key"
    -e EDGE_DATA_DIR=/data -e EDGE_SYNC_ENABLED=false -e EDGE_HEARTBEAT_ENABLED=false)
  [[ -n $url ]] && env+=(-e "DATASOURCES_DEFAULT_URL=$url")
  docker exec -d "${env[@]}" "$container" sh -c 'exec java --enable-native-access=ALL-UNNAMED -jar /app/app.jar >>/tmp/edge.log 2>&1'
  wait_until "the edge-agent to start" 120 edge_curl -sf "$edge/sync/status" || {
    docker exec "$container" tail -n 30 /tmp/edge.log >&2 || true
    fail "the edge-agent didn't start"
  }
}

# The power cut: the JVM dies without warning, then everything not fsynced is gone.
power_cut() {
  docker exec "$container" pkill -KILL -f app.jar
  wait_until "the edge-agent to die" 30 sh -c "! docker exec $container pgrep -f app.jar" || fail "the edge-agent survived SIGKILL"
  local cleared
  cleared=$(docker exec "$container" grep -c 'cache is cleared' /tmp/lazyfs.log || true)
  docker exec "$container" sh -c 'echo lazyfs::clear-cache > /tmp/faults.fifo'
  wait_until "LazyFS to clear its cache" 30 \
    bash -c "(( \$(docker exec $container grep -c 'cache is cleared' /tmp/lazyfs.log) > $cleared ))" ||
    fail "LazyFS didn't confirm clearing its cache"
}

# One scanner: RECEIVED with quantity 1, so on-hand per SKU counts the scans that survived.
# Appends "<siteSeq> <sku>" for every scan the edge-agent acknowledged.
scanner() {
  local acked=$1 sku response
  while true; do
    sku="SKU-$((RANDOM % skus + 1))"
    if response=$(edge_curl -sf --max-time 5 -X POST "$edge/scans" -H 'content-type: application/json' \
        -d "{\"sku\":\"$sku\",\"type\":\"RECEIVED\",\"quantity\":1}"); then
      sed -E 's/.*"siteSeq":([0-9]+).*/\1/' <<<"$response" | tr '\n' ' ' >>"$acked"
      echo "$sku" >>"$acked"
    else
      sleep 0.1 # the agent is down
    fi
  done
}
stop_scanners() {
  (( ${#scanner_pids[@]} )) && kill "${scanner_pids[@]}" 2>/dev/null || true
  (( ${#scanner_pids[@]} )) && wait "${scanner_pids[@]}" 2>/dev/null || true
  scanner_pids=()
}
remove_container() { docker rm -f "$container" >/dev/null 2>&1 || true; }
cleanup() { stop_scanners; remove_container; rm -rf "$work"; }
trap cleanup EXIT

# One run: a fresh container and data directory, $2 rounds of scanning and power cuts. Writes the
# problems it found to $4, one per line; an empty file means every acknowledged scan survived.
run() {
  local name=$1 n_rounds=$2 url=$3 problems=$4 dir="$work/$1"
  : >"$problems"
  mkdir -p "$dir"
  remove_container
  docker run -d --name "$container" --device /dev/fuse --cap-add SYS_ADMIN --security-opt apparmor=unconfined \
    -p "127.0.0.1:$port:8080" "$image" >/dev/null
  wait_until "LazyFS to mount" 30 docker exec "$container" mountpoint -q /data || fail "LazyFS didn't mount"
  start_edge "$url"

  for n in $(seq "$n_rounds"); do
    for i in $(seq "$scanners"); do
      scanner "$dir/acked.$n.$i" &
      scanner_pids+=($!)
    done
    sleep "$((RANDOM % 3 + 2)).$((RANDOM % 10))" # 2-5s of scanning
    power_cut
    stop_scanners
    log "  $name round $n/$n_rounds: power cut after $(cat "$dir"/acked.* 2>/dev/null | wc -l | tr -d ' ') acknowledged scans"
    start_edge "$url"
  done

  cat "$dir"/acked.* >"$dir/acked"
  local acked dupes highest probe unsent short
  acked=$(wc -l <"$dir/acked" | tr -d ' ')
  (( acked > 0 )) || fail "$name: no scans were acknowledged"
  dupes=$(cut -d' ' -f1 "$dir/acked" | sort -n | uniq -d | wc -l | tr -d ' ')
  highest=$(cut -d' ' -f1 "$dir/acked" | sort -n | tail -n 1)
  probe=$(edge_curl -sf -X POST "$edge/scans" -H 'content-type: application/json' \
    -d '{"sku":"SKU-PROBE","type":"RECEIVED","quantity":1}' | sed -E 's/.*"siteSeq":([0-9]+).*/\1/')
  unsent=$(edge_curl -sf "$edge/sync/status" | sed -E 's/.*"unsent":([0-9]+).*/\1/')

  # Acknowledged scans per SKU against local on-hand.
  cut -d' ' -f2 "$dir/acked" | sort | uniq -c | awk '{ print $2, $1 }' | sort >"$dir/acked_per_sku"
  edge_curl -sf "$edge/inventory" | tr '{' '\n' |
    sed -nE 's/.*"sku":"([^"]+)".*"onHand":(-?[0-9]+).*/\1 \2/p' | sort >"$dir/on_hand"
  short=$(join -a 1 -e 0 -o 0,1.2,2.2 "$dir/acked_per_sku" "$dir/on_hand" | awk '$3 < $2' | wc -l | tr -d ' ')

  log "  $name: $acked acknowledged scans, highest siteSeq $highest; a new scan got $probe; the outbox holds $unsent"
  (( dupes == 0 )) || echo "$dupes siteSeqs were acknowledged twice, so acknowledged scans were lost and their numbers reused" >>"$problems"
  (( probe > highest )) || echo "a new scan got siteSeq $probe, not above the highest acknowledged ($highest)" >>"$problems"
  (( unsent == probe )) || echo "the outbox holds $unsent events, but siteSeqs 1 to $probe were handed out" >>"$problems"
  (( short == 0 )) || echo "$short SKUs have less on hand than their acknowledged scans" >>"$problems"
  remove_container
}

log "Building the power-cut image (edge-agent on LazyFS)"
docker build -q --target edge-agent-powercut -t "$image" . >/dev/null || fail "docker build failed"

log "Control: $control_rounds power cuts with synchronous=OFF (commits aren't fsynced), which must lose scans"
run control "$control_rounds" 'jdbc:sqlite:/data/edge.db?journal_mode=WAL&synchronous=OFF&busy_timeout=10000' "$work/control.problems"
[[ -s $work/control.problems ]] || fail "the control run lost nothing, so this drill can't detect lost scans"
sed 's/^/[powercut]     caught, as expected: /' "$work/control.problems"

log "Drill: $rounds power cuts with the edge's own settings (WAL + synchronous=FULL)"
run drill "$rounds" '' "$work/drill.problems"
if [[ -s $work/drill.problems ]]; then
  sed 's/^/[powercut]   /' "$work/drill.problems"
  echo "FAIL"
  exit 1
fi
log "Every acknowledged scan survived $rounds power cuts"
echo "PASS"
