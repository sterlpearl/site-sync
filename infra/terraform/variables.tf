variable "region" {
  description = "AWS region."
  type        = string
  default     = "us-east-1"
}

variable "name" {
  description = "Prefix for every resource name."
  type        = string
  default     = "site-sync"
}

variable "allowed_cidrs" {
  description = "CIDR blocks allowed to reach ingest-api through the load balancer (the sites' public IPs). No default: nothing is open to the whole internet by accident."
  type        = list(string)
}

variable "certificate_arn" {
  description = "ACM certificate for HTTPS on the load balancer. Without one the listener is plain HTTP on port 80, so site tokens cross the network unencrypted: only acceptable for a short test from allowed_cidrs."
  type        = string
  default     = null
}

variable "mtls_ca_bundle_file" {
  description = "PEM file with step-ca's root and intermediate (scripts/aws-tls.sh files). With certificate_arn, the HTTPS listener requires site certificates (mutual TLS, verify mode) and ingest-api takes the site from them (SPEC 7.1)."
  type        = string
  default     = null
}

variable "mtls_crl_file" {
  description = "step-ca's CRL as PEM (scripts/aws-tls.sh files). Rewrite it and apply again after a revocation."
  type        = string
  default     = null
}

variable "site_ids" {
  description = "Sites that may send to ingest-api. Each needs a SecureString SSM parameter /<name>/site-tokens/<site id> before apply (see README.md)."
  type        = list(string)
  default     = ["site-a", "site-b"]
}

variable "image_tag" {
  description = "Tag of the ingest-api and event-processor images in ECR."
  type        = string
  default     = "latest"
}

variable "db_instance_class" {
  description = "RDS instance class. db.t4g.micro is the smallest Graviton class."
  type        = string
  default     = "db.t4g.micro"
}

variable "db_allocated_storage" {
  description = "RDS storage in GB (gp3)."
  type        = number
  default     = 20
}

variable "ingest_cpu" {
  description = "ingest-api task CPU units (256 = 0.25 vCPU). 256 saturated under 200 sites (docs/scale-test.md)."
  type        = number
  default     = 256
}

variable "ingest_memory" {
  description = "ingest-api task memory in MiB; must be a valid Fargate pairing with ingest_cpu."
  type        = number
  default     = 512
}

variable "ingest_max_ram_percent" {
  description = "ingest-api's JVM heap as a percentage of its task memory. The rest is for Netty buffers, threads and metaspace."
  type        = number
  default     = 60
}

variable "ingest_desired_count" {
  description = "Running ingest-api tasks."
  type        = number
  default     = 1
}

variable "processor_desired_count" {
  description = "Running event-processor tasks."
  type        = number
  default     = 1
}

variable "budget_email" {
  description = "Where the $budget_limit_usd budget alerts go (set it in terraform.tfvars, which is gitignored)."
  type        = string
}

variable "budget_limit_usd" {
  description = "Monthly cost budget for the whole account. Alerts at 80% and 100% of it, actual spend."
  type        = number
  default     = 10
}

variable "log_retention_days" {
  description = "CloudWatch Logs retention for both services."
  type        = number
  default     = 7
}
