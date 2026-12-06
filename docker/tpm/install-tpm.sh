#!/bin/bash
# Packages for an edge whose site key is in a TPM (ADR 0013 amendment 5, SPEC 6.1), on the
# edge-agent image's Ubuntu: tpm2-pkcs11 (the PKCS#11 module the JDK loads), its tools
# (tpm2_ptool, for creating the token at enrolment), and the device TCTI for /dev/tpmrm0.
# Used by the Dockerfile's edge-agent-tpm target and by TpmIdentityTest's image.
set -euo pipefail
apt-get update
DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
  libtpm2-pkcs11-1 libtpm2-pkcs11-tools tpm2-tools libtss2-tcti-device0t64
rm -rf /var/lib/apt/lists/*
# One path on every architecture, for EDGE_PKCS11_LIBRARY's default.
mkdir -p /usr/lib/pkcs11
ln -sf "$(dpkg -L libtpm2-pkcs11-1 | grep '/libtpm2_pkcs11\.so\.1$')" /usr/lib/pkcs11/libtpm2_pkcs11.so
