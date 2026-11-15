#!/bin/bash
# Runs inside LocalStack once SQS is ready (mounted into /etc/localstack/init/ready.d).
# Creates the event queue and its dead-letter queue: after 5 failed receives a message moves to the DLQ.
set -euo pipefail

dlq_url=$(awslocal sqs create-queue --queue-name inventory-events-dlq --query QueueUrl --output text)
dlq_arn=$(awslocal sqs get-queue-attributes --queue-url "$dlq_url" --attribute-names QueueArn --query Attributes.QueueArn --output text)

awslocal sqs create-queue --queue-name inventory-events \
  --attributes "{\"RedrivePolicy\":\"{\\\"deadLetterTargetArn\\\":\\\"$dlq_arn\\\",\\\"maxReceiveCount\\\":\\\"5\\\"}\"}" >/dev/null

echo "Created inventory-events with DLQ inventory-events-dlq (maxReceiveCount 5)"
