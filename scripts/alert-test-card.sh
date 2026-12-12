#!/usr/bin/env bash
# Posts one test card to the Teams webhook in .env (ALERTS_WEBHOOK_URL, SPEC 6.5), to check the
# channel works without making an alert fire. Prints only the HTTP status, never the URL.
# Usage: scripts/alert-test-card.sh. Exit 0 on a 2xx answer.
set -euo pipefail
cd "$(dirname "$0")/.."

url=$(grep -E '^ALERTS_WEBHOOK_URL=' .env 2>/dev/null | tail -1 | cut -d= -f2- | sed -E 's/^["'\'']//; s/["'\'']$//') || true
[[ -n ${url:-} ]] || { echo "Set ALERTS_WEBHOOK_URL in .env first (see .env.example)."; exit 1; }

body=$(mktemp); config=$(mktemp)
trap 'rm -f "$body" "$config"' EXIT
cat >"$body" <<JSON
{"type":"message","attachments":[{"contentType":"application/vnd.microsoft.card.adaptive","contentUrl":null,
 "content":{"\$schema":"http://adaptivecards.io/schemas/adaptive-card.json","type":"AdaptiveCard","version":"1.2",
 "body":[{"type":"TextBlock","text":"TEST site-sync alert card","weight":"Bolder","size":"Medium","wrap":true},
 {"type":"TextBlock","text":"If you can read this, alert notifications will reach this channel.","wrap":true},
 {"type":"FactSet","facts":[{"title":"Sent","value":"$(date -u +%Y-%m-%dT%H:%M:%SZ)"}]}]}}]}
JSON
# The URL goes to curl in a config file, so it isn't on the command line (ps) or in the output.
printf 'url = "%s"\n' "$url" >"$config"
status=$(curl -sS -o /dev/null -w '%{http_code}' -K "$config" -H 'Content-Type: application/json' --data-binary @"$body" --max-time 20) || true
echo "Teams answered HTTP ${status:-000}"
[[ ${status:-000} == 2* ]]
