#!/usr/bin/env bash
# Moves every message in inventory-events-dlq back to inventory-events, so the processor tries them
# again (after you've fixed whatever made them fail). Runs inside the LocalStack container.
#
#   scripts/replay-dlq.sh
set -euo pipefail
cd "$(dirname "$0")/.."

docker compose exec -T localstack bash -s <<'EOF'
set -euo pipefail
url()   { awslocal sqs get-queue-url --queue-name "$1" --query QueueUrl --output text; }
arn()   { awslocal sqs get-queue-attributes --queue-url "$1" --attribute-names QueueArn --query Attributes.QueueArn --output text; }
count() { awslocal sqs get-queue-attributes --queue-url "$1" --attribute-names ApproximateNumberOfMessages --query Attributes.ApproximateNumberOfMessages --output text; }

dlq=$(url inventory-events-dlq)
main=$(url inventory-events)
waiting=$(count "$dlq")
if [[ $waiting == 0 ]]; then
  echo "inventory-events-dlq is empty; nothing to replay"
  exit 0
fi

awslocal sqs start-message-move-task --source-arn "$(arn "$dlq")" --destination-arn "$(arn "$main")" >/dev/null
for _ in $(seq 1 60); do
  [[ $(count "$dlq") == 0 ]] && { echo "Moved $waiting messages from inventory-events-dlq back to inventory-events"; exit 0; }
  sleep 1
done
echo "Move task started, but inventory-events-dlq still has $(count "$dlq") messages after 60s" >&2
exit 1
EOF
