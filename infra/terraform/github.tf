# ADR 0015: the role .github/workflows/deploy-eks.yml assumes through GitHub's OIDC provider, so
# no AWS keys are stored in GitHub. Only jobs in var.github_environment of var.github_repository
# can assume it, and that environment's required reviewers are the approval gate.

locals {
  github_oidc_url = "token.actions.githubusercontent.com"
  github_oidc_arn = (
    !var.enable_eks ? null :
    var.create_github_oidc_provider ? aws_iam_openid_connect_provider.github[0].arn :
    data.aws_iam_openid_connect_provider.github[0].arn
  )
}

resource "aws_iam_openid_connect_provider" "github" {
  count          = var.enable_eks && var.create_github_oidc_provider ? 1 : 0
  url            = "https://${local.github_oidc_url}"
  client_id_list = ["sts.amazonaws.com"]
}

data "aws_iam_openid_connect_provider" "github" {
  count = var.enable_eks && !var.create_github_oidc_provider ? 1 : 0
  url   = "https://${local.github_oidc_url}"
}

data "aws_iam_policy_document" "github_deploy_assume" {
  count = local.eks

  statement {
    actions = ["sts:AssumeRoleWithWebIdentity"]
    principals {
      type        = "Federated"
      identifiers = [local.github_oidc_arn]
    }
    condition {
      test     = "StringEquals"
      variable = "${local.github_oidc_url}:aud"
      values   = ["sts.amazonaws.com"]
    }
    # The environment, not a branch: a job gets this subject only after the environment's
    # protection rules (reviewers, allowed branches) pass. Both subject formats: the classic
    # repo:owner/repo, and the immutable repo:owner@id/repo@id that GitHub uses for repositories
    # with immutable subjects on (the repo's actions/oidc/customization/sub shows which).
    condition {
      test     = "StringEquals"
      variable = "${local.github_oidc_url}:sub"
      values = compact([
        "repo:${var.github_repository}:environment:${var.github_environment}",
        var.github_immutable_subject_prefix == "" ? "" : "${var.github_immutable_subject_prefix}:environment:${var.github_environment}",
      ])
    }
  }
}

resource "aws_iam_role" "github_deploy" {
  count                = local.eks
  name                 = "${var.name}-github-deploy"
  assume_role_policy   = data.aws_iam_policy_document.github_deploy_assume[0].json
  max_session_duration = 3600
}

# Push images to the two repositories and read their scan results, and find the cluster.
# What it may do inside the cluster is Kubernetes RBAC (eks.tf, deploy/k8s/cluster.yaml).
data "aws_iam_policy_document" "github_deploy" {
  count = local.eks

  statement {
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"] # this action has no resource
  }

  statement {
    actions = [
      "ecr:BatchCheckLayerAvailability",
      "ecr:BatchGetImage",
      "ecr:CompleteLayerUpload",
      "ecr:DescribeImageScanFindings",
      "ecr:DescribeImages",
      "ecr:InitiateLayerUpload",
      "ecr:PutImage",
      "ecr:UploadLayerPart",
    ]
    resources = [for repo in aws_ecr_repository.service : repo.arn]
  }

  statement {
    actions   = ["eks:DescribeCluster"]
    resources = [aws_eks_cluster.main[0].arn]
  }
}

resource "aws_iam_role_policy" "github_deploy" {
  count  = local.eks
  name   = "deploy"
  role   = aws_iam_role.github_deploy[0].id
  policy = data.aws_iam_policy_document.github_deploy[0].json
}
