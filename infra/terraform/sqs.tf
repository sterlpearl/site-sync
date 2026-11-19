# SPEC 6.2-6.3 and docker/localstack/init-queues.sh: a standard queue whose messages move to the
# DLQ after 5 receives.

resource "aws_sqs_queue" "dlq" {
  name                      = "inventory-events-dlq"
  message_retention_seconds = 1209600 # 14 days, the maximum, to give time to fix and replay
  sqs_managed_sse_enabled   = true
}

resource "aws_sqs_queue" "events" {
  name                    = "inventory-events"
  sqs_managed_sse_enabled = true

  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.dlq.arn
    maxReceiveCount     = 5
  })
}

resource "aws_sqs_queue_redrive_allow_policy" "dlq" {
  queue_url = aws_sqs_queue.dlq.id

  redrive_allow_policy = jsonencode({
    redrivePermission = "byQueue"
    sourceQueueArns   = [aws_sqs_queue.events.arn]
  })
}
