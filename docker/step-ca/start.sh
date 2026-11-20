#!/bin/bash
# step-ca for site certificates (ADR 0013, SPEC 7). The image's entrypoint creates the root, the
# intermediate and the `enrol` JWK provisioner on first start. This script then applies our
# settings to ca.json on every start, so changing them here takes effect on a restart:
#   - site certificates: 24h by default, 1 minute to 24 hours allowed;
#   - renewal after expiry (ADR 0013; step-ca puts no time limit on it, see the ADR);
#   - the site template (site.tpl): CN=<site>, URI spiffe://site-sync/site/<site>, clientAuth only;
#   - a CRL, regenerated on each revocation, served at /1.0/crl.
set -euo pipefail
config=/home/step/config/ca.json

/bin/bash /entrypoint.sh /bin/true

jq --slurpfile tpl <(jq -Rs . /site-sync/site.tpl) '
  .crl = {"enabled": true, "generateOnRevoke": true, "cacheDuration": "24h"}
  | .authority.claims = {
      "minTLSCertDuration": "1m", "maxTLSCertDuration": "24h", "defaultTLSCertDuration": "24h",
      "allowRenewalAfterExpiry": true
    }
  | .authority.provisioners |= map(
      if .name == "enrol" then .options = {"x509": {"template": $tpl[0]}} else . end)
' "$config" >"$config.new"
mv "$config.new" "$config"

exec /usr/local/bin/step-ca --password-file /home/step/secrets/password "$config"
