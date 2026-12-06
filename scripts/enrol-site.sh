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
#
#   scripts/enrol-site.sh install-tpm <site-id> <identity-dir> <token> <ca-url> <ca-root.crt>
#       Installer, on an edge with a TPM 2.0 (ADR 0013 amendment 5): the same, with the key generated
#       in the TPM, so there is no site.key. Builds and runs the edge-agent-tpm image with
#       /dev/tpmrm0. Writes site.crt, ca-root.crt, tpm.pin and the tpm2-pkcs11 token into
#       <identity-dir>; run the agent from the same image, with the same device and that directory
#       at /identity. Not yet run on a hardware TPM: TpmIdentityTest uses a software one.
#
#   scripts/enrol-site.sh retire <site-id> <serial | certificate file>
#       Operator: revokes a site's current certificate, so it can't renew and is in the CRL. With
#       a certificate file it checks the file is that site's first. Revoking blocks one serial,
#       not the site (ADR 0013 amendment 1): to retire a site, also remove it from ingest-api's
#       known sites (ingest.sites); when replacing a site's device, revoke the old one's
#       certificate this way.
set -euo pipefail
cd "$(dirname "$0")/.."

usage() { sed -n '2,27p' "$0" >&2; exit 2; }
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
  install-tpm)
    [[ $# -eq 6 ]] || usage
    site=$2 dir=$3 token=$4 ca_url=$5 root=$6
    [[ -e /dev/tpmrm0 ]] || { echo "no /dev/tpmrm0: this edge has no TPM 2.0 resource manager" >&2; exit 1; }
    mkdir -p "$dir"
    dir=$(cd "$dir" && pwd)
    root=$(cd "$(dirname "$root")" && pwd)/$(basename "$root")
    image=${EDGE_TPM_IMAGE:-site-sync/edge-agent-tpm}
    docker build -q --target edge-agent-tpm -t "$image" . >/dev/null
    docker run --rm --network host --device /dev/tpmrm0 \
      -v "$dir:/identity" -v "$root:/ca-root.crt:ro" \
      -e CA_URL="$ca_url" -e CA_ROOT=/ca-root.crt -e ENROL_TOKEN="$token" \
      --entrypoint /bin/bash "$image" -c 'exec enrol-tpm "$0" /identity "$ENROL_TOKEN"' "$site"
    ;;
  retire)
    [[ $# -eq 3 ]] || usage
    site=$2 serial=$3
    if [[ -f $serial ]]; then
      cert=$(docker compose exec -T step-ca step certificate inspect --format json - <"$serial")
      cn=$(jq -r '.subject.common_name[0]' <<<"$cert")
      [[ $cn == "$site" ]] || { echo "that certificate is for '$cn', not '$site'" >&2; exit 1; }
      serial=$(jq -r '.serial_number' <<<"$cert")
    fi
    [[ $serial =~ ^[0-9]+$ ]] || { echo "the serial must be decimal, as step-ca prints it" >&2; exit 1; }
    # step stops reading flags at the first positional argument, so the serial goes last.
    docker compose exec -T step-ca sh -c '
      args="--ca-url https://localhost:9000 --root /home/step/certs/root_ca.crt"
      T=$(step ca token "$1" --revoke --provisioner enrol --provisioner-password-file /run/secrets/stepca-password $args 2>/dev/null) &&
      step ca revoke --token "$T" --reasonCode 5 --reason "site retired or replaced" $args "$1"' sh "$serial"
    echo "Revoked $serial ($site). To retire the site, also remove it from ingest.sites." >&2
    ;;
  *) usage ;;
esac
