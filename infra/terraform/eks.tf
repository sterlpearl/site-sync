# ADR 0015: an EKS cluster alongside the ECS services. Off unless enable_eks.
#
# It shares the VPC, the public subnets (no NAT gateway, as ADR 0014), the queue, the database
# and the load balancer. ingest-api pods join the load balancer through their own target group
# (alb.tf), so traffic moves from ECS to EKS by weight, and back the same way.
#
# Installed here: the cluster, one managed node group, and the EKS add-ons. Installed by
# scripts/eks-bootstrap.sh: the AWS Load Balancer Controller, the namespace and its RBAC, and the
# services' config and secrets. Deployed by .github/workflows/deploy-eks.yml: the services
# (deploy/helm/site-sync).

locals {
  eks = var.enable_eks ? 1 : 0

  # Must match the chart's namespace and service accounts (deploy/helm/site-sync).
  eks_namespace = "site-sync"

  # Pods on t4g nodes can't have their own security groups (security groups for pods needs a
  # trunk interface, which the t family lacks), so every pod uses the cluster security group.
  # The chart's network policies keep the services apart instead (ADR 0015).
  eks_node_sg = var.enable_eks ? aws_eks_cluster.main[0].vpc_config[0].cluster_security_group_id : null
}

# --- Control plane ---

