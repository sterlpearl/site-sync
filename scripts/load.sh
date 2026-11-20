#!/usr/bin/env bash
# Sends random scans to both sites, or only Site A when SITE_B_URL is set empty.
#
#   scripts/load.sh [seconds]     default 60; 0 runs until interrupted
#
# Environment: SITE_A_URL, SITE_B_URL (defaults http://localhost:8081, :8082; SITE_B_URL= skips Site B),
# SITE_A_DEVICE_KEYS, SITE_B_DEVICE_KEYS (default: read from .env),
# LOAD_INTERVAL (seconds between rounds, default 0.2), LOAD_SKUS (default 20).
set -euo pipefail
cd "$(dirname "$0")/.."

duration=${1:-60}
site_a=${SITE_A_URL:-http://localhost:8081}
site_b=${SITE_B_URL-http://localhost:8082}
interval=${LOAD_INTERVAL:-0.2}
skus=${LOAD_SKUS:-20}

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
key_a=$(device_key SITE_A_DEVICE_KEYS)
key_b=
[[ -z $site_b ]] || key_b=$(device_key SITE_B_DEVICE_KEYS)

sent=0
failed=0

summary() {
  echo "load: sent $sent scans, $failed failed"
}
trap 'summary; exit 0' INT TERM

scan() {
  local url=$1 key=$2 roll=$((RANDOM % 10)) type
  if   (( roll < 5 )); then type=RECEIVED
  elif (( roll < 9 )); then type=SOLD
  else                      type=COUNTED
  fi
  local body="{\"sku\":\"SKU-$((RANDOM % skus + 1))\",\"type\":\"$type\",\"quantity\":$((RANDOM % 30))}"
  if curl -sf -o /dev/null -X POST "$url/scans" -H "Authorization: Bearer $key" -H 'content-type: application/json' -d "$body"; then
    sent=$((sent + 1))
  else
    failed=$((failed + 1))
  fi
}

end=$((SECONDS + duration))
while (( duration == 0 || SECONDS < end )); do
  scan "$site_a" "$key_a"
  [[ -z $site_b ]] || scan "$site_b" "$key_b"
  sleep "$interval"
done
summary
