terraform {
  required_version = ">= 1.17.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.70"
    }
  }

  # Local state. It holds resource IDs and endpoints but no secrets: the database password is
  # managed by RDS in Secrets Manager, and the site tokens are SSM parameters created outside
  # Terraform (see README.md). Move to an S3 backend before more than one person applies.
}

provider "aws" {
  region = var.region

  default_tags {
    tags = {
      Project = var.name
    }
  }
}
