# Site certificates at the load balancer (ADR 0013 step 4, amendment 3; SPEC 7.1). With
# mtls_ca_bundle_file and certificate_arn set, the HTTPS listener checks every client certificate
# against step-ca's root and intermediate and its CRL (verify mode), and passes the verified leaf
# to ingest-api in X-Amzn-Mtls-Clientcert-Leaf. step-ca itself stays on the operator's machine;
# scripts/aws-tls.sh writes the bundle and the CRL (PEM) from it.

locals {
  mtls = var.mtls_ca_bundle_file != null && var.certificate_arn != null
}

# Bucket names are global, so the account ID makes this one unique.
resource "aws_s3_bucket" "mtls" {
  count         = local.mtls ? 1 : 0
  bucket        = "${var.name}-mtls-${data.aws_caller_identity.current.account_id}"
  force_destroy = true
}

resource "aws_s3_bucket_public_access_block" "mtls" {
  count                   = local.mtls ? 1 : 0
  bucket                  = aws_s3_bucket.mtls[0].id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

# Versioned, so a new bundle or CRL is a new object version the trust store can point at.
resource "aws_s3_bucket_versioning" "mtls" {
  count  = local.mtls ? 1 : 0
  bucket = aws_s3_bucket.mtls[0].id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_object" "ca_bundle" {
  count      = local.mtls ? 1 : 0
  bucket     = aws_s3_bucket.mtls[0].id
  key        = "ca-bundle.pem"
  source     = var.mtls_ca_bundle_file
  etag       = filemd5(var.mtls_ca_bundle_file)
  depends_on = [aws_s3_bucket_versioning.mtls]
}

resource "aws_s3_object" "crl" {
  count      = local.mtls && var.mtls_crl_file != null ? 1 : 0
  bucket     = aws_s3_bucket.mtls[0].id
  key        = "crl.pem"
  source     = var.mtls_crl_file
  etag       = filemd5(var.mtls_crl_file)
  depends_on = [aws_s3_bucket_versioning.mtls]
}

resource "aws_lb_trust_store" "sites" {
  count                                    = local.mtls ? 1 : 0
  name                                     = "${var.name}-sites"
  ca_certificates_bundle_s3_bucket         = aws_s3_bucket.mtls[0].id
  ca_certificates_bundle_s3_key            = aws_s3_object.ca_bundle[0].key
  ca_certificates_bundle_s3_object_version = aws_s3_object.ca_bundle[0].version_id
}

# A CRL is added to the trust store through the API; a new S3 version alone doesn't update it.
# Each new CRL version replaces this resource, which adds the new list and removes the old.
resource "aws_lb_trust_store_revocation" "sites" {
  count                         = length(aws_s3_object.crl)
  trust_store_arn               = aws_lb_trust_store.sites[0].arn
  revocations_s3_bucket         = aws_s3_bucket.mtls[0].id
  revocations_s3_key            = aws_s3_object.crl[0].key
  revocations_s3_object_version = aws_s3_object.crl[0].version_id
}
