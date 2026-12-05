#!/bin/bash
# step-ca for site certificates (ADR 0013, SPEC 7). The image's entrypoint creates the root, the
# intermediate and the `enrol` JWK provisioner on first start. This script then applies our
# settings to ca.json on every start, so changing them here takes effect on a restart:
#   - site certificates: 24h by default, 1 minute to 24 hours allowed;
#   - renewal after expiry (ADR 0013; step-ca puts no time limit on it, see the ADR);
#   - the site template (site.tpl): CN=<site>, URI spiffe://site-sync/site/<site>, clientAuth only;
#   - a second JWK provisioner, `servers`, for ingest-api's server certificate (server.tpl: the
#     token's DNS names, serverAuth, and clientAuth so it can renew itself over mutual TLS);
#   - a CRL, regenerated on each revocation, served at /1.0/crl.
set -euo pipefail
config=/home/step/config/ca.json

/bin/bash /entrypoint.sh /bin/true

if ! jq -e '.authority.provisioners[] | select(.name == "servers")' "$config" >/dev/null; then
  # Offline: step edits ca.json directly. Same password as the CA and the enrol provisioner.
  step ca provisioner add servers --type JWK --create --password-file /home/step/secrets/password \
    --ca-config "$config" >/dev/null
fi

jq --slurpfile tpl <(jq -Rs . /site-sync/site.tpl) --slurpfile server <(jq -Rs . /site-sync/server.tpl) '
  .crl = {"enabled": true, "generateOnRevoke": true, "cacheDuration": "24h"}
  | .authority.claims = {
      "minTLSCertDuration": "1m", "maxTLSCertDuration": "24h", "defaultTLSCertDuration": "24h",
      "allowRenewalAfterExpiry": true
    }
  | .authority.provisioners |= map(
      if .name == "enrol" then .options = {"x509": {"template": $tpl[0]}}
      # `step ca provisioner add` gives the provisioner its own claims, with renewal after expiry
      # off and SSH on. Without them it follows the claims of the authority above, as enrol does.
      elif .name == "servers" then .options = {"x509": {"template": $server[0]}} | del(.claims)
      else . end)
' "$config" >"$config.new"
mv "$config.new" "$config"

exec /usr/local/bin/step-ca --password-file /home/step/secrets/password "$config"
