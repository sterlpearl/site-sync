#!/usr/bin/env bash
# Site certificates in the AWS test environment (ADR 0013 amendment 3, SPEC 7.1), from the compose
# stack's step-ca, which stays on this machine:
#
#   scripts/aws-tls.sh files
#       Writes infra/terraform/mtls/ca-bundle.pem (step-ca's root and intermediate: the load
#       balancer's trust store) and crl.pem (its CRL, converted to PEM). Point mtls_ca_bundle_file
#       and mtls_crl_file at them. Run it again, then apply, after revoking a certificate.
#
#   scripts/aws-tls.sh server-certificate [existing ACM certificate ARN]
#       Issues the load balancer's HTTPS certificate from step-ca's servers provisioner, for
#       *.<region>.elb.amazonaws.com (any load balancer's DNS name in the region, so it can be made
#       before the first apply; ADR 0013 amendment 4) plus toxiproxy and localhost, which the
#       drills connect through. Imports it into ACM, or re-imports it into the given ARN, and
#       prints the ARN for certificate_arn. The private key never enters Terraform state or this
#       repository: it goes from step-ca to ACM through a temporary file, deleted afterwards. It
#       lasts 24 hours, longer than a session.
#
#   scripts/aws-tls.sh delete <ACM certificate ARN>
#       Deletes the imported certificate, once the load balancer is destroyed.
#
# Needs the compose stack's step-ca running, and AWS credentials (AWS_PROFILE) for the ACM steps.
# The region is AWS_REGION, else us-east-1 (Terraform's default region).
set -euo pipefail
cd "$(dirname "$0")/.."

usage() { sed -n '2,24p' "$0" >&2; exit 2; }
[[ $# -ge 1 ]] || usage
out=infra/terraform/mtls
ca() { docker compose exec -T step-ca "$@"; }
step_args=(--ca-url https://localhost:9000 --root /home/step/certs/root_ca.crt)

tf_output() {
  docker run --rm -v "$PWD/infra/terraform":/w -w /w hashicorp/terraform:1.17.1 output -raw "$1"
}
# Before the first apply and after destroy there are no outputs.
region() { local r; r=$(tf_output region 2>/dev/null) || true; echo "${r:-${AWS_REGION:-us-east-1}}"; }

case $1 in
  files)
    mkdir -p "$out"
    # The trust store takes PEM certificates only: no blank lines, no comments with dashes.
    ca cat /home/step/certs/root_ca.crt /home/step/certs/intermediate_ca.crt | grep -v '^[[:space:]]*$' >"$out/ca-bundle.pem"
    ca cat /home/step/certs/root_ca.crt >"$out/.root.crt"
    # step-ca serves its CRL as DER; the load balancer only takes PEM.
    curl -sf --cacert "$out/.root.crt" https://localhost:9000/1.0/crl | openssl crl -inform DER -outform PEM >"$out/crl.pem"
    rm -f "$out/.root.crt"
    echo "Wrote $out/ca-bundle.pem ($(grep -c BEGIN "$out/ca-bundle.pem") certificates) and $out/crl.pem" \
      "($(openssl crl -in "$out/crl.pem" -noout -text | grep -c 'Serial Number' || true) revoked)." >&2
    echo "Set mtls_ca_bundle_file = \"mtls/ca-bundle.pem\" and mtls_crl_file = \"mtls/crl.pem\" in terraform.tfvars." >&2
    ;;
  server-certificate)
    [[ $# -le 2 ]] || usage
    host="*.$(region).elb.amazonaws.com"
    work=$(mktemp -d)
    trap 'rm -rf "$work"' EXIT
    chmod 700 "$work"
    remote=/tmp/alb-certificate
    # step ca certificate has no --bundle flag (step took --bundle=false for a fourth positional
    # argument). It writes the leaf and the intermediate to one file; ACM takes the leaf alone, and
    # the chain separately.
    ca bash -c "rm -rf $remote && mkdir -p $remote && cd $remote &&
      T=\$(step ca token '$host' --san '$host' --san toxiproxy --san localhost --provisioner servers \
        --provisioner-password-file /run/secrets/stepca-password ${step_args[*]} 2>/dev/null) &&
      step ca certificate --token \"\$T\" ${step_args[*]} '$host' bundle.crt sec1.key >/dev/null 2>&1 &&
      awk '{ print } /END CERTIFICATE/ { exit }' bundle.crt > leaf.crt &&
      step crypto key format --pkcs8 --pem --no-password --insecure sec1.key > leaf.key &&
      cp /home/step/certs/intermediate_ca.crt chain.crt"
    for file in leaf.crt leaf.key chain.crt; do ca cat "$remote/$file" >"$work/$file"; done
    ca rm -rf "$remote"
    reimport=()
    [[ $# -eq 2 ]] && reimport=(--certificate-arn "$2")
    arn=$(aws acm import-certificate --region "$(region)" ${reimport[@]+"${reimport[@]}"} \
      --certificate "fileb://$work/leaf.crt" --private-key "fileb://$work/leaf.key" \
      --certificate-chain "fileb://$work/chain.crt" --query CertificateArn --output text)
    echo "Imported a certificate for $host (and toxiproxy, localhost), valid 24 hours." >&2
    echo "Set certificate_arn to it in terraform.tfvars." >&2
    echo "$arn"
    ;;
  delete)
    [[ $# -eq 2 ]] || usage
    aws acm delete-certificate --region "$(region)" --certificate-arn "$2"
    ;;
  *) usage ;;
esac
