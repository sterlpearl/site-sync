# ADR 0001: Standard SQS queue, not FIFO

- **Status:** Accepted
- **Date:** 2026-11-15
- **Spec:** section 9.1

## Context

Events flow from ingest-api to event-processor through SQS. Two properties a FIFO queue offers look attractive: ordering and deduplication.

Neither fits this system:

- **Deduplication.** FIFO dedupes within a 5-minute window. A site that was offline for a day resends its events long after that window has closed, so the duplicates would get through anyway. Dedupe has to live in the database regardless.
- **Ordering.** The cloud never relies on arrival order. Each site's events carry a gapless `siteSeq`, and the level is recomputed from them in sequence order ([ADR 0004](0004-recompute-instead-of-incremental-update.md)). Delivery order doesn't matter.

## Why you'd care

What matters at HQ is that every delivery and sale counts exactly once. A store that was offline for a day resends its scans when it reconnects, some of them twice. A FIFO queue only catches repeats sent within 5 minutes of each other, so it wouldn't stop HQ counting those scans twice. The database rule does, so we use the simpler queue and don't pay for ordering we never use.

The queue also sets aside an event that keeps failing (after 5 tries) and keeps delivering the rest, so one bad scan doesn't hold up everyone else's numbers.

## Decision

Use a standard queue, `inventory-events`, with a dead-letter queue, `inventory-events-dlq`. The redrive policy moves a message to the DLQ after 5 receives.

- ingest-api publishes one message per event with `SendMessageBatch` in chunks of 10, with `siteId`, `eventId` and `batchId` as message attributes.
- event-processor inserts each event with `INSERT ... ON CONFLICT (event_id) DO NOTHING` and deletes the message only after its transaction commits.
- A message that fails for any reason (bad JSON, unsupported `schemaVersion`, a reused `siteSeq`, a database error) is left on the queue. SQS redelivers it, and after the 5th receive it lands in the DLQ. It never blocks the messages behind it.
- `scripts/replay-dlq.sh` moves dead-lettered messages back once the cause is fixed.

## Consequences

- **Cost:** consumers must be idempotent, because SQS may deliver a message more than once and the edge resends whole batches after any failure. They are: `event_id` is the primary key, and duplicates neither insert nor trigger a recompute.
- No FIFO throughput limits and no message group IDs to design.
- Verified by `EventProcessorTest`: the same batch twice leaves every level (including `updated_at`) unchanged; shuffled batches with duplicates interleaved match a replay; poison messages reach the DLQ while the next message is processed straight away.
