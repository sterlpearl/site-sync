# Copy to terraform.tfvars (gitignored) and fill in (README.md, "Apply").
allowed_cidrs = ["203.0.113.10/32"] # the sites' public IPs (this is a documentation address)
budget_email  = "you@example.com"   # receives the budget alerts
# From scripts/aws-tls.sh server-certificate and scripts/aws-tls.sh files:
certificate_arn     = "arn:aws:acm:us-east-1:111111111111:certificate/00000000-0000-0000-0000-000000000000"
mtls_ca_bundle_file = "mtls/ca-bundle.pem"
mtls_crl_file       = "mtls/crl.pem"
