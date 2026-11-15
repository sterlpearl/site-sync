#!/usr/bin/env bash
# Sends random scans to both sites.
#
#   scripts/load.sh [seconds]     default 60; 0 runs until interrupted
#
# Environment: SITE_A_URL, SITE_B_URL (defaults http://localhost:8081, :8082),
# LOAD_INTERVAL (seconds between rounds, default 0.2), LOAD_SKUS (default 20).
set -euo pipefail

duration=${1:-60}
site_a=${SITE_A_URL:-http://localhost:8081}
site_b=${SITE_B_URL:-http://localhost:8082}
interval=${LOAD_INTERVAL:-0.2}
skus=${LOAD_SKUS:-20}

sent=0
failed=0

summary() {
  echo "load: sent $sent scans, $failed failed"
}
trap 'summary; exit 0' INT TERM

scan() {
  local url=$1 roll=$((RANDOM % 10)) type
  if   (( roll < 5 )); then type=RECEIVED
  elif (( roll < 9 )); then type=SOLD
  else                      type=COUNTED
  fi
  local body="{\"sku\":\"SKU-$((RANDOM % skus + 1))\",\"type\":\"$type\",\"quantity\":$((RANDOM % 30))}"
  if curl -sf -o /dev/null -X POST "$url/scans" -H 'content-type: application/json' -d "$body"; then
    sent=$((sent + 1))
  else
    failed=$((failed + 1))
  fi
}

end=$((SECONDS + duration))
while (( duration == 0 || SECONDS < end )); do
  scan "$site_a"
  scan "$site_b"
  sleep "$interval"
done
summary
