# Site certificates at the load balancer (ADR 0013 step 4, amendments 3 and 4; SPEC 7.1). The
# HTTPS listener checks every client certificate against step-ca's root and intermediate and its
# CRL (verify mode), and passes the verified leaf to ingest-api in X-Amzn-Mtls-Clientcert-Leaf.
# It's the sites' only credential: there are no site tokens. step-ca itself stays on the
# operator's machine; scripts/aws-tls.sh writes the bundle and the CRL (PEM) from it.

# Bucket names are global, so the account ID makes this one unique.
resource "aws_s3_bucket" "mtls" {
  bucket        = "${var.name}-mtls-${data.aws_caller_identity.current.account_id}"
  force_destroy = true
}

resource "aws_s3_bucket_public_access_block" "mtls" {
  bucket                  = aws_s3_bucket.mtls.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

# Versioned, so a new bundle or CRL is a new object version the trust store can point at.
resource "aws_s3_bucket_versioning" "mtls" {
  bucket = aws_s3_bucket.mtls.id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_object" "ca_bundle" {
  bucket     = aws_s3_bucket.mtls.id
  key        = "ca-bundle.pem"
  source     = var.mtls_ca_bundle_file
  etag       = filemd5(var.mtls_ca_bundle_file)
  depends_on = [aws_s3_bucket_versioning.mtls]
}

resource "aws_s3_object" "crl" {
  bucket     = aws_s3_bucket.mtls.id
  key        = "crl.pem"
  source     = var.mtls_crl_file
  etag       = filemd5(var.mtls_crl_file)
  depends_on = [aws_s3_bucket_versioning.mtls]
}

resource "aws_lb_trust_store" "sites" {
  name                                     = "${var.name}-sites"
  ca_certificates_bundle_s3_bucket         = aws_s3_bucket.mtls.id
  ca_certificates_bundle_s3_key            = aws_s3_object.ca_bundle.key
  ca_certificates_bundle_s3_object_version = aws_s3_object.ca_bundle.version_id
}

# A CRL is added to the trust store through the API; a new S3 version alone doesn't update it.
# Each new CRL version replaces this resource, which adds the new list and removes the old.
resource "aws_lb_trust_store_revocation" "sites" {
  trust_store_arn               = aws_lb_trust_store.sites.arn
  revocations_s3_bucket         = aws_s3_bucket.mtls.id
  revocations_s3_key            = aws_s3_object.crl.key
  revocations_s3_object_version = aws_s3_object.crl.version_id
}
