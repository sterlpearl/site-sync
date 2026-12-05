# Two public subnets (the load balancer and the Fargate tasks) and two private ones (RDS), in two
# availability zones because both the ALB and an RDS subnet group require two.
#
# No NAT gateway (about $33/month): tasks get public IPs to reach ECR, SQS, and CloudWatch, and
# their security groups admit nothing from the internet. RDS has no route out at all.

data "aws_availability_zones" "available" {
  state = "available"
}

locals {
  azs = slice(data.aws_availability_zones.available.names, 0, 2)
}

resource "aws_vpc" "main" {
  cidr_block           = "10.40.0.0/16"
  enable_dns_support   = true
  enable_dns_hostnames = true
  tags                 = { Name = var.name }
}

resource "aws_internet_gateway" "main" {
  vpc_id = aws_vpc.main.id
  tags   = { Name = var.name }
}

resource "aws_subnet" "public" {
  count                   = 2
  vpc_id                  = aws_vpc.main.id
  cidr_block              = cidrsubnet(aws_vpc.main.cidr_block, 8, count.index)
  availability_zone       = local.azs[count.index]
  map_public_ip_on_launch = var.enable_eks # Fargate tasks ask for their own; EKS nodes need the subnet to give one
  tags                    = { Name = "${var.name}-public-${count.index}" }
}

resource "aws_subnet" "private" {
  count             = 2
  vpc_id            = aws_vpc.main.id
  cidr_block        = cidrsubnet(aws_vpc.main.cidr_block, 8, 10 + count.index)
  availability_zone = local.azs[count.index]
  tags              = { Name = "${var.name}-private-${count.index}" }
}

resource "aws_route_table" "public" {
  vpc_id = aws_vpc.main.id

  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.main.id
  }

  tags = { Name = "${var.name}-public" }
}

resource "aws_route_table_association" "public" {
  count          = 2
  subnet_id      = aws_subnet.public[count.index].id
  route_table_id = aws_route_table.public.id
}

# The private subnets use the VPC's main route table, which only routes inside the VPC.

resource "aws_security_group" "alb" {
  name        = "${var.name}-alb"
  description = "Load balancer for ingest-api: HTTP(S) from the sites only"
  vpc_id      = aws_vpc.main.id
}

resource "aws_vpc_security_group_ingress_rule" "alb" {
  for_each          = toset(flatten([for cidr in var.allowed_cidrs : [for port in(var.certificate_arn == null ? [80] : [80, 443]) : "${cidr}|${port}"]]))
  security_group_id = aws_security_group.alb.id
  cidr_ipv4         = split("|", each.value)[0]
  from_port         = tonumber(split("|", each.value)[1])
  to_port           = tonumber(split("|", each.value)[1])
  ip_protocol       = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "alb_to_ingest" {
  security_group_id            = aws_security_group.alb.id
  referenced_security_group_id = aws_security_group.ingest.id
  from_port                    = 8080
  to_port                      = 8080
  ip_protocol                  = "tcp"
}

resource "aws_security_group" "ingest" {
  name        = "${var.name}-ingest-api"
  description = "ingest-api tasks: port 8080 from the load balancer only"
  vpc_id      = aws_vpc.main.id
}

resource "aws_vpc_security_group_ingress_rule" "ingest_from_alb" {
  security_group_id            = aws_security_group.ingest.id
  referenced_security_group_id = aws_security_group.alb.id
  from_port                    = 8080
  to_port                      = 8080
  ip_protocol                  = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "ingest_out" {
  security_group_id = aws_security_group.ingest.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1" # ECR, SQS, CloudWatch Logs
}

# The processor takes no inbound traffic. Its dashboard (SPEC 6.6) has no auth and must not be
# reachable from the internet.
resource "aws_security_group" "processor" {
  name        = "${var.name}-event-processor"
  description = "event-processor tasks: no inbound traffic"
  vpc_id      = aws_vpc.main.id
}

resource "aws_vpc_security_group_egress_rule" "processor_out" {
  security_group_id = aws_security_group.processor.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1" # ECR, SQS, CloudWatch Logs, RDS
}

resource "aws_security_group" "db" {
  name        = "${var.name}-postgres"
  description = "RDS Postgres: 5432 from event-processor only"
  vpc_id      = aws_vpc.main.id
}

resource "aws_vpc_security_group_ingress_rule" "db_from_processor" {
  security_group_id            = aws_security_group.db.id
  referenced_security_group_id = aws_security_group.processor.id
  from_port                    = 5432
  to_port                      = 5432
  ip_protocol                  = "tcp"
}
