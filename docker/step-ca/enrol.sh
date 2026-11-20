#!/bin/bash
# Enrols one site (ADR 0013, SPEC 6.1): gets its first certificate from step-ca with a one-time
# token. The private key is generated here, where the edge runs, and never leaves this directory.
#
#   enrol.sh <site-id> <identity-dir> [token]
#
# Without a token, it makes one itself from the provisioner password at $PROVISIONER_PASSWORD_FILE.
# Compose does that, for local development. In production the operator makes the token
# (scripts/enrol-site.sh token <site>) and the installer passes it here (scripts/enrol-site.sh install).
#
# Writes site.crt (site certificate + intermediate), site.key (PKCS#8, mode 600) and ca-root.crt.
# A site that already has a key is left alone, so this can run on every `docker compose up`.
#
# PROVISIONER=servers and SANS="<dns names>" enrol ingest-api's server certificate instead (SPEC 6.2),
# into the same three files.
set -euo pipefail
site=$1 dir=$2 token=${3:-}
ca_url=${CA_URL:-https://step-ca:9000}
fingerprint_file=${CA_ROOT:-/home/step/certs/root_ca.crt}

if [[ -s $dir/site.key && -s $dir/site.crt ]]; then
  echo "enrol: $site already has a certificate in $dir; nothing to do"
  exit 0
fi
mkdir -p "$dir"

for _ in $(seq 1 60); do
  step ca health --ca-url "$ca_url" --root "$fingerprint_file" >/dev/null 2>&1 && break
  sleep 1
done

if [[ -z $token ]]; then
  san_args=()
  for san in ${SANS:-}; do san_args+=(--san "$san"); done
  token=$(step ca token "$site" "${san_args[@]}" --provisioner "${PROVISIONER:-enrol}" --provisioner-password-file "$PROVISIONER_PASSWORD_FILE" \
    --not-after 1h --ca-url "$ca_url" --root "$fingerprint_file")
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
step ca certificate "$site" "$work/site.crt" "$work/sec1.key" --token "$token" \
  --kty EC --curve P-256 --ca-url "$ca_url" --root "$fingerprint_file" >/dev/null
# step writes SEC1 ("EC PRIVATE KEY"); the edge loads PKCS#8 with the JDK alone.
step crypto key format --pkcs8 --pem --no-password --insecure "$work/sec1.key" >"$work/site.key"

cp "$fingerprint_file" "$dir/ca-root.crt"
install -m 600 "$work/site.key" "$dir/site.key"
install -m 644 "$work/site.crt" "$dir/site.crt"
echo "enrol: $site enrolled; certificate in $dir/site.crt"
