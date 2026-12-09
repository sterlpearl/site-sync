# ingest-api's only way in: HTTPS with site certificates (mtls.tf), from allowed_cidrs only.

resource "aws_lb" "ingest" {
  name               = "${var.name}-ingest"
  load_balancer_type = "application"
  internal           = false
  security_groups    = [aws_security_group.alb.id]
  subnets            = aws_subnet.public[*].id
  # Header fields with invalid characters are dropped rather than forwarded.
  drop_invalid_header_fields = true
}

resource "aws_lb_target_group" "ingest" {
  name        = "${var.name}-ingest"
  port        = 8080
  protocol    = "HTTP"
  target_type = "ip"
  vpc_id      = aws_vpc.main.id

  # A deploy drains old tasks for this long. Batches take well under a second.
  deregistration_delay = 30

  health_check {
    path                = "/health"
    matcher             = "200"
    interval            = 15
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }
}

# ADR 0015: ingest-api pods on EKS, registered by the load balancer controller through a
# TargetGroupBinding (deploy/helm/site-sync). Found by name, so the chart needs no ARN.
resource "aws_lb_target_group" "ingest_eks" {
  count       = var.enable_eks ? 1 : 0
  name        = "${var.name}-ingest-eks"
  port        = 8080
  protocol    = "HTTP"
  target_type = "ip"
  vpc_id      = aws_vpc.main.id

  deregistration_delay = 30 # the pods' preStop sleep is longer, so none is stopped mid-request

  health_check {
    path                = "/health"
    matcher             = "200"
    interval            = 15
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }
}

# Where ingest-api traffic goes. Without EKS, all of it to ECS. With EKS, split by
# var.ingest_weights: the cutover and its rollback are both a weight change and one apply.
locals {
  ingest_targets = merge(
    { ecs = { arn = aws_lb_target_group.ingest.arn, weight = var.enable_eks ? var.ingest_weights.ecs : 100 } },
    var.enable_eks ? { eks = { arn = aws_lb_target_group.ingest_eks[0].arn, weight = var.ingest_weights.eks } } : {},
  )
}

resource "aws_lb_listener" "http" {
  load_balancer_arn = aws_lb.ingest.arn
  port              = 80
  protocol          = "HTTP"

  # Port 80 only redirects to HTTPS.
  default_action {
    type = "redirect"
    redirect {
      port        = "443"
      protocol    = "HTTPS"
      status_code = "HTTP_301"
    }
  }
}

resource "aws_lb_listener" "https" {
  load_balancer_arn = aws_lb.ingest.arn
  port              = 443
  protocol          = "HTTPS"
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"
  certificate_arn   = var.certificate_arn

  # Site certificates (mtls.tf): refused here unless they chain to step-ca and aren't revoked.
  mutual_authentication {
    mode            = "verify"
    trust_store_arn = aws_lb_trust_store.sites.arn
  }

  default_action {
    type = "forward"
    forward {
      dynamic "target_group" {
        for_each = local.ingest_targets
        content {
          arn    = target_group.value.arn
          weight = target_group.value.weight
        }
      }
    }
  }
}
