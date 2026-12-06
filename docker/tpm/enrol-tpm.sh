#!/bin/bash
# Enrols one site with its key in the edge's TPM (ADR 0013 amendment 5, SPEC 6.1). Runs on the
# edge, in the edge-agent-tpm image (scripts/enrol-site.sh install-tpm).
#
#   enrol-tpm <site-id> <identity-dir> <token> [not-after]
#
# CA_URL is step-ca (default https://step-ca:9000). CA_ROOT, if set, is copied to ca-root.crt;
# otherwise ca-root.crt must already be in the identity directory. not-after is the certificate's
# lifetime in step's syntax (e.g. 1m), for tests; step-ca's default otherwise.
#
# Creates the tpm2-pkcs11 token `site` in $TPM2_PKCS11_STORE with a random user PIN, kept in
# tpm.pin (mode 600), and a random SO PIN that isn't kept: a lost PIN means enrolling again. Then
# edge-agent generates the key in the TPM and gets the first certificate. A site that is already
# enrolled is left alone.
set -euo pipefail
[[ $# -ge 3 && $# -le 4 ]] || { sed -n '2,15p' "$0" >&2; exit 2; }
site=$1 dir=$2 token=$3 not_after=${4:-}
ca_url=${CA_URL:-https://step-ca:9000}
store=${TPM2_PKCS11_STORE:?set TPM2_PKCS11_STORE}
umask 077
mkdir -p "$dir" "$store"
[[ -n ${CA_ROOT:-} ]] && install -m 644 "$CA_ROOT" "$dir/ca-root.crt"
[[ -s $dir/ca-root.crt ]] || { echo "enrol-tpm: no CA root in $dir/ca-root.crt; set CA_ROOT" >&2; exit 1; }

if [[ ! -s $dir/tpm.pin ]]; then
  [[ -s $store/tpm2_pkcs11.sqlite3 ]] || tpm2_ptool init >/dev/null
  if tpm2_ptool listtokens --pid=1 2>/dev/null | grep -q 'label: site$'; then
    echo "enrol-tpm: the TPM token 'site' exists but $dir/tpm.pin is missing; remove $store to start again" >&2
    exit 1
  fi
  pin=$(od -An -tx1 -N24 /dev/urandom | tr -d ' \n')
  tpm2_ptool addtoken --pid=1 --label=site --sopin="$(od -An -tx1 -N24 /dev/urandom | tr -d ' \n')" --userpin="$pin" >/dev/null
  printf '%s' "$pin" >"$dir/tpm.pin.tmp"
  mv "$dir/tpm.pin.tmp" "$dir/tpm.pin"
fi

exec java -jar /app/app.jar enrol-tpm "$site" "$dir" "$ca_url" "$token" ${not_after:+"$not_after"}
