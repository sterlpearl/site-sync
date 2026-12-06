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
    type             = "forward"
    target_group_arn = aws_lb_target_group.ingest.arn
  }
}
