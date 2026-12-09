#!/bin/bash
# TpmIdentityTest only: a software TPM (swtpm) behind tpm2-abrmd, the resource manager that a
# real edge gets from the kernel as /dev/tpmrm0. swtpm keeps only three objects loaded, and
# tpm2_ptool fails without a resource manager (ADR 0013 amendment 5). Then runs the command, or
# waits for the test to exec into the container.
set -euo pipefail
[[ $# -gt 0 ]] || set -- sleep infinity
mkdir -p /tpm
swtpm socket --tpmstate dir=/tpm --tpm2 --server type=tcp,port=2321 --ctrl type=tcp,port=2322 \
  --flags not-need-init,startup-clear --daemon
dbus-daemon --session --fork --address="$DBUS_SESSION_BUS_ADDRESS"
tpm2-abrmd --session --allow-root --tcti=swtpm:port=2321 &
for _ in $(seq 1 50); do
  tpm2_getcap properties-fixed >/dev/null 2>&1 && break
  sleep 0.2
done
tpm2_getcap properties-fixed >/dev/null
echo "swtpm ready"
exec "$@"