data "aws_iam_policy_document" "eks_cluster_assume" {
  statement {
    actions = ["sts:AssumeRole", "sts:TagSession"]
    principals {
      type        = "Service"
      identifiers = ["eks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "eks_cluster" {
  count              = local.eks
  name               = "${var.name}-eks-cluster"
  assume_role_policy = data.aws_iam_policy_document.eks_cluster_assume.json
}

resource "aws_iam_role_policy_attachment" "eks_cluster" {
  count      = local.eks
  role       = aws_iam_role.eks_cluster[0].name
  policy_arn = "arn:aws:iam::aws:policy/AmazonEKSClusterPolicy"
}

resource "aws_eks_cluster" "main" {
  count    = local.eks
  name     = var.name
  version  = var.eks_version
  role_arn = aws_iam_role.eks_cluster[0].arn

  # Access entries only (no aws-auth ConfigMap). Whoever applies gets cluster admin, which
  # scripts/eks-bootstrap.sh needs; the deploy workflow gets a namespace role (below).
  access_config {
    authentication_mode                         = "API"
    bootstrap_cluster_creator_admin_permissions = true
  }

  vpc_config {
    subnet_ids              = aws_subnet.public[*].id
    endpoint_public_access  = true
    endpoint_private_access = true # nodes reach the API inside the VPC
    public_access_cidrs     = var.eks_api_cidrs
  }

  # At the end of standard support, upgrade rather than move to extended support ($0.60/hour).
  upgrade_policy {
    support_type = "STANDARD"
  }

  depends_on = [aws_iam_role_policy_attachment.eks_cluster]
}

# --- Nodes ---

data "aws_iam_policy_document" "ec2_assume" {
  statement {
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["ec2.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "eks_node" {
  count              = local.eks
  name               = "${var.name}-eks-node"
  assume_role_policy = data.aws_iam_policy_document.ec2_assume.json
}

resource "aws_iam_role_policy_attachment" "eks_node" {
  for_each = var.enable_eks ? toset([
    "arn:aws:iam::aws:policy/AmazonEKSWorkerNodePolicy",
    "arn:aws:iam::aws:policy/AmazonEKS_CNI_Policy",
    "arn:aws:iam::aws:policy/AmazonEC2ContainerRegistryPullOnly",
  ]) : toset([])
  role       = aws_iam_role.eks_node[0].name
  policy_arn = each.value
}

resource "aws_launch_template" "eks_node" {
  count = local.eks
  name  = "${var.name}-eks-node"

  # IMDSv2 with a hop limit of 1: a pod can't reach instance metadata, so it can't borrow the
  # node's role. Pods get AWS access only through Pod Identity (below). Host-network pods (the
  # CNI, kube-proxy, the Pod Identity agent) still can. The load balancer controller isn't one,
  # so the bootstrap script gives it the region and VPC instead of letting it ask metadata.
  metadata_options {
    http_endpoint               = "enabled"
    http_tokens                 = "required"
    http_put_response_hop_limit = 1
  }

  tag_specifications {
    resource_type = "instance"
    tags          = { Name = "${var.name}-eks-node" }
  }
}

resource "aws_eks_node_group" "main" {
  count           = local.eks
  cluster_name    = aws_eks_cluster.main[0].name
  node_group_name = "default"
  node_role_arn   = aws_iam_role.eks_node[0].arn
  # Public subnets with public IPs and no NAT gateway, like the Fargate tasks (network.tf). The
  # cluster security group admits nothing from the internet.
  subnet_ids     = aws_subnet.public[*].id
  ami_type       = "AL2023_ARM_64_STANDARD"
  instance_types = [var.eks_node_instance_type]
  capacity_type  = "ON_DEMAND"

  scaling_config {
    desired_size = var.eks_node_count
    min_size     = 1
    max_size     = var.eks_node_count + 1 # room to surge during a node group update
  }

  update_config {
    max_unavailable = 1
  }

  launch_template {
    id      = aws_launch_template.eks_node[0].id
    version = aws_launch_template.eks_node[0].latest_version
  }

  # The CNI and the Pod Identity agent must be there before the first node joins.
  depends_on = [
    aws_iam_role_policy_attachment.eks_node,
    aws_eks_addon.vpc_cni,
    aws_eks_addon.kube_proxy,
    aws_eks_addon.pod_identity_agent,
  ]
}

# --- Add-ons (EKS picks the default version for the cluster's Kubernetes version) ---

resource "aws_eks_addon" "vpc_cni" {
  count                       = local.eks
  cluster_name                = aws_eks_cluster.main[0].name
  addon_name                  = "vpc-cni"
  resolve_conflicts_on_create = "OVERWRITE"
  # Turns on the network policy agent, which enforces the chart's network policies.
  configuration_values = jsonencode({ enableNetworkPolicy = "true" })
}

resource "aws_eks_addon" "kube_proxy" {
  count                       = local.eks
  cluster_name                = aws_eks_cluster.main[0].name
  addon_name                  = "kube-proxy"
  resolve_conflicts_on_create = "OVERWRITE"
}

resource "aws_eks_addon" "pod_identity_agent" {
  count                       = local.eks
  cluster_name                = aws_eks_cluster.main[0].name
  addon_name                  = "eks-pod-identity-agent"
  resolve_conflicts_on_create = "OVERWRITE"
}

resource "aws_eks_addon" "coredns" {
  count                       = local.eks
  cluster_name                = aws_eks_cluster.main[0].name
  addon_name                  = "coredns"
  resolve_conflicts_on_create = "OVERWRITE"
  depends_on                  = [aws_eks_node_group.main] # its pods need nodes
}

# For ingest-api's HorizontalPodAutoscaler (CPU). A community add-on: AWS installs it, the
# project supports it.
resource "aws_eks_addon" "metrics_server" {
  count                       = local.eks
  cluster_name                = aws_eks_cluster.main[0].name
  addon_name                  = "metrics-server"
  resolve_conflicts_on_create = "OVERWRITE"
  depends_on                  = [aws_eks_node_group.main]
}

# --- Network ---

# The load balancer reaches ingest-api pods directly (target type ip) on 8080.
resource "aws_vpc_security_group_ingress_rule" "eks_from_alb" {
  count                        = local.eks
  security_group_id            = local.eks_node_sg
  referenced_security_group_id = aws_security_group.alb.id
  from_port                    = 8080
  to_port                      = 8080
  ip_protocol                  = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "alb_to_eks" {
  count                        = local.eks
  security_group_id            = aws_security_group.alb.id
  referenced_security_group_id = local.eks_node_sg
  from_port                    = 8080
  to_port                      = 8080
  ip_protocol                  = "tcp"
}

# Any pod's network may reach RDS here; the chart's network policy allows 5432 only from
# event-processor (ADR 0015).
resource "aws_vpc_security_group_ingress_rule" "db_from_eks" {
  count                        = local.eks
  security_group_id            = aws_security_group.db.id
  referenced_security_group_id = local.eks_node_sg
  from_port                    = 5432
  to_port                      = 5432
  ip_protocol                  = "tcp"
}

# --- Pod Identity: each service account gets its own role ---

data "aws_iam_policy_document" "pod_identity_assume" {
  statement {
    actions = ["sts:AssumeRole", "sts:TagSession"]
    principals {
      type        = "Service"
      identifiers = ["pods.eks.amazonaws.com"]
    }
  }
}

locals {
  # Same permissions as the ECS task roles (iam.tf), through the same policy documents.
  pod_roles = var.enable_eks ? {
    ingest-api = {
      namespace       = local.eks_namespace
      service_account = "ingest-api"
      policy          = data.aws_iam_policy_document.ingest.json
    }
    event-processor = {
      namespace       = local.eks_namespace
      service_account = "event-processor"
      policy          = data.aws_iam_policy_document.processor.json
    }
    load-balancer-controller = {
      namespace       = "kube-system"
      service_account = "aws-load-balancer-controller"
      # The controller's own policy for its version, unchanged (scripts/eks-bootstrap.sh pins
      # the same version).
      policy = file("${path.module}/policies/aws-load-balancer-controller-v3.7.1.json")
    }
  } : {}
}

resource "aws_iam_role" "pod" {
  for_each           = local.pod_roles
  name               = "${var.name}-eks-${each.key}"
  assume_role_policy = data.aws_iam_policy_document.pod_identity_assume.json
}

resource "aws_iam_role_policy" "pod" {
  for_each = local.pod_roles
  name     = each.key
  role     = aws_iam_role.pod[each.key].id
  policy   = each.value.policy
}

resource "aws_eks_pod_identity_association" "pod" {
  for_each        = local.pod_roles
  cluster_name    = aws_eks_cluster.main[0].name
  namespace       = each.value.namespace
  service_account = each.value.service_account
  role_arn        = aws_iam_role.pod[each.key].arn
}

# --- Kubernetes access for the deploy workflow (github.tf) ---

# Not an EKS access policy: the role maps to a Kubernetes group, and scripts/eks-bootstrap.sh
# binds that group to a Role in the site-sync namespace (deploy/k8s/cluster.yaml). EKS access
# policies can't grant TargetGroupBinding, and this keeps the deployer out of every other
# namespace and away from cluster-wide objects.
resource "aws_eks_access_entry" "deployer" {
  count             = local.eks
  cluster_name      = aws_eks_cluster.main[0].name
  principal_arn     = aws_iam_role.github_deploy[0].arn
  kubernetes_groups = ["site-sync-deployers"]
  type              = "STANDARD"
}
