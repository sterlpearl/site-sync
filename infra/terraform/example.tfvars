# Copy to terraform.tfvars (gitignored) and fill in.
allowed_cidrs = ["203.0.113.10/32"] # the sites' public IPs (this is a documentation address)
budget_email  = "you@example.com"   # receives the budget alerts
# certificate_arn = "arn:aws:acm:us-east-1:111111111111:certificate/..."

# EKS alongside ECS (ADR 0015). About $0.17/hour while up; raise budget_limit_usd for long sessions.
# enable_eks     = true
# eks_api_cidrs  = ["0.0.0.0/0"]  # GitHub-hosted runners have no fixed IPs; IAM still guards the API
# ingest_weights = { ecs = 100, eks = 0 }  # then 90/10, then 0/100
