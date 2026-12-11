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
  description = "ACM certificate for HTTPS on the load balancer, issued by step-ca for *.<region>.elb.amazonaws.com and imported by scripts/aws-tls.sh server-certificate (SPEC 7.1)."
  type        = string
}

variable "mtls_ca_bundle_file" {
  description = "PEM file with step-ca's root and intermediate (scripts/aws-tls.sh files). The HTTPS listener requires site certificates that chain to it (mutual TLS, verify mode), and ingest-api takes the site from them (SPEC 7.1)."
  type        = string
}

variable "mtls_crl_file" {
  description = "step-ca's CRL as PEM (scripts/aws-tls.sh files). Rewrite it and apply again after a revocation."
  type        = string
}

variable "site_ids" {
  description = "Sites that may send to ingest-api: ingest-api's known sites (ingest.sites, SPEC 6.2). Each presents a certificate from step-ca."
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

# --- EKS, alongside ECS (ADR 0015, SPEC 7.2) ---

variable "enable_eks" {
  description = "Create the EKS cluster next to the ECS services. They share the VPC, queue, database and load balancer. About $0.17/hour while up (control plane plus two t4g.medium nodes), so raise budget_limit_usd for a long session."
  type        = bool
  default     = false
}

variable "eks_version" {
  description = "Kubernetes minor version for the cluster. Use one in EKS standard support; the cluster's upgrade policy keeps it out of extended support ($0.60/hour)."
  type        = string
  default     = "1.37"
}

variable "eks_api_cidrs" {
  description = "CIDR blocks that may reach the cluster's Kubernetes API. Every request still needs IAM credentials and an access entry. The deploy workflow runs on GitHub-hosted runners, which have no fixed addresses, so it needs 0.0.0.0/0; narrow this to your own IP when you only deploy by hand."
  type        = list(string)
  default     = []

  validation {
    condition     = !var.enable_eks || length(var.eks_api_cidrs) > 0
    error_message = "With enable_eks, set eks_api_cidrs (there's no default, so the API isn't open by accident)."
  }
}

variable "eks_node_instance_type" {
  description = "Worker node type. Graviton (ARM64), like the Fargate tasks. A t4g.medium holds 17 pods, enough for both services and the add-ons."
  type        = string
  default     = "t4g.medium"
}

variable "eks_node_count" {
  description = "Worker nodes, one per availability zone by default."
  type        = number
  default     = 2
}

variable "ingest_weights" {
  description = "Share of ingest-api traffic the load balancer sends to ECS and to EKS (0-999 each; relative, not percentages). The cutover: {ecs = 100, eks = 0}, then 90/10, then 0/100. Rollback is the reverse, one apply."
  type = object({
    ecs = number
    eks = number
  })
  default = { ecs = 100, eks = 0 }

  validation {
    condition     = alltrue([for w in [var.ingest_weights.ecs, var.ingest_weights.eks] : w >= 0 && w <= 999])
    error_message = "Each weight must be between 0 and 999 (the load balancer's limit)."
  }

  validation {
    condition     = var.ingest_weights.ecs + var.ingest_weights.eks > 0
    error_message = "At least one weight must be above 0, or the load balancer has nowhere to send traffic."
  }

  validation {
    condition     = var.enable_eks || var.ingest_weights.eks == 0
    error_message = "ingest_weights.eks must be 0 without enable_eks."
  }
}

variable "github_repository" {
  description = "owner/repo whose deploy workflow may assume the deploy role."
  type        = string
  default     = "sterlpearl/site-sync"
}

variable "github_immutable_subject_prefix" {
  description = "The repository's immutable OIDC subject prefix (repo:owner@id/repo@id), from `gh api repos/OWNER/REPO/actions/oidc/customization/sub`, field sub_claim_prefix. Empty if the repository uses classic subjects."
  type        = string
  default     = "repo:sterlpearl@343559264/site-sync@1458984206"
}

variable "github_environment" {
  description = "GitHub environment the deploy job runs in. Only that environment's jobs can assume the role, so its required reviewers are the approval gate."
  type        = string
  default     = "aws-test"
}

variable "create_github_oidc_provider" {
  description = "Create the account's GitHub Actions OIDC provider. An account has at most one; set false if it already exists."
  type        = bool
  default     = true
}
