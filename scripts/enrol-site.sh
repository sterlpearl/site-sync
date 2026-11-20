#!/usr/bin/env bash
# Site enrolment outside compose (ADR 0013, SPEC 6.1), in two halves so no long-lived secret
# travels to the site:
#
#   scripts/enrol-site.sh token <site-id>
#       Operator, next to step-ca: prints a one-time enrolment token for that site, valid 1 hour.
#       Here it uses the compose stack's step-ca and STEPCA_PASSWORD from .env.
#
#   scripts/enrol-site.sh install <site-id> <identity-dir> <token> <ca-url> <ca-root.crt>
#       Installer, on the edge: generates the key there and gets the first certificate with the
#       token. Writes site.crt, site.key (PKCS#8, mode 600) and ca-root.crt into <identity-dir>,
#       which becomes the agent's EDGE_IDENTITY_DIR. Runs docker/step-ca/enrol.sh in the step-ca
#       image, so only Docker is needed.
set -euo pipefail
cd "$(dirname "$0")/.."

usage() { sed -n '2,13p' "$0" >&2; exit 2; }
[[ $# -ge 2 ]] || usage

case $1 in
  token)
    site=$2
    docker compose exec -T step-ca sh -c \
      "step ca token '$site' --provisioner enrol --provisioner-password-file /run/secrets/stepca-password \
         --not-after 1h --ca-url https://localhost:9000 --root /home/step/certs/root_ca.crt 2>/dev/null"
    ;;
  install)
    [[ $# -eq 6 ]] || usage
    site=$2 dir=$3 token=$4 ca_url=$5 root=$6
    mkdir -p "$dir"
    dir=$(cd "$dir" && pwd)
    root=$(cd "$(dirname "$root")" && pwd)/$(basename "$root")
    docker run --rm --user root --network host \
      -v "$PWD/docker/step-ca:/site-sync:ro" -v "$dir:/identity" -v "$root:/ca-root.crt:ro" \
      -e CA_URL="$ca_url" -e CA_ROOT=/ca-root.crt -e ENROL_TOKEN="$token" \
      --entrypoint /bin/bash smallstep/step-ca:0.30.2 -c 'exec /site-sync/enrol.sh "$0" /identity "$ENROL_TOKEN"' "$site"
    ;;
  *) usage ;;
esac
