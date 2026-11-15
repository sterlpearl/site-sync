# ADR 0005: Transactional outbox at the edge

- **Status:** Accepted
- **Date:** 2026-11-15
- **Spec:** section 9.5

## Context

A scan has to do two things: update the site's local on-hand (so the site keeps working offline) and get the event to the cloud (eventually, with none lost). If those are separate steps, a crash or an outage between them leaves the site's count changed with no event on its way, and the cloud drifts out of step forever.

## Decision

`POST /scans` does everything in one local H2 transaction (H2 in file mode, so it survives restarts):

1. claim the next `siteSeq` from `site_sequence`;
2. update `local_inventory`;
3. write the event to `outbox` with `sent_at` null.

Either all three happen or none do. Sending is a separate concern: the sync worker reads unsent outbox rows in `siteSeq` order, posts them in batches of up to 100, and sets `sent_at` only after ingest-api answers `202`. Anything else leaves them unsent to retry ([ADR 0006](0006-backoff-with-full-jitter-and-startup-delay.md)). Resending is always safe because the cloud dedupes on `eventId` ([ADR 0001](0001-standard-sqs-queue-not-fifo.md)).

## Consequences

- **Cost:** the outbox grows during long outages and keeps sent rows afterwards. Sent rows older than 7 days are pruned (`edge.sync.retention`, checked hourly); unsent rows are never deleted, however old.
- An event recorded locally can't be lost before it's sent, and an event can't be sent without being recorded locally.
- `GET /sync/status` shows the unsent count, so a backlog is visible at the site.
- Verified by `ScanApiTest` (the outbox row matches the returned event, unsent), `OutboxSyncTest` (pruning keeps recent and unsent rows), and `SyncEndToEndTest`, where 250 scans pile up in the outbox while the link is cut and drain once it's restored.
